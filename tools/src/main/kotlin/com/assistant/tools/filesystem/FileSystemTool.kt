package com.assistant.tools.filesystem

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.regex.PatternSyntaxException

private const val MAX_READ_BYTES = 100 * 1024  // 100 KB
private const val MAX_GREP_RESULTS = 200

class FileSystemTool(allowedPaths: List<String> = listOf(System.getProperty("user.home"))) : ToolPort {
    override val name = "file_system"
    override val description = "Full file-system toolkit. Commands: file_read, file_read_range, file_write, file_edit, file_list, file_delete, file_move, file_copy, file_info, file_grep, file_glob"

    private val allowedRoots: List<File> = allowedPaths.map { p ->
        File(p.replace("~", System.getProperty("user.home"))).canonicalFile
    }

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "file_read",
            description = "Read the full contents of a file (up to 100 KB)",
            params = listOf(ParamSpec("path", "string", "Absolute or home-relative file path"))
        ),
        CommandSpec(
            name = "file_read_range",
            description = "Read specific lines from a file (1-based, inclusive)",
            params = listOf(
                ParamSpec("path", "string", "File path"),
                ParamSpec("start_line", "integer", "First line to read (1-based)"),
                ParamSpec("end_line", "integer", "Last line to read (inclusive)")
            )
        ),
        CommandSpec(
            name = "file_write",
            description = "Write (or overwrite) a file, creating parent directories if needed",
            params = listOf(
                ParamSpec("path", "string", "Absolute or home-relative file path"),
                ParamSpec("content", "string", "Content to write to the file")
            )
        ),
        CommandSpec(
            name = "file_edit",
            description = "Replace the first occurrence of old_string with new_string in a file. old_string must appear exactly once.",
            params = listOf(
                ParamSpec("path", "string", "File path to edit"),
                ParamSpec("old_string", "string", "Exact text to find and replace (must be unique in the file)"),
                ParamSpec("new_string", "string", "Replacement text")
            )
        ),
        CommandSpec(
            name = "file_list",
            description = "List files and directories. Pass recursive=true to walk subdirectories.",
            params = listOf(
                ParamSpec("path", "string", "Directory path to list"),
                ParamSpec("recursive", "boolean", "Recurse into subdirectories (default: false)", required = false)
            )
        ),
        CommandSpec(
            name = "file_delete",
            description = "Delete a file or empty directory",
            params = listOf(ParamSpec("path", "string", "File path to delete"))
        ),
        CommandSpec(
            name = "file_move",
            description = "Move or rename a file or directory",
            params = listOf(
                ParamSpec("source", "string", "Source path"),
                ParamSpec("destination", "string", "Destination path")
            )
        ),
        CommandSpec(
            name = "file_copy",
            description = "Copy a file to a new location",
            params = listOf(
                ParamSpec("source", "string", "Source file path"),
                ParamSpec("destination", "string", "Destination file path")
            )
        ),
        CommandSpec(
            name = "file_info",
            description = "Get metadata for a file or directory (size, modified time, permissions)",
            params = listOf(ParamSpec("path", "string", "File or directory path"))
        ),
        CommandSpec(
            name = "file_grep",
            description = "Search for a pattern (regex or plain text) in files under a directory",
            params = listOf(
                ParamSpec("pattern", "string", "Regex or text to search for"),
                ParamSpec("path", "string", "Directory or file to search in"),
                ParamSpec("glob", "string", "File glob filter, e.g. '*.kt' (default: '*')", required = false),
                ParamSpec("ignore_case", "boolean", "Case-insensitive match (default: false)", required = false),
                ParamSpec("max_results", "integer", "Max matching lines to return (default: $MAX_GREP_RESULTS)", required = false)
            )
        ),
        CommandSpec(
            name = "file_glob",
            description = "Find files matching a glob pattern",
            params = listOf(
                ParamSpec("pattern", "string", "Glob pattern, e.g. 'src/**/*.kt'"),
                ParamSpec("base", "string", "Base directory to search from (default: home)", required = false)
            )
        )
    )

    private fun resolvePath(path: String): String =
        path.replace("~", System.getProperty("user.home"))

    private fun assertAllowed(path: String) {
        val canonical = File(resolvePath(path)).canonicalFile
        val allowed = allowedRoots.joinToString(", ") { it.path }
        check(allowedRoots.any { canonical.startsWith(it) }) {
            "Permission denied: '${canonical.path}' is outside the allowed directories [$allowed]. " +
            "The tool IS available — use a path inside one of the allowed directories."
        }
    }

    override suspend fun execute(call: ToolCall): Observation = runCatching {
        when (call.name) {
            "file_read" -> {
                val path = resolvePath(call.arguments["path"] as String)
                assertAllowed(path)
                val bytes = File(path).readBytes()
                if (bytes.size > MAX_READ_BYTES) {
                    Observation.Success(bytes.copyOf(MAX_READ_BYTES).toString(Charsets.UTF_8) +
                        "\n[truncated: file exceeds 100 KB, showing first 100 KB]")
                } else {
                    Observation.Success(bytes.toString(Charsets.UTF_8))
                }
            }

            "file_read_range" -> {
                val path = resolvePath(call.arguments["path"] as String)
                assertAllowed(path)
                val start = (call.arguments["start_line"]?.toString()?.toIntOrNull() ?: 1).coerceAtLeast(1)
                val end = call.arguments["end_line"]?.toString()?.toIntOrNull()
                    ?: return@runCatching Observation.Error("file_read_range: 'end_line' is required")
                val lines = File(path).readLines()
                val slice = lines.drop(start - 1).take((end - start + 1).coerceAtLeast(0))
                    .mapIndexed { i, line -> "${start + i}\t$line" }
                    .joinToString("\n")
                Observation.Success(slice.ifBlank { "(no lines in range)" })
            }

            "file_write" -> {
                val path = resolvePath(call.arguments["path"] as String)
                val content = call.arguments["content"] as? String
                    ?: return@runCatching Observation.Error("file_write: 'content' argument is required")
                assertAllowed(path)
                File(path).also { it.parentFile?.mkdirs() }.writeText(content)
                Observation.Success("Written to $path")
            }

            "file_edit" -> {
                val path = resolvePath(call.arguments["path"] as String)
                assertAllowed(path)
                val oldStr = call.arguments["old_string"] as? String
                    ?: return@runCatching Observation.Error("file_edit: 'old_string' is required")
                val newStr = call.arguments["new_string"] as? String
                    ?: return@runCatching Observation.Error("file_edit: 'new_string' is required")
                val file = File(path)
                val original = file.readText()
                val count = original.split(oldStr).size - 1
                when {
                    count == 0 -> Observation.Error("file_edit: old_string not found in $path")
                    count > 1 -> Observation.Error("file_edit: old_string appears $count times in $path — make it unique")
                    else -> {
                        file.writeText(original.replaceFirst(oldStr, newStr))
                        Observation.Success("Edited $path")
                    }
                }
            }

            "file_list" -> {
                val path = resolvePath(call.arguments["path"] as String)
                assertAllowed(path)
                val recursive = call.arguments["recursive"]?.toString()?.lowercase() == "true"
                val dir = File(path)
                val entries = if (recursive) {
                    dir.walkTopDown().filter { it != dir }
                        .map { it.relativeTo(dir).path + if (it.isDirectory) "/" else "" }
                        .take(500).joinToString("\n")
                } else {
                    dir.listFiles()?.joinToString("\n") { f ->
                        f.name + if (f.isDirectory) "/" else ""
                    } ?: "(empty)"
                }
                Observation.Success(entries.ifBlank { "(empty)" })
            }

            "file_delete" -> {
                val path = resolvePath(call.arguments["path"] as String)
                assertAllowed(path)
                File(path).delete()
                Observation.Success("Deleted $path")
            }

            "file_move" -> {
                val src = resolvePath(call.arguments["source"] as String)
                val dst = resolvePath(call.arguments["destination"] as String)
                assertAllowed(src); assertAllowed(dst)
                val dstFile = File(dst)
                dstFile.parentFile?.mkdirs()
                Files.move(File(src).toPath(), dstFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Observation.Success("Moved $src → $dst")
            }

            "file_copy" -> {
                val src = resolvePath(call.arguments["source"] as String)
                val dst = resolvePath(call.arguments["destination"] as String)
                assertAllowed(src); assertAllowed(dst)
                val dstFile = File(dst)
                dstFile.parentFile?.mkdirs()
                Files.copy(File(src).toPath(), dstFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                Observation.Success("Copied $src → $dst")
            }

            "file_info" -> {
                val path = resolvePath(call.arguments["path"] as String)
                assertAllowed(path)
                val f = File(path)
                if (!f.exists()) return@runCatching Observation.Error("Not found: $path")
                val size = if (f.isDirectory) {
                    val count = f.walkTopDown().filter { it.isFile }.count()
                    "$count files"
                } else {
                    "${f.length()} bytes"
                }
                val modified = java.time.Instant.ofEpochMilli(f.lastModified())
                val perms = buildString {
                    if (f.canRead()) append("r"); else append("-")
                    if (f.canWrite()) append("w"); else append("-")
                    if (f.canExecute()) append("x"); else append("-")
                }
                Observation.Success(
                    "Path: $path\nType: ${if (f.isDirectory) "directory" else "file"}\n" +
                    "Size: $size\nModified: $modified\nPermissions: $perms"
                )
            }

            "file_grep" -> {
                val rawPattern = call.arguments["pattern"] as? String
                    ?: return@runCatching Observation.Error("file_grep: 'pattern' is required")
                val searchPath = resolvePath(call.arguments["path"] as? String
                    ?: return@runCatching Observation.Error("file_grep: 'path' is required"))
                assertAllowed(searchPath)
                val glob = call.arguments["glob"] as? String ?: "*"
                val ignoreCase = call.arguments["ignore_case"]?.toString()?.lowercase() == "true"
                val maxResults = call.arguments["max_results"]?.toString()?.toIntOrNull() ?: MAX_GREP_RESULTS

                val flags = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                val regex = try {
                    Regex(rawPattern, flags)
                } catch (e: PatternSyntaxException) {
                    Regex(Regex.escape(rawPattern), flags)
                }

                val root = File(searchPath)
                val files = if (root.isFile) listOf(root)
                else root.walkTopDown()
                    .filter { it.isFile && it.name.matches(globToRegex(glob)) }
                    .toList()

                val results = mutableListOf<String>()
                outer@ for (f in files) {
                    runCatching {
                        f.bufferedReader().useLines { lines ->
                            lines.forEachIndexed { idx, line ->
                                if (regex.containsMatchIn(line)) {
                                    results += "${f.path}:${idx + 1}: $line"
                                    if (results.size >= maxResults) return@useLines
                                }
                            }
                        }
                    }
                    if (results.size >= maxResults) break@outer
                }
                if (results.isEmpty()) Observation.Success("No matches found.")
                else Observation.Success(results.joinToString("\n") +
                    if (results.size >= maxResults) "\n[max results reached]" else "")
            }

            "file_glob" -> {
                val pattern = call.arguments["pattern"] as? String
                    ?: return@runCatching Observation.Error("file_glob: 'pattern' is required")
                val baseStr = resolvePath(call.arguments["base"] as? String ?: "~")
                assertAllowed(baseStr)
                val base = File(baseStr).toPath()
                val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
                val matches = Files.walk(base)
                    .filter { p: Path -> matcher.matches(base.relativize(p)) }
                    .map { it.toString() }
                    .limit(500)
                    .toList()
                if (matches.isEmpty()) Observation.Success("No files matched '$pattern'.")
                else Observation.Success(matches.joinToString("\n"))
            }

            else -> Observation.Error("Unknown file command: ${call.name}")
        }
    }.getOrElse { Observation.Error(it.message ?: "Unknown error") }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        for (c in glob) when (c) {
            '*' -> sb.append(".*")
            '?' -> sb.append(".")
            '.' -> sb.append("\\.")
            else -> sb.append(Regex.escape(c.toString()))
        }
        sb.append("$")
        return Regex(sb.toString())
    }
}
