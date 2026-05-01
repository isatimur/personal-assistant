package com.assistant.agent

import com.assistant.domain.*
import com.assistant.ports.*
import com.assistant.workspace.WorkspaceLoader
import io.mockk.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SkillExtractionPluginTest {

    @TempDir
    lateinit var tmpDir: File

    private val llm = mockk<LlmPort>()
    private val memory = mockk<MemoryPort>()
    private val session = Session("s1", "user1", Channel.TELEGRAM)

    private fun plugin(scope: TestScope) = SkillExtractionPlugin(llm, memory, WorkspaceLoader(tmpDir), scope)

    @Test
    fun `does not call LLM when steps is 1`() = runTest {
        val plugin = plugin(this)
        plugin.onResponse(session, "Hello!", steps = 1)
        testScheduler.advanceUntilIdle()
        coVerify(exactly = 0) { llm.complete(any()) }
    }

    @Test
    fun `does not save skill when LLM returns NO_SKILL`() = runTest {
        val workspace = mockk<WorkspaceLoader>()
        coEvery { memory.history(any(), any()) } returns listOf(
            Message("user1", "run my deploy script", Channel.TELEGRAM),
            Message("assistant", "Done, deployed.", Channel.TELEGRAM)
        )
        coEvery { workspace.loadSkillManifest() } returns emptyList()
        coEvery { llm.complete(any()) } returns "NO_SKILL"

        val plugin = SkillExtractionPlugin(llm, memory, workspace, this)
        plugin.onResponse(session, "Done, deployed.", steps = 3)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 0) { workspace.saveSkill(any(), any(), any(), any()) }
    }

    @Test
    fun `saves skill when LLM returns valid draft`() = runTest {
        val workspace = mockk<WorkspaceLoader>()
        coEvery { memory.history(any(), any()) } returns listOf(
            Message("user1", "deploy to prod", Channel.TELEGRAM),
            Message("assistant", "Deployed using rsync.", Channel.TELEGRAM)
        )
        coEvery { workspace.loadSkillManifest() } returns emptyList()
        coEvery { workspace.saveSkill(any(), any(), any(), any()) } just Runs
        coEvery { llm.complete(any()) } returns """
            name: deploy-to-prod
            description: Deploys the app to production via rsync
            triggers: deploy, ship to prod
            body:
              - Run ./gradlew shadowJar
              - rsync the JAR to server
        """.trimIndent()

        val plugin = SkillExtractionPlugin(llm, memory, workspace, this)
        plugin.onResponse(session, "Deployed.", steps = 2)
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) {
            workspace.saveSkill(
                name = match { it.contains("deploy") },
                description = any(),
                triggers = any(),
                body = any()
            )
        }
    }

    @Test
    fun `does not crash when LLM throws`() = runTest {
        coEvery { memory.history(any(), any()) } returns emptyList()
        coEvery { llm.complete(any()) } throws RuntimeException("LLM unavailable")

        val plugin = plugin(this)
        // onResponse is a suspend fun — call it directly and verify no exception escapes
        plugin.onResponse(session, "response", steps = 2)
        testScheduler.advanceUntilIdle()
        // Reaching here means the plugin correctly swallowed the LLM exception
    }
}
