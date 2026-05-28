package com.assistant.tools.web

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.io.Closeable
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class WebBrowserTool(
    private val maxContentChars: Int = 8_000,
    private val searchProvider: String = "duckduckgo",
    private val searchApiKey: String = "",
    private val searchBaseUrl: String = "https://api.search.brave.com"
) : ToolPort, Closeable {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }
    }

    private val _playwright = lazy { Playwright.create() }
    private val _browser = lazy {
        _playwright.value.chromium().launch(BrowserType.LaunchOptions().setHeadless(true))
    }
    private val playwright: Playwright by _playwright
    private val browser: Browser by _browser
    override val name = "web"
    override val description = "Full browser toolkit. Commands: web_fetch, web_search, web_screenshot, web_click, web_fill, web_evaluate, web_snapshot"

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // Shared page for stateful browser sessions (navigate → interact)
    private var _activePage: com.microsoft.playwright.Page? = null

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "web_fetch",
            description = "Fetch and extract text content from a URL",
            params = listOf(ParamSpec("url", "string", "The URL to fetch"))
        ),
        CommandSpec(
            name = "web_search",
            description = "Search the web and return results",
            params = listOf(ParamSpec("query", "string", "The search query"))
        ),
        CommandSpec(
            name = "web_screenshot",
            description = "Navigate to a URL and save a screenshot to a file path",
            params = listOf(
                ParamSpec("url", "string", "URL to navigate to"),
                ParamSpec("path", "string", "Output file path for the screenshot (PNG)"),
                ParamSpec("full_page", "boolean", "Capture the full scrollable page (default: false)", required = false)
            )
        ),
        CommandSpec(
            name = "web_click",
            description = "Click an element on the current page by CSS selector",
            params = listOf(
                ParamSpec("url", "string", "URL to navigate to first (optional if already on the page)", required = false),
                ParamSpec("selector", "string", "CSS selector of the element to click")
            )
        ),
        CommandSpec(
            name = "web_fill",
            description = "Fill an input field on the current page",
            params = listOf(
                ParamSpec("url", "string", "URL to navigate to first (optional)", required = false),
                ParamSpec("selector", "string", "CSS selector of the input field"),
                ParamSpec("value", "string", "Value to type into the field")
            )
        ),
        CommandSpec(
            name = "web_evaluate",
            description = "Execute JavaScript in the browser and return the result",
            params = listOf(
                ParamSpec("url", "string", "URL to navigate to first (optional)", required = false),
                ParamSpec("script", "string", "JavaScript expression to evaluate")
            )
        ),
        CommandSpec(
            name = "web_snapshot",
            description = "Get the current page's text content and URL without re-navigating",
            params = emptyList()
        )
    )

    override suspend fun execute(call: ToolCall): Observation {
        return when (call.name) {
            "web_fetch" -> {
                val url = call.arguments["url"] as? String ?: return Observation.Error("Missing 'url'")
                fetchUrl(url)
            }
            "web_search" -> {
                val query = call.arguments["query"] as? String ?: return Observation.Error("Missing 'query'")
                search(query)
            }
            "web_screenshot" -> {
                val url = call.arguments["url"] as? String ?: return Observation.Error("Missing 'url'")
                val path = call.arguments["path"] as? String ?: return Observation.Error("Missing 'path'")
                val fullPage = call.arguments["full_page"]?.toString()?.lowercase() == "true"
                screenshot(url, path, fullPage)
            }
            "web_click" -> {
                val selector = call.arguments["selector"] as? String ?: return Observation.Error("Missing 'selector'")
                val url = call.arguments["url"] as? String
                click(url, selector)
            }
            "web_fill" -> {
                val selector = call.arguments["selector"] as? String ?: return Observation.Error("Missing 'selector'")
                val value = call.arguments["value"] as? String ?: return Observation.Error("Missing 'value'")
                val url = call.arguments["url"] as? String
                fill(url, selector, value)
            }
            "web_evaluate" -> {
                val script = call.arguments["script"] as? String ?: return Observation.Error("Missing 'script'")
                val url = call.arguments["url"] as? String
                evaluate(url, script)
            }
            "web_snapshot" -> snapshot()
            else -> Observation.Error("Unknown web command: ${call.name}")
        }
    }

    private suspend fun fetchUrl(url: String): Observation = withContext(Dispatchers.IO) {
        runCatching {
            browser.newPage().use { page ->
                page.navigate(url, Page.NavigateOptions().setTimeout(15_000.0))
                page.waitForLoadState(
                    com.microsoft.playwright.options.LoadState.NETWORKIDLE,
                    Page.WaitForLoadStateOptions().setTimeout(15_000.0)
                )
                val html = page.content()
                val text = Jsoup.parse(html).text()
                Observation.Success(if (text.length > maxContentChars) text.take(maxContentChars) + "..." else text)
            }
        }.getOrElse { Observation.Error(it.message ?: "Fetch failed") }
    }

    private fun search(query: String): Observation = when (searchProvider.lowercase()) {
        "brave" -> searchBrave(query)
        "tavily" -> searchTavily(query)
        else -> searchDuckduckgo(query)
    }

    private fun searchDuckduckgo(query: String): Observation = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val req = Request.Builder()
            .url("https://html.duckduckgo.com/html/?q=$encoded")
            .header("User-Agent", "Mozilla/5.0").build()
        val body = client.newCall(req).execute().body?.string()
            ?: return@runCatching Observation.Error("Empty response")
        val results = Jsoup.parse(body).select(".result__title, .result__snippet")
            .take(10).joinToString("\n") { it.text() }
        Observation.Success(results.ifBlank { "No results found" })
    }.getOrElse { Observation.Error(it.message ?: "Search failed") }

    private fun searchBrave(query: String): Observation = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "${searchBaseUrl.trimEnd('/')}/res/v1/web/search?q=$encoded&count=10"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-Subscription-Token", searchApiKey)
            .build()
        val body = client.newCall(req).execute().body?.string()
            ?: return@runCatching Observation.Error("Empty response from Brave")
        val root = json.parseToJsonElement(body).jsonObject
        val results = root["web"]?.jsonObject?.get("results")?.jsonArray
            ?: return@runCatching Observation.Error("No results")
        val text = results.take(10).joinToString("\n") { item ->
            val o = item.jsonObject
            val title = o["title"]?.jsonPrimitive?.content ?: ""
            val desc = o["description"]?.jsonPrimitive?.content ?: ""
            val href = o["url"]?.jsonPrimitive?.content ?: ""
            "$title\n$desc\n$href"
        }
        Observation.Success(text.ifBlank { "No results found" })
    }.getOrElse { Observation.Error(it.message ?: "Brave search failed") }

    private fun searchTavily(query: String): Observation = runCatching {
        val bodyJson = buildJsonObject {
            put("api_key", searchApiKey)
            put("query", query)
            put("search_depth", "basic")
            put("max_results", 10)
        }.toString()
        val req = Request.Builder()
            .url("https://api.tavily.com/search")
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()
        val body = client.newCall(req).execute().body?.string()
            ?: return@runCatching Observation.Error("Empty response from Tavily")
        val root = json.parseToJsonElement(body).jsonObject
        val results = root["results"]?.jsonArray
            ?: return@runCatching Observation.Error("No results")
        val text = results.take(10).joinToString("\n") { item ->
            val o = item.jsonObject
            val title = o["title"]?.jsonPrimitive?.content ?: ""
            val content = o["content"]?.jsonPrimitive?.content ?: ""
            val href = o["url"]?.jsonPrimitive?.content ?: ""
            "$title\n$content\n$href"
        }
        Observation.Success(text.ifBlank { "No results found" })
    }.getOrElse { Observation.Error(it.message ?: "Tavily search failed") }

    private fun getOrCreateActivePage(url: String?): com.microsoft.playwright.Page {
        val page = _activePage?.takeIf { runCatching { !it.isClosed }.getOrDefault(false) }
            ?: browser.newPage().also { _activePage = it }
        if (url != null) {
            page.navigate(url, Page.NavigateOptions().setTimeout(15_000.0))
            page.waitForLoadState(
                com.microsoft.playwright.options.LoadState.NETWORKIDLE,
                Page.WaitForLoadStateOptions().setTimeout(10_000.0)
            )
        }
        return page
    }

    private suspend fun screenshot(url: String, outputPath: String, fullPage: Boolean): Observation =
        withContext(Dispatchers.IO) {
            runCatching {
                val page = getOrCreateActivePage(url)
                val outFile = java.io.File(outputPath)
                outFile.parentFile?.mkdirs()
                page.screenshot(
                    com.microsoft.playwright.Page.ScreenshotOptions()
                        .setPath(outFile.toPath())
                        .setFullPage(fullPage)
                )
                Observation.Success("Screenshot saved to $outputPath")
            }.getOrElse { Observation.Error(it.message ?: "Screenshot failed") }
        }

    private suspend fun click(url: String?, selector: String): Observation =
        withContext(Dispatchers.IO) {
            runCatching {
                val page = getOrCreateActivePage(url)
                page.click(selector)
                val newUrl = page.url()
                val text = Jsoup.parse(page.content()).text()
                val snippet = if (text.length > maxContentChars) text.take(maxContentChars) + "..." else text
                Observation.Success("Clicked '$selector'. Now at: $newUrl\n$snippet")
            }.getOrElse { Observation.Error(it.message ?: "Click failed") }
        }

    private suspend fun fill(url: String?, selector: String, value: String): Observation =
        withContext(Dispatchers.IO) {
            runCatching {
                val page = getOrCreateActivePage(url)
                page.fill(selector, value)
                Observation.Success("Filled '$selector' with value")
            }.getOrElse { Observation.Error(it.message ?: "Fill failed") }
        }

    private suspend fun evaluate(url: String?, script: String): Observation =
        withContext(Dispatchers.IO) {
            runCatching {
                val page = getOrCreateActivePage(url)
                val result = page.evaluate(script)
                Observation.Success(result?.toString() ?: "null")
            }.getOrElse { Observation.Error(it.message ?: "Evaluate failed") }
        }

    private suspend fun snapshot(): Observation = withContext(Dispatchers.IO) {
        val page = _activePage
        if (page == null || runCatching { page.isClosed }.getOrDefault(true))
            return@withContext Observation.Error("No active page. Use web_fetch or web_screenshot first.")
        runCatching {
            val url = page.url()
            val text = Jsoup.parse(page.content()).text()
            val snippet = if (text.length > maxContentChars) text.take(maxContentChars) + "..." else text
            Observation.Success("URL: $url\n\n$snippet")
        }.getOrElse { Observation.Error(it.message ?: "Snapshot failed") }
    }

    override fun close() {
        runCatching { _activePage?.close() }
        if (_browser.isInitialized()) runCatching { browser.close() }
        if (_playwright.isInitialized()) runCatching { playwright.close() }
    }
}
