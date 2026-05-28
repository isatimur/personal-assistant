package com.assistant.tools.git

import com.assistant.domain.*
import com.assistant.ports.CommandSpec
import com.assistant.ports.ParamSpec
import com.assistant.ports.ToolPort
import java.io.File
import java.util.concurrent.TimeUnit

class GitTool(
    private val workDir: String = System.getProperty("user.home"),
    private val timeoutSeconds: Long = 30,
    private val maxOutputChars: Int = 20_000
) : ToolPort {
    override val name = "git"
    override val description = "Full Git operations: status, diff, log, add, commit, push, pull, branch, checkout, show, blame"

    override fun commands(): List<CommandSpec> = listOf(
        CommandSpec(
            name = "git_status",
            description = "Show working tree status",
            params = listOf(
                ParamSpec("repo", "string", "Repository path (default: git tool's workDir)", required = false)
            )
        ),
        CommandSpec(
            name = "git_diff",
            description = "Show changes. Pass staged=true for staged diff, or path for a specific file.",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("staged", "boolean", "Show staged changes (default: false)", required = false),
                ParamSpec("path", "string", "Limit diff to this file path", required = false),
                ParamSpec("ref", "string", "Diff against this ref (e.g. 'HEAD~1', 'main')", required = false)
            )
        ),
        CommandSpec(
            name = "git_log",
            description = "Show commit history",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("count", "integer", "Number of commits to show (default: 20)", required = false),
                ParamSpec("path", "string", "Limit log to this file path", required = false),
                ParamSpec("oneline", "boolean", "One line per commit (default: true)", required = false)
            )
        ),
        CommandSpec(
            name = "git_add",
            description = "Stage files for commit",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("paths", "string", "Space-separated file paths to stage, or '.' for all")
            )
        ),
        CommandSpec(
            name = "git_commit",
            description = "Create a commit with a message",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("message", "string", "Commit message"),
                ParamSpec("all", "boolean", "Stage all tracked changes before committing (-a flag)", required = false)
            )
        ),
        CommandSpec(
            name = "git_push",
            description = "Push commits to remote",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("remote", "string", "Remote name (default: origin)", required = false),
                ParamSpec("branch", "string", "Branch name (default: current branch)", required = false)
            )
        ),
        CommandSpec(
            name = "git_pull",
            description = "Pull changes from remote",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("remote", "string", "Remote name (default: origin)", required = false),
                ParamSpec("branch", "string", "Branch name (default: current branch)", required = false)
            )
        ),
        CommandSpec(
            name = "git_branch",
            description = "List or create branches",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("create", "string", "Name of new branch to create", required = false),
                ParamSpec("all", "boolean", "List all branches including remote (default: false)", required = false)
            )
        ),
        CommandSpec(
            name = "git_checkout",
            description = "Switch to a branch or restore files",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("target", "string", "Branch name or file path to checkout"),
                ParamSpec("create", "boolean", "Create and checkout a new branch (-b flag)", required = false)
            )
        ),
        CommandSpec(
            name = "git_show",
            description = "Show a commit or object",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("ref", "string", "Commit ref or SHA (default: HEAD)", required = false)
            )
        ),
        CommandSpec(
            name = "git_blame",
            description = "Show who last modified each line of a file",
            params = listOf(
                ParamSpec("repo", "string", "Repository path", required = false),
                ParamSpec("path", "string", "File path to blame")
            )
        )
    )

    override suspend fun execute(call: ToolCall): Observation {
        val repo = (call.arguments["repo"] as? String)
            ?.replace("~", System.getProperty("user.home"))
            ?: workDir
        return when (call.name) {
            "git_status" -> run(repo, listOf("git", "status", "--short", "--branch"))
            "git_diff" -> {
                val staged = call.arguments["staged"]?.toString()?.lowercase() == "true"
                val path = call.arguments["path"] as? String
                val ref = call.arguments["ref"] as? String
                val args = buildList {
                    add("git"); add("diff")
                    if (staged) add("--cached")
                    if (ref != null) add(ref)
                    if (path != null) { add("--"); add(path) }
                }
                run(repo, args)
            }
            "git_log" -> {
                val count = call.arguments["count"]?.toString()?.toIntOrNull() ?: 20
                val path = call.arguments["path"] as? String
                val oneline = call.arguments["oneline"]?.toString()?.lowercase() != "false"
                val args = buildList {
                    add("git"); add("log"); add("-n"); add(count.toString())
                    if (oneline) add("--oneline")
                    if (path != null) { add("--"); add(path) }
                }
                run(repo, args)
            }
            "git_add" -> {
                val paths = (call.arguments["paths"] as? String)?.trim()
                    ?: return Observation.Error("git_add: 'paths' is required")
                run(repo, listOf("git", "add") + paths.split(" ").filter { it.isNotBlank() })
            }
            "git_commit" -> {
                val message = (call.arguments["message"] as? String)?.trim()
                    ?: return Observation.Error("git_commit: 'message' is required")
                val all = call.arguments["all"]?.toString()?.lowercase() == "true"
                val args = buildList {
                    add("git"); add("commit")
                    if (all) add("-a")
                    add("-m"); add(message)
                }
                run(repo, args)
            }
            "git_push" -> {
                val remote = call.arguments["remote"] as? String ?: "origin"
                val branch = call.arguments["branch"] as? String
                val args = buildList {
                    add("git"); add("push"); add(remote)
                    if (branch != null) add(branch)
                }
                run(repo, args)
            }
            "git_pull" -> {
                val remote = call.arguments["remote"] as? String ?: "origin"
                val branch = call.arguments["branch"] as? String
                val args = buildList {
                    add("git"); add("pull"); add(remote)
                    if (branch != null) add(branch)
                }
                run(repo, args)
            }
            "git_branch" -> {
                val create = call.arguments["create"] as? String
                val all = call.arguments["all"]?.toString()?.lowercase() == "true"
                val args = buildList {
                    add("git"); add("branch")
                    when {
                        create != null -> add(create)
                        all -> add("-a")
                        else -> add("-v")
                    }
                }
                run(repo, args)
            }
            "git_checkout" -> {
                val target = (call.arguments["target"] as? String)
                    ?: return Observation.Error("git_checkout: 'target' is required")
                val create = call.arguments["create"]?.toString()?.lowercase() == "true"
                val args = buildList {
                    add("git"); add("checkout")
                    if (create) add("-b")
                    add(target)
                }
                run(repo, args)
            }
            "git_show" -> {
                val ref = call.arguments["ref"] as? String ?: "HEAD"
                run(repo, listOf("git", "show", "--stat", ref))
            }
            "git_blame" -> {
                val path = (call.arguments["path"] as? String)
                    ?: return Observation.Error("git_blame: 'path' is required")
                run(repo, listOf("git", "blame", path))
            }
            else -> Observation.Error("Unknown git command: ${call.name}")
        }
    }

    private fun run(workingDir: String, args: List<String>): Observation = runCatching {
        val dir = File(workingDir)
        val process = ProcessBuilder(args)
            .directory(dir)
            .redirectErrorStream(true)
            .start()
        val completed = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!completed) {
            process.destroyForcibly()
            return Observation.Error("git command timed out after ${timeoutSeconds}s")
        }
        val output = process.inputStream.bufferedReader().readText()
        val truncated = if (output.length > maxOutputChars)
            output.take(maxOutputChars) + "\n[truncated]"
        else output
        if (process.exitValue() == 0 || truncated.isNotBlank())
            Observation.Success(truncated.ifBlank { "(no output)" })
        else
            Observation.Error("git exited ${process.exitValue()}: $truncated")
    }.getOrElse { Observation.Error(it.message ?: "git error") }
}
