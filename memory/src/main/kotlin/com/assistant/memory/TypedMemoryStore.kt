package com.assistant.memory

import com.assistant.ports.MemoryType
import com.assistant.ports.TypedMemory
import com.assistant.ports.TypedMemoryPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.logging.Logger

class TypedMemoryStore(
    private val rootDir: File = File(System.getProperty("user.home"), ".assistant")
) : TypedMemoryPort {

    private val indexFile get() = File(rootDir, "MEMORY.md")
    private val mutex = Mutex()
    private val log = Logger.getLogger(TypedMemoryStore::class.java.name)
    private val reservedFilenames = setOf(
        "soul.md", "identity.md", "user.md",
        "memory.db", "reminders.json", "last-chat-id"
    )

    private fun safeFile(filename: String): File {
        require(!filename.contains('/') && !filename.contains('\\')) {
            "Filename must not contain path separators: $filename"
        }
        require(filename.endsWith(".md")) { "Filename must end in .md: $filename" }
        return File(rootDir, filename)
    }

    // ── Pure helpers (non-suspend, safe to call from within withContext(IO)) ──

    private fun parseFrontmatterSync(content: String): Pair<Map<String, String>, String> {
        val match = Regex("^---\\r?\\n(.*?)\\r?\\n---\\r?\\n?(.*)", RegexOption.DOT_MATCHES_ALL)
            .find(content) ?: return emptyMap<String, String>() to content
        val meta = match.groupValues[1].lines()
            .mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon < 0) null
                else line.substring(0, colon).trim() to
                        line.substring(colon + 1).trim().removeSurrounding("\"")
            }.toMap()
        return meta to match.groupValues[2].trim()
    }

    private fun parseFileSync(file: File): TypedMemory? {
        if (!file.exists()) return null
        return runCatching {
            val (meta, body) = parseFrontmatterSync(file.readText())
            val name = meta["name"] ?: return null
            val description = meta["description"] ?: ""
            val type = MemoryType.valueOf(meta["type"]?.uppercase() ?: return null)
            TypedMemory(filename = file.name, name = name, description = description, type = type, body = body)
        }.getOrElse {
            log.warning("Skipping malformed memory file ${file.name}: ${it.message}")
            null
        }
    }

    private fun formatFileContent(memory: TypedMemory): String = buildString {
        appendLine("---")
        appendLine("name: ${memory.name}")
        appendLine("description: ${memory.description}")
        appendLine("type: ${memory.type.name.lowercase()}")
        appendLine("---")
        appendLine()
        append(memory.body)
    }

    private fun indexLine(memory: TypedMemory): String =
        "- [${memory.name}](${memory.filename}) — ${memory.description}"

    /** Rebuilds MEMORY.md from all current *.md files in rootDir (except MEMORY.md itself). */
    private fun rebuildIndexSync() {
        val memories = rootDir
            .listFiles { f -> f.isFile && f.name.endsWith(".md") && f.name != "MEMORY.md" }
            ?.sortedBy { it.name }
            ?.mapNotNull { parseFileSync(it) }
            ?: emptyList()
        val content = buildString {
            appendLine("# Memory Index")
            if (memories.isNotEmpty()) {
                appendLine()
                memories.forEach { appendLine(indexLine(it)) }
            }
        }
        indexFile.writeText(content)
    }

    // ── Public interface ──

    // Reads are intentionally not mutex-guarded. For a single-user local store,
    // the race window during index rebuild is acceptable. Use the mutex for writes only.
    override suspend fun index(): List<TypedMemory> = withContext(Dispatchers.IO) {
        if (!indexFile.exists()) return@withContext emptyList()
        val filenames = indexFile.readLines()
            .mapNotNull { line ->
                Regex("\\[.*?]\\((.+?\\.md)\\)").find(line)?.groupValues?.get(1)
            }
        filenames.mapNotNull { filename ->
            parseFileSync(File(rootDir, filename))?.copy(body = "")
        }
    }

    override suspend fun view(filename: String): TypedMemory? = withContext(Dispatchers.IO) {
        parseFileSync(safeFile(filename))
    }

    override suspend fun create(memory: TypedMemory) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val file = safeFile(memory.filename)
                require(memory.filename.lowercase() !in reservedFilenames) {
                    "Cannot create memory file with reserved name: ${memory.filename}"
                }
                require(!file.exists()) { "File already exists: ${memory.filename}. Use memory_update to modify it." }
                rootDir.mkdirs()
                file.writeText(formatFileContent(memory))
                rebuildIndexSync()
            }
        }
    }

    override suspend fun update(memory: TypedMemory) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val file = safeFile(memory.filename)
                require(file.exists()) { "File not found: ${memory.filename}" }
                file.writeText(formatFileContent(memory))
                rebuildIndexSync()
            }
        }
    }

    override suspend fun delete(filename: String) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val file = safeFile(filename)
                require(file.exists()) { "File not found: $filename" }
                file.delete()
                rebuildIndexSync()
            }
        }
    }

    override suspend fun rename(from: String, to: String) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val src = safeFile(from)
                require(src.exists()) { "File not found: $from" }
                require(to.lowercase() !in reservedFilenames) {
                    "Cannot rename to reserved name: $to"
                }
                val dst = safeFile(to)
                require(!dst.exists()) { "Target file already exists: $to. Delete it first." }
                check(src.renameTo(dst)) { "Failed to rename $from to $to" }
                rebuildIndexSync()
            }
        }
    }

    override suspend fun search(query: String, type: MemoryType?): List<TypedMemory> =
        withContext(Dispatchers.IO) {
            val lower = query.lowercase()
            rootDir.listFiles { f -> f.isFile && f.name.endsWith(".md") && f.name != "MEMORY.md" }
                ?.sortedBy { it.name }
                ?.mapNotNull { parseFileSync(it) }
                ?.filter { m ->
                    (type == null || m.type == type) &&
                    (m.name.lowercase().contains(lower) ||
                     m.description.lowercase().contains(lower) ||
                     m.body.lowercase().contains(lower))
                }
                ?: emptyList()
        }

    override suspend fun autoLoad(): List<TypedMemory> = withContext(Dispatchers.IO) {
        rootDir.listFiles { f -> f.isFile && f.name.endsWith(".md") && f.name != "MEMORY.md" }
            ?.sortedBy { it.name }
            ?.mapNotNull { parseFileSync(it) }
            ?.filter { it.type == MemoryType.USER || it.type == MemoryType.FEEDBACK }
            ?: emptyList()
    }
}
