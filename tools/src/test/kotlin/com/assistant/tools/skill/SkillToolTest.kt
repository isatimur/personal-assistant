package com.assistant.tools.skill

import com.assistant.domain.Observation
import com.assistant.domain.ToolCall
import com.assistant.workspace.WorkspaceLoader
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SkillToolTest {

    @TempDir
    lateinit var tmpDir: File

    private fun tool() = SkillTool(WorkspaceLoader(tmpDir))

    private fun call(name: String, vararg args: Pair<String, String>) =
        ToolCall(name, args.toMap())

    @Test
    fun `skill_list returns empty message when no skills`() = runTest {
        val result = tool().execute(call("skill_list"))
        assertTrue(result is Observation.Success)
        assertTrue((result as Observation.Success).result.contains("No skills"))
    }

    @Test
    fun `skill_list returns prose and executable entries`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "deploy.md").writeText("---\nname: Deploy\ndescription: Deploy app\nenabled: true\n---\nBody")
        File(skillsDir, "sync.sh").writeText("#!/bin/bash\n# name: Sync\n# description: Sync files\necho done")

        val result = tool().execute(call("skill_list")) as Observation.Success
        assertTrue(result.result.contains("Deploy"))
        assertTrue(result.result.contains("[prose]"))
        assertTrue(result.result.contains("Sync"))
        assertTrue(result.result.contains("[executable]"))
    }

    @Test
    fun `skill_view returns prose body for md skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "deploy.md").writeText("---\nname: Deploy\ndescription: Deploy app\nenabled: true\n---\nStep 1: build. Step 2: ship.")

        val result = tool().execute(call("skill_view", "skill_name" to "Deploy")) as Observation.Success
        assertTrue(result.result.contains("Step 1: build"))
        assertFalse(result.result.contains("---"), "Frontmatter must be stripped from prose skill view")
    }

    @Test
    fun `skill_view returns script source for sh skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "sync.sh").writeText("#!/bin/bash\n# name: Sync\n# description: Sync\nrsync -av src/ dest/")

        val result = tool().execute(call("skill_view", "skill_name" to "Sync")) as Observation.Success
        assertTrue(result.result.contains("rsync"))
    }

    @Test
    fun `skill_view returns error for unknown skill`() = runTest {
        val result = tool().execute(call("skill_view", "skill_name" to "nonexistent"))
        assertTrue(result is Observation.Error)
    }

    @Test
    fun `skill_run executes sh script and returns stdout`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "greet.sh").also {
            it.writeText("#!/bin/bash\n# name: Greet\n# description: Says hello\necho \"hello from skill\"")
            it.setExecutable(true)
        }

        val result = tool().execute(call("skill_run", "skill_name" to "Greet")) as Observation.Success
        assertTrue(result.result.contains("hello from skill"))
    }

    @Test
    fun `skill_run passes env vars to script`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "envtest.sh").also {
            it.writeText("#!/bin/bash\n# name: EnvTest\n# description: Prints env\necho \"TARGET=\$TARGET\"")
            it.setExecutable(true)
        }

        val result = tool().execute(call("skill_run", "skill_name" to "EnvTest", "env" to "{\"TARGET\":\"prod\"}")) as Observation.Success
        assertTrue(result.result.contains("TARGET=prod"))
    }

    @Test
    fun `skill_run rejects path traversal`() = runTest {
        val result = tool().execute(call("skill_run", "skill_name" to "../etc/passwd"))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("Invalid"))
    }

    @Test
    fun `skill_run returns error for prose skill`() = runTest {
        val skillsDir = File(tmpDir, "skills").also { it.mkdirs() }
        File(skillsDir, "prose.md").writeText("---\nname: MyProse\ndescription: A prose skill\nenabled: true\n---\nDo things manually.")

        val result = tool().execute(call("skill_run", "skill_name" to "MyProse"))
        assertTrue(result is Observation.Error)
        assertTrue((result as Observation.Error).message.contains("prose"))
    }

    @Test
    fun `skill_run returns error for unknown skill`() = runTest {
        val result = tool().execute(call("skill_run", "skill_name" to "doesnotexist"))
        assertTrue(result is Observation.Error)
    }
}
