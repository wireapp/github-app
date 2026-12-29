package com.wire.github

import com.wire.github.metrics.UsageMetrics
import com.wire.github.util.TemplateHandler
import com.wire.github.util.KtxSerializer
import com.wire.github.response.model.GitHubResponse
import com.wire.sdk.WireAppSdk
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.WireMessage
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import io.ktor.client.request.header
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import org.koin.core.context.GlobalContext
import org.koin.core.context.loadKoinModules
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

class ApplicationTest {
    @BeforeTest
    fun setupKoin() {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        val mockWireAppSdk = mockk<WireAppSdk>(relaxed = true)

        startKoin {
            modules(
                module {
                    single { redisService }
                    single { TemplateHandler() }
                    single { mockWireAppSdk }
                    single { PrometheusMeterRegistry(PrometheusConfig.DEFAULT) }
                    single { UsageMetrics(registry = get<PrometheusMeterRegistry>()) }
                }
            )
        }
    }

    @AfterTest
    fun stopKoinAfter() {
        stopKoin()
    }

    @Test
    fun `given service is available, when GET health, then should return HTTP Status 200`() =
        testApplication {
            application {
                module()
            }
            val response = client.get("/health")

            assertEquals(HttpStatusCode.OK, response.status)
        }

    @Test
    fun `given app is added to a conversation, when GET metrics, then counter is exposed`() =
        testApplication {
            application {
                module()
            }
            GlobalContext.get().get<UsageMetrics>().onAppAddedToConversation()

            val response = client.get("/metrics")

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(
                response.bodyAsText().contains("githubapp_added_to_conversation_total 1.0")
            )
        }

    @Test
    fun `given help command is received, when GET metrics, then counter is exposed`() =
        testApplication {
            application {
                module()
            }
            val usageMetrics = GlobalContext.get().get<UsageMetrics>()
            usageMetrics.onHelpCommand()
            usageMetrics.onHelpCommand()

            val response = client.get("/metrics")

            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(
                response.bodyAsText().contains("githubapp_help_commands_total 2.0")
            )
        }

    @Test
    fun `given a delivery is rendered, when GET metrics, then funnel counters are set`() {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true

        val wireAppSdk = mockk<WireAppSdk>()
        every {
            wireAppSdk.getApplicationManager().sendMessage(message = any())
        } returns UUID.randomUUID()

        val templateHandler = mockk<TemplateHandler>()
        every {
            templateHandler.handleEvent(event = any(), response = any())
        } returns DUMMY_TEMPLATE

        loadKoinModules(
            module {
                single { redisService }
                single { wireAppSdk }
                single { templateHandler }
            }
        )

        testApplication {
            application {
                module()
            }

            client.post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                contentType(ContentType.Application.Json)
                header("X-GitHub-Event", DUMMY_EVENT)
                header("X-Hub-Signature", "sha1=$DUMMY_SIGNATURE")
                header("X-GitHub-Delivery", "delivery")
                setBody(DUMMY_PAYLOAD)
            }

            val metrics = client.get("/metrics").bodyAsText()

            assertTrue(
                metrics.contains(
                    """githubapp_webhook_events_received_total{event="$DUMMY_EVENT"} 1.0"""
                ),
                "received counter missing in:\n$metrics"
            )
            assertTrue(
                metrics.contains(
                    """githubapp_notifications_sent_total{event="$DUMMY_EVENT"} 1.0"""
                ),
                "sent counter missing in:\n$metrics"
            )
        }
    }

    @Test
    fun `given no template for the event, when GET metrics, then unsupported counter is exposed`() {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true

        val wireAppSdk = mockk<WireAppSdk>(relaxed = true)

        val templateHandler = mockk<TemplateHandler>()
        every {
            templateHandler.handleEvent(event = any(), response = any())
        } returns null

        loadKoinModules(
            module {
                single { redisService }
                single { wireAppSdk }
                single { templateHandler }
            }
        )

        testApplication {
            application {
                module()
            }

            val response = client.post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                contentType(ContentType.Application.Json)
                header("X-GitHub-Event", DUMMY_EVENT)
                header("X-Hub-Signature", "sha1=$DUMMY_SIGNATURE")
                header("X-GitHub-Delivery", "delivery")
                setBody(DUMMY_PAYLOAD)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            verify(exactly = 0) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }

            val metrics = client.get("/metrics").bodyAsText()

            assertTrue(
                metrics.contains(
                    """githubapp_unsupported_events_total{action="created",event="$DUMMY_EVENT"} 1.0"""
                ),
                "unsupported counter missing in:\n$metrics"
            )
            assertTrue(
                metrics.contains("githubapp_notifications_sent_total") == false,
                "nothing should have been sent, but sent counter exists in:\n$metrics"
            )
        }
    }

    @Test
    fun `given received event, when pull_request is created, then validations are passing`() {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        every {
            redisService.isWebhookSignatureValid(
                conversationId = CONVERSATION_ID.id.toString(),
                conversationDomain = CONVERSATION_ID.domain,
                signature = "sha1=$DUMMY_SIGNATURE",
                payload = DUMMY_PAYLOAD
            )
        } returns true

        val wireAppSdk = mockk<WireAppSdk>()
        every {
            wireAppSdk.getApplicationManager().sendMessage(
                message = any()
            )
        } returns UUID.randomUUID()

        val templateHandler = mockk<TemplateHandler>()
        every {
            templateHandler.handleEvent(
                event = any(),
                response = any()
            )
        } returns DUMMY_TEMPLATE

        loadKoinModules(
            module {
                single { redisService }
                single { wireAppSdk }
                single { templateHandler }
            }
        )

        testApplication {
            application {
                configureRouting()
            }

            // Test the real route with mocked service
            val response = client.post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                contentType(ContentType.Application.Json)

                header("X-GitHub-Event", DUMMY_EVENT)
                header("X-Hub-Signature", "sha1=$DUMMY_SIGNATURE")
                header("X-GitHub-Delivery", "delivery")

                setBody(DUMMY_PAYLOAD)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            verify(exactly = 1) {
                wireAppSdk.getApplicationManager().sendMessage(
                    message = any()
                )
            }
        }
    }

    @Test
    fun `given invalid signature, when webhook is posted, then forbidden without sending`() {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns false
        val wireAppSdk = mockk<WireAppSdk>(relaxed = true)
        loadKoinModules(
            module {
                single { redisService }
                single { wireAppSdk }
            }
        )

        testApplication {
            application { configureRouting() }
            val response = client.post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                contentType(ContentType.Application.Json)
                header("X-GitHub-Event", DUMMY_EVENT)
                header("X-Hub-Signature", "sha1=wrong-signature")
                header("X-GitHub-Delivery", "delivery")
                setBody(DUMMY_PAYLOAD)
            }

            assertEquals(HttpStatusCode.Forbidden, response.status)
            verify(exactly = 0) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }
        }
    }

    @Test
    fun `given malformed payload, when webhook is posted, then bad request without sending`() {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true
        val wireAppSdk = mockk<WireAppSdk>(relaxed = true)
        loadKoinModules(
            module {
                single { redisService }
                single { wireAppSdk }
            }
        )

        testApplication {
            application { configureRouting() }
            val response = client.post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                contentType(ContentType.Application.Json)
                header("X-GitHub-Event", DUMMY_EVENT)
                header("X-Hub-Signature", "sha1=$DUMMY_SIGNATURE")
                header("X-GitHub-Delivery", "delivery")
                setBody("{")
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            verify(exactly = 0) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }
        }
    }

    @Test
    fun `given completed GitHub Actions events, when received, then messages are sent`() {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true

        val wireAppSdk = mockk<WireAppSdk>()
        every {
            wireAppSdk.getApplicationManager().sendMessage(message = any())
        } returns UUID.randomUUID()

        loadKoinModules(
            module {
                single { redisService }
                single { wireAppSdk }
            }
        )

        testApplication {
            application {
                configureRouting()
            }

            listOf("workflow_run", "workflow_job").forEach { event ->
                val response = client.post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                    contentType(ContentType.Application.Json)
                    header("X-GitHub-Event", event)
                    header("X-Hub-Signature", "sha1=$DUMMY_SIGNATURE")
                    header("X-GitHub-Delivery", "delivery-$event")
                    setBody(TestFixtures.event("$event.completed"))
                }

                assertEquals(HttpStatusCode.OK, response.status)
            }

            verify(exactly = 2) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }
        }
    }

    @Test
    fun `review request webhook mentions its mapped reviewer`() {
        val redisService = GlobalContext.get().get<RedisService>()
        val wireAppSdk = GlobalContext.get().get<WireAppSdk>()
        val userId = QualifiedId(UUID.randomUUID(), "user.example.com")
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true
        every { redisService.getAuthorMapping(CONVERSATION_ID, "Octocat") } returns userId
        val sentMessage = slot<WireMessage.Text>()
        every {
            wireAppSdk.getApplicationManager().sendMessage(message = capture(sentMessage))
        } returns UUID.randomUUID()
        testApplication {
            application { configureRouting() }
            val response = client.postReviewRequest()

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf(WireMessage.Mention(userId, 0, 8)), sentMessage.captured.mentions)
            assertTrue(sentMessage.captured.text.startsWith("@Octocat,"))
        }
    }

    @Test
    fun `review request webhook sends nothing when its reviewer is not mapped`() {
        val redisService = GlobalContext.get().get<RedisService>()
        val wireAppSdk = GlobalContext.get().get<WireAppSdk>()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true
        every { redisService.getAuthorMapping(CONVERSATION_ID, "Octocat") } returns null

        testApplication {
            application { module() }

            assertEquals(HttpStatusCode.OK, client.postReviewRequest().status)
            verify(exactly = 0) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }
            val metrics = client.get("/metrics").bodyAsText()
            assertFalse(metrics.contains("githubapp_notifications_sent_total{"))
            assertFalse(metrics.contains("githubapp_unsupported_events_total{"))
        }
    }

    @Test
    fun `review request webhook is still delivered when the mapping lookup fails`() {
        val redisService = GlobalContext.get().get<RedisService>()
        val wireAppSdk = GlobalContext.get().get<WireAppSdk>()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true
        every { redisService.getAuthorMapping(CONVERSATION_ID, "Octocat") } throws
            IllegalStateException("Redis unavailable")
        val sentMessage = slot<WireMessage.Text>()
        every {
            wireAppSdk.getApplicationManager().sendMessage(message = capture(sentMessage))
        } returns UUID.randomUUID()

        testApplication {
            application { configureRouting() }

            assertEquals(HttpStatusCode.OK, client.postReviewRequest().status)
            assertTrue(sentMessage.captured.text.startsWith("@Octocat,"))
            assertTrue(sentMessage.captured.mentions.isEmpty())
        }
    }

    @Test
    fun `opened pull request webhook is still sent when nobody is mapped`() {
        val redisService = GlobalContext.get().get<RedisService>()
        val wireAppSdk = GlobalContext.get().get<WireAppSdk>()
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true

        testApplication {
            application { configureRouting() }

            val response = client.postPullRequest(TestFixtures.event("pull_request.opened"))

            assertEquals(HttpStatusCode.OK, response.status)
            verify(exactly = 1) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }
        }
    }

    @Test
    fun `given valid bearer token, when Actions message is posted, then message is sent`() {
        val (redisService, wireAppSdk) = loadActionsDependencies(tokenValid = true)
        val sentMessage = slot<WireMessage.Text>()
        every {
            wireAppSdk.getApplicationManager().sendMessage(message = capture(sentMessage))
        } returns UUID.randomUUID()

        testApplication {
            application { configureRouting() }
            val response = client.post("/actions/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                contentType(ContentType.parse("application/json; charset=UTF-8"))
                header("Authorization", "bearer $ACTIONS_TOKEN")
                setBody("""{"text":"CI failed"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("", response.bodyAsText())
            assertEquals(CONVERSATION_ID, sentMessage.captured.conversationId)
            assertEquals("CI failed", sentMessage.captured.text)
            assertTrue(sentMessage.captured.mentions.isEmpty())
            verify(exactly = 1) {
                redisService.isActionsTokenValid(CONVERSATION_ID, ACTIONS_TOKEN)
            }
            verify(exactly = 1) { wireAppSdk.getApplicationManager().sendMessage(message = any()) }
        }
    }

    @Test
    fun `Actions message mentions an exact tagged name`() {
        val (redisService, wireAppSdk) = loadActionsDependencies(tokenValid = true)
        val userId = QualifiedId(UUID.randomUUID(), "user.example.com")
        every { redisService.getAuthorMappings(CONVERSATION_ID) } returns mapOf("octocat" to userId)
        val sentMessage = slot<WireMessage.Text>()
        every {
            wireAppSdk.getApplicationManager().sendMessage(message = capture(sentMessage))
        } returns UUID.randomUUID()

        testApplication {
            application { configureRouting() }
            val response = client.postActionsMessage(
                payload = """{"text":"🚀 @octocat: CI failed"}"""
            )

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf(WireMessage.Mention(userId, 3, 8)), sentMessage.captured.mentions)
            assertEquals("🚀 @octocat: CI failed", sentMessage.captured.text)
        }
    }

    @Test
    fun `mention lookup failures do not prevent Actions delivery`() {
        val (redisService, wireAppSdk) = loadActionsDependencies(tokenValid = true)
        val message = slot<WireMessage.Text>()
        every { wireAppSdk.getApplicationManager().sendMessage(capture(message)) } returns
            UUID.randomUUID()
        for (failure in listOf(
            IllegalStateException("Redis unavailable"),
            IllegalArgumentException("Bad ID")
        )) {
            every { redisService.getAuthorMappings(CONVERSATION_ID) } throws failure
            testApplication {
                application { configureRouting() }
                assertEquals(HttpStatusCode.OK, client.postActionsMessage().status)
                assertEquals("CI failed", message.captured.text)
                assertTrue(message.captured.mentions.isEmpty())
            }
        }
    }

    @Test
    fun `comment delivery resolves body tags and survives mention lookup failures`() {
        val redisService = GlobalContext.get().get<RedisService>()
        val wireAppSdk = GlobalContext.get().get<WireAppSdk>()
        val user = QualifiedId(UUID.randomUUID(), "other.example.com")
        every { redisService.isWebhookSignatureValid(any(), any(), any(), any()) } returns true
        val message = slot<WireMessage.Text>()
        every { wireAppSdk.getApplicationManager().sendMessage(capture(message)) } returns
            UUID.randomUUID()
        val original = KtxSerializer.json.decodeFromString<GitHubResponse>(
            TestFixtures.event("issue_comment.created")
        )
        val model = original.copy(
            comment = original.comment!!.copy(body = "🚀 @target please check")
        )
        val payload = KtxSerializer.json.encodeToString(model)
        for (failure in listOf(
            null,
            IllegalStateException("Redis unavailable"),
            IllegalArgumentException("Bad ID")
        )) {
            if (failure == null) {
                every { redisService.getAuthorMappings(CONVERSATION_ID) } returns
                    mapOf("target" to user)
            } else {
                every { redisService.getAuthorMappings(CONVERSATION_ID) } throws failure
            }
            testApplication {
                application { configureRouting() }
                val result = client.post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
                    contentType(ContentType.Application.Json)
                    header("X-GitHub-Event", "issue_comment")
                    header("X-Hub-Signature", "sha1=$DUMMY_SIGNATURE")
                    header("X-GitHub-Delivery", "comment")
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.OK, result.status)
                assertTrue(message.captured.text.contains("🚀 @target please check"))
                assertEquals(if (failure == null) 1 else 0, message.captured.mentions.size)
            }
        }
    }

    @Test
    fun `Actions message without bearer authorization is unauthorized`() {
        listOf(
            null,
            "Basic $ACTIONS_TOKEN",
            "Bearer ",
            "Bearer token with-spaces"
        ).forEach { authorization ->
            val (redisService, wireAppSdk) = loadActionsDependencies(tokenValid = true)

            testApplication {
                application { configureRouting() }
                val response = client.post(
                    "/actions/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}"
                ) {
                    contentType(ContentType.Application.Json)
                    authorization?.let { header("Authorization", it) }
                    setBody("""{"text":"CI failed"}""")
                }

                assertEquals(HttpStatusCode.Unauthorized, response.status)
                assertEquals("Bearer authorization is required", response.bodyAsText())
                verify(exactly = 0) { redisService.isActionsTokenValid(any(), any()) }
                verify(exactly = 0) {
                    wireAppSdk.getApplicationManager().sendMessage(message = any())
                }
            }
        }
    }

    @Test
    fun `given wrong bearer token, when Actions message is posted, then forbidden`() {
        val (_, wireAppSdk) = loadActionsDependencies(tokenValid = false)

        testApplication {
            application { configureRouting() }
            val response = client.postActionsMessage()

            assertEquals(HttpStatusCode.Forbidden, response.status)
            assertEquals("Invalid conversation credentials", response.bodyAsText())
            verify(exactly = 0) { wireAppSdk.getApplicationManager().sendMessage(message = any()) }
        }
    }

    @Test
    fun `Actions message with invalid text payload is a bad request`() {
        listOf("{", "{}", """{"body":"CI failed"}""").forEach { payload ->
            val (_, wireAppSdk) = loadActionsDependencies(tokenValid = true)

            testApplication {
                application { configureRouting() }
                val response = client.postActionsMessage(payload = payload)

                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals("Invalid JSON payload", response.bodyAsText())
                verify(exactly = 0) {
                    wireAppSdk.getApplicationManager().sendMessage(message = any())
                }
            }
        }
    }

    @Test
    fun `Actions message with blank text is a bad request`() {
        val (_, wireAppSdk) = loadActionsDependencies(tokenValid = true)

        testApplication {
            application { configureRouting() }
            val response = client.postActionsMessage(payload = """{"text":"  "}""")

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("Text must not be blank", response.bodyAsText())
            verify(exactly = 0) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }
        }
    }

    @Test
    fun `Actions message with non-json content type is unsupported`() {
        val (redisService, wireAppSdk) = loadActionsDependencies(tokenValid = true)

        testApplication {
            application { configureRouting() }
            val response = client.post(
                "/actions/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}"
            ) {
                contentType(ContentType.Text.Plain)
                header("Authorization", "Bearer $ACTIONS_TOKEN")
                setBody("""{"text":"CI failed"}""")
            }

            assertEquals(HttpStatusCode.UnsupportedMediaType, response.status)
            assertEquals("Content-Type must be application/json", response.bodyAsText())
            verify(exactly = 0) { redisService.isActionsTokenValid(any(), any()) }
            verify(exactly = 0) {
                wireAppSdk.getApplicationManager().sendMessage(message = any())
            }
        }
    }

    @Test
    fun `given invalid conversation ID, when Actions message is posted, then bad request`() {
        val (redisService, wireAppSdk) = loadActionsDependencies(tokenValid = true)

        testApplication {
            application { configureRouting() }
            val response = client.post("/actions/not-a-uuid/${CONVERSATION_ID.domain}") {
                contentType(ContentType.Application.Json)
                header("Authorization", "Bearer $ACTIONS_TOKEN")
                setBody("""{"text":"CI failed"}""")
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("Invalid conversation ID", response.bodyAsText())
            verify(exactly = 0) { redisService.isActionsTokenValid(any(), any()) }
            verify(exactly = 0) { wireAppSdk.getApplicationManager().sendMessage(message = any()) }
        }
    }

    private fun loadActionsDependencies(tokenValid: Boolean): Pair<RedisService, WireAppSdk> {
        val redisService = mockk<RedisService>()
        every { redisService.getAuthorMappings(any()) } returns emptyMap()
        every { redisService.isActionsTokenValid(any(), any()) } returns tokenValid
        val wireAppSdk = mockk<WireAppSdk>(relaxed = true)
        loadKoinModules(
            module {
                single { redisService }
                single { wireAppSdk }
            }
        )
        return redisService to wireAppSdk
    }

    private suspend fun io.ktor.client.HttpClient.postReviewRequest() =
        postPullRequest(
            TestFixtures.event("pull_request.opened").replaceFirst(
                "\"action\": \"opened\"",
                "\"action\": \"review_requested\", " +
                    "\"requested_reviewer\": {\"login\": \"Octocat\", \"avatar_url\": \"\"}"
            )
        )

    private suspend fun io.ktor.client.HttpClient.postPullRequest(payload: String) =
        post("/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
            contentType(ContentType.Application.Json)
            header("X-GitHub-Event", "pull_request")
            header("X-Hub-Signature", "sha1=$DUMMY_SIGNATURE")
            header("X-GitHub-Delivery", "pull-request")
            setBody(payload)
        }

    private suspend fun io.ktor.client.HttpClient.postActionsMessage(
        payload: String = """{"text":"CI failed"}"""
    ) = post("/actions/${CONVERSATION_ID.id}/${CONVERSATION_ID.domain}") {
        contentType(ContentType.Application.Json)
        header("Authorization", "Bearer $ACTIONS_TOKEN")
        setBody(payload)
    }

    private companion object {
        val CONVERSATION_ID = QualifiedId(
            id = UUID.randomUUID(),
            domain = "conv_domain"
        )
        const val DUMMY_EVENT = "pull_request"
        const val DUMMY_SIGNATURE = "dummySignature"
        const val DUMMY_TEMPLATE = "dummyTemplate"
        const val ACTIONS_TOKEN = "actions-token"
        val DUMMY_PAYLOAD = """
            {
                "action": "created",
                "sender": {
                    "avatar_url": "dummy_url",
                    "login": "dummy_login"
                },
                "repository": {
                    "full_name": "dummy_repository_full_name",
                    "name": "repository_name"
                },
                "deleted": false
            }
        """.trimIndent()
    }
}
