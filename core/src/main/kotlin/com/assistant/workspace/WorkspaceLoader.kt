package com.assistant.workspace

import com.assistant.agent.AgentProfile
import com.assistant.ports.ChatMessage
import com.assistant.ports.LlmPort
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class AgentIdentity(val name: String, val emoji: String, val vibe: String)
data class SkillEntry(val name: String, val description: String, val body: String)

enum class SkillType { PROSE, EXECUTABLE }

data class SkillManifestEntry(
    val name: String,
    val description: String,
    val type: SkillType,
    val fileName: String
)

class WorkspaceLoader(
    val workspaceDir: File = File(System.getProperty("user.home"), ".assistant"),
    private val fallbackDir: File? = null,
    private val consolidationLlm: LlmPort? = null
) {
    private val fallback: WorkspaceLoader? = fallbackDir?.let { WorkspaceLoader(it, consolidationLlm = consolidationLlm) }
    private val writeMutex = Mutex()

    private data class Frontmatter(val meta: Map<String, String>, val body: String)

    private fun parseFrontmatter(content: String): Frontmatter {
        val match = Regex("^---\\r?\\n(.*?)\\r?\\n---\\r?\\n?(.*)", RegexOption.DOT_MATCHES_ALL)
            .find(content) ?: return Frontmatter(emptyMap(), content)
        val meta = match.groupValues[1].lines()
            .mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon < 0) return@mapNotNull null
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim().removeSurrounding("\"")
                key to value
            }
            .toMap()
        return Frontmatter(meta, match.groupValues[2].trim())
    }

    suspend fun loadSoul(): String? = withContext(Dispatchers.IO) {
        val file = File(workspaceDir, "Soul.md")
        if (file.exists()) file.readText().trim() else fallback?.loadSoul()
    }

    suspend fun loadIdentity(): AgentIdentity? = withContext(Dispatchers.IO) {
        val file = File(workspaceDir, "IDENTITY.md")
        if (!file.exists()) return@withContext fallback?.loadIdentity()
        val fm = parseFrontmatter(file.readText())
        val name = fm.meta["name"] ?: return@withContext fallback?.loadIdentity()
        AgentIdentity(
            name = name,
            emoji = fm.meta["emoji"] ?: "",
            vibe = fm.meta["vibe"] ?: ""
        )
    }

    suspend fun loadBootstrap(): String? = withContext(Dispatchers.IO) {
        val dir = File(workspaceDir, "bootstrap")
        if (!dir.exists() || !dir.isDirectory) return@withContext fallback?.loadBootstrap()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".md") }
            ?.sortedBy { it.name }
            ?: return@withContext fallback?.loadBootstrap()
        if (files.isEmpty()) return@withContext fallback?.loadBootstrap()
        files.joinToString("\n\n") { it.readText().trim() }
    }

    suspend fun loadSkills(): List<SkillEntry> = withContext(Dispatchers.IO) {
        val dir = File(workspaceDir, "skills")
        if (!dir.exists() || !dir.isDirectory) return@withContext fallback?.loadSkills() ?: emptyList()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".md") }
            ?.sortedBy { it.name }
            ?: return@withContext fallback?.loadSkills() ?: emptyList()
        val skills = files.mapNotNull { file ->
            val fm = parseFrontmatter(file.readText())
            val enabled = fm.meta["enabled"]?.lowercase() != "false"
            if (!enabled) return@mapNotNull null
            SkillEntry(
                name = fm.meta["name"] ?: file.nameWithoutExtension,
                description = fm.meta["description"] ?: "",
                body = fm.body
            )
        }
        if (skills.isNotEmpty()) skills else fallback?.loadSkills() ?: emptyList()
    }

    suspend fun loadSkillManifest(): List<SkillManifestEntry> = withContext(Dispatchers.IO) {
        val dir = File(workspaceDir, "skills")
        if (!dir.exists() || !dir.isDirectory) return@withContext fallback?.loadSkillManifest() ?: emptyList()
        val entries = dir.listFiles { f -> f.isFile && (f.name.endsWith(".md") || f.name.endsWith(".sh") || f.name.endsWith(".py")) }
            ?.sortedBy { it.name }
            ?.mapNotNull { file ->
                when {
                    file.name.endsWith(".md") -> parseManifestFromMd(file)
                    else -> parseManifestFromScript(file)
                }
            }
            ?: emptyList()
        if (entries.isNotEmpty()) entries else fallback?.loadSkillManifest() ?: emptyList()
    }

    private fun parseManifestFromMd(file: File): SkillManifestEntry? {
        val fm = parseFrontmatter(file.readText())
        val enabled = fm.meta["enabled"]?.lowercase() != "false"
        if (!enabled) return null
        val name = fm.meta["name"] ?: file.nameWithoutExtension
        val description = fm.meta["description"] ?: ""
        return SkillManifestEntry(name, description, SkillType.PROSE, file.name)
    }

    private fun parseManifestFromScript(file: File): SkillManifestEntry? {
        val meta = mutableMapOf<String, String>()
        file.bufferedReader().useLines { lines ->
            lines.take(15).forEach { line ->
                val stripped = line.trimStart().removePrefix("#").trim()
                val colon = stripped.indexOf(':')
                if (colon < 0) return@forEach
                val key = stripped.substring(0, colon).trim()
                val value = stripped.substring(colon + 1).trim()
                if (key in listOf("name", "description", "triggers", "enabled")) meta[key] = value
            }
        }
        val enabled = meta["enabled"]?.lowercase() != "false"
        if (!enabled) return null
        val name = meta["name"] ?: file.nameWithoutExtension
        val description = meta["description"] ?: ""
        return SkillManifestEntry(name, description, SkillType.EXECUTABLE, file.name)
    }

    suspend fun loadUser(): String? = withContext(Dispatchers.IO) {
        val file = File(workspaceDir, "USER.md")
        if (file.exists()) file.readText().trim() else fallback?.loadUser()
    }

    suspend fun loadAgentProfiles(): List<AgentProfile> = withContext(Dispatchers.IO) {
        val dir = File(workspaceDir, "agents")
        if (!dir.exists() || !dir.isDirectory) return@withContext fallback?.loadAgentProfiles() ?: emptyList()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".md") }
            ?.sortedBy { it.name }
            ?: return@withContext fallback?.loadAgentProfiles() ?: emptyList()
        val profiles = files.mapNotNull { file ->
            val fm = parseFrontmatter(file.readText())
            val enabled = fm.meta["enabled"]?.lowercase() != "false"
            if (!enabled) return@mapNotNull null
            val name = fm.meta["name"] ?: file.nameWithoutExtension
            val description = fm.meta["description"] ?: ""
            val triggers = fm.meta["triggers"]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()
            AgentProfile(name = name, description = description, triggers = triggers, systemPromptExtension = fm.body)
        }
        if (profiles.isNotEmpty()) profiles else fallback?.loadAgentProfiles() ?: emptyList()
    }

    suspend fun setUserField(key: String, value: String): Unit = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val file = File(workspaceDir, "USER.md")
            val existing = if (file.exists()) file.readText() else ""
            val lines = existing.lines().toMutableList()
            val idx = lines.indexOfFirst { it.trimStart().startsWith("$key:") }
            if (idx >= 0) {
                lines[idx] = "$key: $value"
            } else {
                lines.add("$key: $value")
            }
            // Trim trailing blank lines then add final newline
            val result = lines.dropLastWhile { it.isBlank() }.joinToString("\n") + "\n"
            file.parentFile?.mkdirs()
            file.writeText(result)
        }
        consolidateIfNeeded(File(workspaceDir, "USER.md"))
    }

    suspend fun appendToSoul(text: String): Unit = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val file = File(workspaceDir, "Soul.md")
            val existing = if (file.exists()) file.readText() else ""
            if (existing.contains(text.trim())) return@withContext
            file.parentFile?.mkdirs()
            file.writeText(existing.trimEnd() + "\n\n" + text.trim() + "\n")
        }
        consolidateIfNeeded(File(workspaceDir, "Soul.md"))
    }

    suspend fun saveSkill(
        name: String,
        description: String,
        triggers: List<String>,
        body: String
    ): Unit = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val dir = File(workspaceDir, "skills").also { it.mkdirs() }
            val filename = name.lowercase().replace(Regex("[^a-z0-9]+"), "-") + ".md"
            val content = buildString {
                appendLine("---")
                appendLine("name: $name")
                appendLine("description: $description")
                appendLine("enabled: true")
                if (triggers.isNotEmpty()) appendLine("triggers: ${triggers.joinToString(", ")}")
                appendLine("---")
                appendLine()
                append(body)
            }
            File(dir, filename).writeText(content)
        }
    }

    suspend fun appendToBootstrap(filename: String, text: String): Unit = writeMutex.withLock {
        withContext(Dispatchers.IO) {
            val dir = File(workspaceDir, "bootstrap").also { it.mkdirs() }
            val file = File(dir, filename)
            val existing = if (file.exists()) file.readText() else ""
            if (existing.contains(text.trim())) return@withContext
            file.writeText(existing.trimEnd() + "\n\n" + text.trim() + "\n")
        }
    }

    private suspend fun consolidateIfNeeded(file: File, maxChars: Int = 2000) {
        val llm = consolidationLlm ?: return
        withContext(Dispatchers.IO) {
            val content = if (file.exists()) file.readText() else return@withContext
            if (content.length < maxChars) return@withContext
            val consolidated = llm.complete(listOf(
                ChatMessage(
                    role = "user",
                    content = "The following file has grown too large. Consolidate it: merge related entries, " +
                        "remove duplicates, keep only high-signal facts. Output only the raw consolidated content, no commentary.\n\n$content"
                )
            ))
            file.writeText(consolidated)
        }
    }

    fun lastChatId(): Long? {
        val file = File(workspaceDir, "last-chat-id")
        return if (file.exists()) file.readText().trim().toLongOrNull() else null
    }
}
