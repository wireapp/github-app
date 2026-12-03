package com.wire.github

import com.wire.github.metrics.UsageMetrics
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.WireMessage
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertNull

class GitHubCommandHandlerTest {
    private val redisService = mockk<RedisService>()
    private val usageMetrics = mockk<UsageMetrics>(relaxed = true)
    private val handler = GitHubCommandHandler(
        redisService = redisService,
        usageMetrics = usageMetrics,
        host = "https://github-app.example.com/",
        generateSecret = { GENERATED_SECRET },
        generateActionsToken = { GENERATED_ACTIONS_TOKEN }
    )

    @Test
    fun `help lists all available commands`() {
        val response = handler.response("/GITHUB HELP", CONVERSATION_ID)

        assertContains(response.orEmpty(), GitHubCommandHandler.WEBHOOK_HELP_COMMAND)
        assertContains(response.orEmpty(), GitHubCommandHandler.ACTIONS_HELP_COMMAND)
        verify(exactly = 1) { usageMetrics.onHelpCommand() }
    }

    @Test
    fun `webhook help includes webhook URL and token`() {
        every { redisService.getWebhookSecret(CONVERSATION_ID) } returns EXISTING_SECRET

        val response = handler.response(GitHubCommandHandler.WEBHOOK_HELP_COMMAND, CONVERSATION_ID)

        assertContains(
            response.orEmpty(),
            "https://github-app.example.com/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}"
        )
        assertContains(response.orEmpty(), EXISTING_SECRET)
        verify(exactly = 1) { usageMetrics.onHelpCommand() }
    }

    @Test
    fun `Actions help includes endpoint token and reusable action`() {
        every {
            redisService.getActionSecret(CONVERSATION_ID)
        } returns EXISTING_ACTIONS_TOKEN

        val response = handler.response(GitHubCommandHandler.ACTIONS_HELP_COMMAND, CONVERSATION_ID)

        assertContains(
            response.orEmpty(),
            "https://github-app.example.com/actions/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}"
        )
        assertContains(response.orEmpty(), EXISTING_ACTIONS_TOKEN)
        assertContains(response.orEmpty(), "wireapp/github-app/.github/actions/notify-wire@v1")
        assertContains(response.orEmpty(), "webhook-url")
        assertContains(response.orEmpty(), "token")
        verify(exactly = 1) { usageMetrics.onHelpCommand() }
    }

    @Test
    fun `webhook setup generated for app onboarding is not counted as a help command`() {
        every { redisService.getWebhookSecret(CONVERSATION_ID) } returns EXISTING_SECRET

        handler.webhookHelp(CONVERSATION_ID)

        verify(exactly = 0) { usageMetrics.onHelpCommand() }
    }

    @Test
    fun `webhook help stores and returns a generated secret when none exists`() {
        every { redisService.getWebhookSecret(CONVERSATION_ID) } returns null
        every { redisService.setWebhookSecret(CONVERSATION_ID, GENERATED_SECRET) } returns Unit

        val response = handler.webhookHelp(CONVERSATION_ID)

        assertContains(response, GENERATED_SECRET)
        verify(exactly = 1) {
            redisService.setWebhookSecret(CONVERSATION_ID, GENERATED_SECRET)
        }
    }

    @Test
    fun `Actions help stores and returns a generated secret when none exists`() {
        every { redisService.getActionSecret(CONVERSATION_ID) } returns null
        every {
            redisService.setActionSecret(
                CONVERSATION_ID,
                GENERATED_ACTIONS_TOKEN
            )
        } returns Unit

        val response = handler.response(GitHubCommandHandler.ACTIONS_HELP_COMMAND, CONVERSATION_ID)

        assertContains(response.orEmpty(), GENERATED_ACTIONS_TOKEN)
        verify(exactly = 1) {
            redisService.setActionSecret(CONVERSATION_ID, GENERATED_ACTIONS_TOKEN)
        }
    }

    @Test
    fun `old singular token command is ignored`() {
        assertNull(handler.response("/github token", CONVERSATION_ID))
        verify(exactly = 0) { usageMetrics.onHelpCommand() }
    }

    @Test
    fun `unknown command is ignored`() {
        assertNull(handler.response("/github unknown", CONVERSATION_ID))
        verify(exactly = 0) { usageMetrics.onHelpCommand() }
    }

    @Test
    fun `map registers the selected user with its domain`() {
        val user = QualifiedId(UUID.randomUUID(), "other.example.com")
        val command = "/github map Octocat @Wire User"
        every { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", user) } returns Unit

        val response = handler.response(
            command,
            CONVERSATION_ID,
            listOf(WireMessage.Mention(user, command.indexOf("@Wire"), "@Wire User".length))
        )

        assertContains(response.orEmpty(), "Mapped GitHub @Octocat")
        verify(exactly = 1) { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", user) }
    }

    @Test
    fun `map rejects plain text users invalid logins and misplaced mentions`() {
        val user = QualifiedId(UUID.randomUUID(), "example.com")
        for (command in listOf(
            "/github map octocat @User",
            "/github map bad/name @User",
            "/github map"
        )) {
            assertContains(handler.response(command, CONVERSATION_ID).orEmpty(), "Usage:")
            assertContains(
                handler
                    .response(
                        command,
                        CONVERSATION_ID,
                        listOf(WireMessage.Mention(user, 0, 5))
                    ).orEmpty(),
                "Usage:"
            )
        }
        verify(exactly = 0) { redisService.setAuthorMapping(any(), any(), any()) }
    }

    @Test
    fun `map accepts trailing whitespace but rejects extra text and unrelated commands`() {
        val user = QualifiedId(UUID.randomUUID(), "other.example.com")
        val command = "/github map Octocat @Wire User"
        val mentions = listOf(WireMessage.Mention(user, command.indexOf("@Wire"), 10))
        every { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", user) } returns Unit

        assertContains(
            handler.response("$command  ", CONVERSATION_ID, mentions).orEmpty(),
            "Mapped"
        )
        assertContains(
            handler.response("$command extra", CONVERSATION_ID, mentions).orEmpty(),
            "Usage:"
        )
        assertNull(
            handler.response("/github mapping Octocat @Wire User", CONVERSATION_ID, mentions)
        )
        assertNull(handler.response("hello /github map", CONVERSATION_ID, mentions))
        verify(exactly = 1) { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", user) }
    }

    private companion object {
        val CONVERSATION_ID = QualifiedId(UUID.randomUUID(), "conversation.example.com")
        const val EXISTING_SECRET = "existing-secret"
        const val GENERATED_SECRET = "generated-secret"
        const val EXISTING_ACTIONS_TOKEN = "existing-actions-token"
        const val GENERATED_ACTIONS_TOKEN = "generated-actions-token"
    }
}
