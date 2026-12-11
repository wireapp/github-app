package com.wire.github

import com.wire.github.metrics.UsageMetrics
import com.wire.sdk.exception.WireException
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.WireMessage
import com.wire.sdk.model.WireUser
import io.mockk.every
import io.mockk.coEvery
import io.mockk.coVerify
import io.lettuce.core.RedisException
import kotlinx.coroutines.runBlocking
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GitHubCommandHandlerTest {
    private val redisService = mockk<RedisService>()
    private val usageMetrics = mockk<UsageMetrics>(relaxed = true)
    private val getUsers = mockk<suspend (List<QualifiedId>) -> List<WireUser>>()
    private val handler = GitHubCommandHandler(
        redisService = redisService,
        usageMetrics = usageMetrics,
        getUsers = getUsers,
        host = "https://github-app.example.com/",
        generateSecret = { GENERATED_SECRET },
        generateActionsToken = { GENERATED_ACTIONS_TOKEN }
    )

    @Test
    fun `help lists all available commands`() =
        runBlocking {
            val response = handler.response("/GITHUB HELP", CONVERSATION_ID)

            assertContains(response.orEmpty(), GitHubCommandHandler.WEBHOOK_HELP_COMMAND)
            assertContains(response.orEmpty(), GitHubCommandHandler.ACTIONS_HELP_COMMAND)
            verify(exactly = 1) { usageMetrics.onHelpCommand() }
        }

    @Test
    fun `webhook help includes webhook URL and token`() =
        runBlocking {
            every { redisService.getWebhookSecret(CONVERSATION_ID) } returns EXISTING_SECRET

            val response = handler.response(
                GitHubCommandHandler.WEBHOOK_HELP_COMMAND,
                CONVERSATION_ID
            )

            assertContains(
                response.orEmpty(),
                "https://github-app.example.com/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}"
            )
            assertContains(response.orEmpty(), EXISTING_SECRET)
            verify(exactly = 1) { usageMetrics.onHelpCommand() }
        }

    @Test
    fun `Actions help includes endpoint token and reusable action`() =
        runBlocking {
            every {
                redisService.getActionSecret(CONVERSATION_ID)
            } returns EXISTING_ACTIONS_TOKEN

            val response = handler.response(
                GitHubCommandHandler.ACTIONS_HELP_COMMAND,
                CONVERSATION_ID
            )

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
    fun `webhook setup generated for app onboarding is not counted as a help command`() =
        runBlocking {
            every { redisService.getWebhookSecret(CONVERSATION_ID) } returns EXISTING_SECRET

            handler.webhookHelp(CONVERSATION_ID)

            verify(exactly = 0) { usageMetrics.onHelpCommand() }
        }

    @Test
    fun `webhook help stores and returns a generated secret when none exists`() =
        runBlocking {
            every { redisService.getWebhookSecret(CONVERSATION_ID) } returns null
            every { redisService.setWebhookSecret(CONVERSATION_ID, GENERATED_SECRET) } returns Unit

            val response = handler.webhookHelp(CONVERSATION_ID)

            assertContains(response, GENERATED_SECRET)
            verify(exactly = 1) {
                redisService.setWebhookSecret(CONVERSATION_ID, GENERATED_SECRET)
            }
        }

    @Test
    fun `Actions help stores and returns a generated secret when none exists`() =
        runBlocking {
            every { redisService.getActionSecret(CONVERSATION_ID) } returns null
            every {
                redisService.setActionSecret(
                    CONVERSATION_ID,
                    GENERATED_ACTIONS_TOKEN
                )
            } returns Unit

            val response = handler.response(
                GitHubCommandHandler.ACTIONS_HELP_COMMAND,
                CONVERSATION_ID
            )

            assertContains(response.orEmpty(), GENERATED_ACTIONS_TOKEN)
            verify(exactly = 1) {
                redisService.setActionSecret(CONVERSATION_ID, GENERATED_ACTIONS_TOKEN)
            }
        }

    @Test
    fun `old singular token command is ignored`() =
        runBlocking {
            assertNull(handler.response("/github token", CONVERSATION_ID))
            verify(exactly = 0) { usageMetrics.onHelpCommand() }
        }

    @Test
    fun `unknown command is ignored`() =
        runBlocking {
            assertNull(handler.response("/github unknown", CONVERSATION_ID))
            verify(exactly = 0) { usageMetrics.onHelpCommand() }
        }

    @Test
    fun `map me registers the sender with its domain without a mention`() =
        runBlocking {
            val sender = QualifiedId(UUID.randomUUID(), "sender.example.com")
            every { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", sender) } returns Unit

            val response = handler.response(
                "/github map Octocat @me",
                CONVERSATION_ID,
                senderId = sender
            )

            assertEquals(
                GitHubCommandHandler.Response.Reaction("✅"),
                response
            )
            verify(
                exactly = 1
            ) { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", sender) }
        }

    @Test
    fun `map me rejects missing sender invalid login and extra text`() =
        runBlocking {
            val sender = QualifiedId(UUID.randomUUID(), "sender.example.com")
            assertContains(
                handler.response("/github map octocat @me", CONVERSATION_ID).orEmpty(),
                "Usage:"
            )
            for (command in listOf("/github map bad/name @me", "/github map octocat @me extra")) {
                assertContains(
                    handler.response(command, CONVERSATION_ID, senderId = sender).orEmpty(),
                    "Usage:"
                )
            }
            verify(exactly = 0) { redisService.setAuthorMapping(any(), any(), any()) }
        }

    @Test
    fun `map registers the selected user with its domain`() =
        runBlocking {
            val user = QualifiedId(UUID.randomUUID(), "other.example.com")
            val command = "/github map Octocat @Wire User"
            every { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", user) } returns Unit

            val response = handler.response(
                command,
                CONVERSATION_ID,
                listOf(WireMessage.Mention(user, command.indexOf("@Wire"), "@Wire User".length))
            )

            assertEquals(
                GitHubCommandHandler.Response.Reaction("✅"),
                response
            )
            verify(exactly = 1) { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", user) }
        }

    @Test
    fun `map rejects plain text users invalid logins and misplaced mentions`() =
        runBlocking {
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
    fun `map accepts trailing whitespace but rejects extra text and unrelated commands`() =
        runBlocking {
            val user = QualifiedId(UUID.randomUUID(), "other.example.com")
            val command = "/github map Octocat @Wire User"
            val mentions = listOf(WireMessage.Mention(user, command.indexOf("@Wire"), 10))
            every { redisService.setAuthorMapping(CONVERSATION_ID, "Octocat", user) } returns Unit

            assertEquals(
                GitHubCommandHandler.Response.Reaction("✅"),
                handler.response("$command  ", CONVERSATION_ID, mentions)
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

    @Test
    fun `map reacts with failure on storage failure`() =
        runBlocking {
            val sender = QualifiedId(UUID.randomUUID(), "sender.example.com")
            every { redisService.setAuthorMapping(any(), any(), any()) } throws
                RedisException("private storage details")

            val response = handler.response(
                "/github map octocat @me",
                CONVERSATION_ID,
                senderId = sender
            )

            assertEquals(GitHubCommandHandler.Response.Reaction("❌"), response)
            val command = "/github map octocat @Wire User"
            assertEquals(
                GitHubCommandHandler.Response.Reaction("❌"),
                handler.response(
                    command,
                    CONVERSATION_ID,
                    listOf(WireMessage.Mention(sender, command.indexOf("@Wire"), 10))
                )
            )
        }

    @Test
    fun `list shows all mappings including case variants in this conversation`() =
        runBlocking {
            val user = QualifiedId(UUID.randomUUID(), "other.example.com")
            every { redisService.getAuthorMappings(CONVERSATION_ID) } returns
                linkedMapOf("zebra" to user, "Octocat" to user, "octocat" to user)

            val profile = mockk<WireUser>()
            every { profile.id } returns user
            every { profile.name } returns "Alice Example"
            coEvery { getUsers(listOf(user)) } returns listOf(profile)

            val response = handler.response("/GITHUB  MAP LIST  ", CONVERSATION_ID).orEmpty()

            assertContains(response, "@Octocat → Alice Example")
            assertContains(response, "@octocat → Alice Example")
            assertContains(response, "@zebra → Alice Example")
            coVerify(exactly = 1) { getUsers(listOf(user)) }
            verify(exactly = 0) { redisService.setAuthorMapping(any(), any(), any()) }
        }

    @Test
    fun `list reports empty mappings and reacts with failure on storage failure`() =
        runBlocking {
            every { redisService.getAuthorMappings(CONVERSATION_ID) } returns emptyMap()
            assertEquals(
                "No GitHub mappings in this conversation.",
                handler.response("/github map list", CONVERSATION_ID).orEmpty()
            )
            every { redisService.getAuthorMappings(CONVERSATION_ID) } throws
                RedisException("private storage details")
            assertEquals(
                GitHubCommandHandler.Response.Reaction("❌"),
                handler.response("/github map list", CONVERSATION_ID)
            )
        }

    @Test
    fun `list uses a name placeholder for unavailable profiles`() =
        runBlocking {
            val user = QualifiedId(UUID.randomUUID(), "other.example.com")
            every { redisService.getAuthorMappings(CONVERSATION_ID) } returns
                mapOf("octocat" to user)
            coEvery { getUsers(listOf(user)) } returns emptyList()

            assertEquals(
                "GitHub mappings in this conversation:\n@octocat → Unknown user",
                handler.response("/github map list", CONVERSATION_ID).orEmpty()
            )
        }

    @Test
    fun `list reacts with failure on profile lookup failure`() =
        runBlocking {
            val user = QualifiedId(UUID.randomUUID(), "other.example.com")
            every { redisService.getAuthorMappings(CONVERSATION_ID) } returns
                mapOf("octocat" to user)
            coEvery { getUsers(listOf(user)) } throws WireException.InvalidParameter()

            assertEquals(
                GitHubCommandHandler.Response.Reaction("❌"),
                handler.response("/github map list", CONVERSATION_ID)
            )
        }

    @Test
    fun `unmap removes a handle and reports missing mappings`() =
        runBlocking {
            every { redisService.removeAuthorMapping(CONVERSATION_ID, "Octocat") } returns true
            assertEquals(
                GitHubCommandHandler.Response.Reaction("✅"),
                handler.response("/GITHUB UNMAP @Octocat  ", CONVERSATION_ID)
            )
            every { redisService.removeAuthorMapping(CONVERSATION_ID, "Octocat") } returns false
            assertEquals(
                GitHubCommandHandler.Response.Reaction("❌"),
                handler.response("/github unmap Octocat", CONVERSATION_ID)
            )
        }

    @Test
    fun `unmap rejects invalid syntax without deleting anything`() =
        runBlocking {
            for (command in listOf(
                "/github unmap",
                "/github unmap bad/name",
                "/github unmap octocat extra"
            )) {
                assertContains(handler.response(command, CONVERSATION_ID).orEmpty(), "Usage:")
            }
            assertNull(handler.response("/github unmapping octocat", CONVERSATION_ID))
            verify(exactly = 0) { redisService.removeAuthorMapping(any(), any()) }
        }

    @Test
    fun `unmap reacts with failure on storage failure`() =
        runBlocking {
            every { redisService.removeAuthorMapping(CONVERSATION_ID, "octocat") } throws
                RedisException("private storage details")
            assertEquals(
                GitHubCommandHandler.Response.Reaction("❌"),
                handler.response("/github unmap octocat", CONVERSATION_ID)
            )
        }

    @Test
    fun `selected mention named me takes precedence over sender`() =
        runBlocking {
            val sender = QualifiedId(UUID.randomUUID(), "sender.example.com")
            val selected = QualifiedId(UUID.randomUUID(), "selected.example.com")
            val command = "/github map octocat @me"
            every { redisService.setAuthorMapping(CONVERSATION_ID, "octocat", selected) } returns
                Unit
            handler.response(
                command,
                CONVERSATION_ID,
                listOf(WireMessage.Mention(selected, command.indexOf("@me"), 3)),
                sender
            )
            verify(
                exactly = 1
            ) { redisService.setAuthorMapping(CONVERSATION_ID, "octocat", selected) }
        }

    @Test
    fun `self mapping accepts mixed case`() =
        runBlocking {
            val sender = QualifiedId(UUID.randomUUID(), "sender.example.com")
            every { redisService.setAuthorMapping(CONVERSATION_ID, "octocat", sender) } returns Unit
            handler.response("/github map octocat @Me", CONVERSATION_ID, senderId = sender)
            verify(
                exactly = 1
            ) { redisService.setAuthorMapping(CONVERSATION_ID, "octocat", sender) }
        }

    @Test
    fun `list escapes display names and handles blank names`() =
        runBlocking {
            val user = QualifiedId(UUID.randomUUID(), "user.example.com")
            val profile = mockk<WireUser>()
            every { profile.id } returns user
            every { redisService.getAuthorMappings(CONVERSATION_ID) } returns
                mapOf("octocat" to user)
            coEvery { getUsers(listOf(user)) } returns listOf(profile)
            every { profile.name } returns "*Alice*\nExample"
            assertEquals(
                "GitHub mappings in this conversation:\n@octocat → \\*Alice\\* Example",
                handler.response("/github map list", CONVERSATION_ID).orEmpty()
            )
            every { profile.name } returns "  "
            assertContains(
                handler.response("/github map list", CONVERSATION_ID).orEmpty(),
                "Unknown user"
            )
        }

    private fun GitHubCommandHandler.Response?.orEmpty(): String =
        (this as? GitHubCommandHandler.Response.Message)?.text.orEmpty()

    private companion object {
        val CONVERSATION_ID = QualifiedId(UUID.randomUUID(), "conversation.example.com")
        const val EXISTING_SECRET = "existing-secret"
        const val GENERATED_SECRET = "generated-secret"
        const val EXISTING_ACTIONS_TOKEN = "existing-actions-token"
        const val GENERATED_ACTIONS_TOKEN = "generated-actions-token"
    }
}
