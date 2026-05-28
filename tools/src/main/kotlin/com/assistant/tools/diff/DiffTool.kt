package com.assistant.tools.diff

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import java.io.File
import java.util.concurrent.TimeUnit

class DiffTool : ToolPort {
    override val name = "diff"
    override val description = "Diff viewing and patch application. Commands: diff_files, diff_strings, diff_apply"

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "diff_files",
            description = "Generate a unified diff between two files",
            params = listOf(
                ParamSpec("file1", "string", "Path to the original file"),
                ParamSpec("file2", "string", "Path to the modified file"),
                ParamSpec("context", "integer", "Lines of context (default: 3)", required = false)
            )
        ),
        CommandSpec(
            name = "diff_strings",
            description = "Generate a unified diff between two strings",
            params = listOf(
                ParamSpec("original", "string", "Original text"),
                ParamSpec("modified", "string", "Modified text"),
                ParamSpec("label", "string", "Label for the diff header (default: 'text')", required = false)
            )
        ),
        CommandSpec(
            name = "diff_apply",
            description = "Apply a unified diff patch to a file",
            params = listOf(
                ParamSpec("file", "string", "File path to patch"),
                ParamSpec("patch", "string", "Unified diff patch text")
            )
        )
    )

    override suspend fun execute(call: ToolCall): Observation = runCatching {
        when (call.name) {
            "diff_files" -> {
                val f1 = (call.arguments["file1"] as? String)?.resolve()
                    ?: return@runCatching Observation.Error("diff_files: 'file1' is required")
                val f2 = (call.arguments["file2"] as? String)?.resolve()
                    ?: return@runCatching Observation.Error("diff_files: 'file2' is required")
                val ctx = call.arguments["context"]?.toString()?.toIntOrNull() ?: 3
                diffFiles(f1, f2, ctx)
            }
            "diff_strings" -> {
                val orig = call.arguments["original"] as? String
                    ?: return@runCatching Observation.Error("diff_strings: 'original' is required")
                val mod = call.arguments["modified"] as? String
                    ?: return@runCatching Observation.Error("diff_strings: 'modified' is required")
                val label = call.arguments["label"] as? String ?: "text"
                diffStrings(orig, mod, label)
            }
            "diff_apply" -> {
                val file = (call.arguments["file"] as? String)?.resolve()
                    ?: return@runCatching Observation.Error("diff_apply: 'file' is required")
                val patch = call.arguments["patch"] as? String
                    ?: return@runCatching Observation.Error("diff_apply: 'patch' is required")
                applyPatch(file, patch)
            }
            else -> Observation.Error("Unknown diff command: ${call.name}")
        }
    }.getOrElse { Observation.Error(it.message ?: "Diff error") }

    private fun diffFiles(f1: String, f2: String, ctx: Int): Observation {
        if (!File(f1).exists()) return Observation.Error("File not found: $f1")
        if (!File(f2).exists()) return Observation.Error("File not found: $f2")
        return runShell(listOf("diff", "-u", "--label", f1, "--label", f2, "-U", ctx.toString(), f1, f2),
            allowNonZero = true)
    }

    private fun diffStrings(original: String, modified: String, label: String): Observation {
        val tmp1 = File.createTempFile("diff_orig_", ".txt").also { it.writeText(original); it.deleteOnExit() }
        val tmp2 = File.createTempFile("diff_mod_", ".txt").also { it.writeText(modified); it.deleteOnExit() }
        return runShell(listOf("diff", "-u", "--label", "a/$label", "--label", "b/$label", tmp1.path, tmp2.path),
            allowNonZero = true)
    }

    private fun applyPatch(file: String, patch: String): Observation {
        val patchFile = File.createTempFile("patch_", ".patch").also { it.writeText(patch); it.deleteOnExit() }
        // --forward prevents double-applying; --reject-file=- discards rejects
        val result = runShell(listOf("patch", "--forward", file, patchFile.path), allowNonZero = false)
        return if (result is Observation.Success) Observation.Success("Patched $file successfully")
        else result
    }

    private fun runShell(args: List<String>, allowNonZero: Boolean): Observation {
        val p = ProcessBuilder(args).redirectErrorStream(true).start()
        val completed = p.waitFor(30, TimeUnit.SECONDS)
        if (!completed) { p.destroyForcibly(); return Observation.Error("Command timed out") }
        val out = p.inputStream.bufferedReader().readText().trimEnd()
        return if (p.exitValue() == 0 || (allowNonZero && out.isNotBlank()))
            Observation.Success(out.ifBlank { "(no diff)" })
        else
            Observation.Error("Exit ${p.exitValue()}: $out")
    }

    private fun String.resolve() = replace("~", System.getProperty("user.home"))
}
