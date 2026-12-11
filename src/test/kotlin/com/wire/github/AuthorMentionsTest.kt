package com.wire.github

import com.wire.github.response.model.GitHubResponse
import com.wire.github.response.model.User
import com.wire.github.util.KtxSerializer
import com.wire.github.util.TemplateHandler
import com.wire.sdk.model.QualifiedId
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertNull

class AuthorMentionsTest {
    private val conversationId = QualifiedId(UUID.randomUUID(), "conversation.example.com")
    private val userId = QualifiedId(UUID.randomUUID(), "user.example.com")
    private val redisService = mockk<RedisService>()
    private val response = KtxSerializer.json
        .decodeFromString<GitHubResponse>(
            TestFixtures.event("pull_request.opened")
        ).copy(action = "review_requested", requestedReviewer = User("", "Octocat"))

    @Test
    fun `requested changes mention mapped PR author and preserve body mentions`() {
        val handler = TemplateHandler()
        val original = KtxSerializer.json.decodeFromString<GitHubResponse>(
            TestFixtures.event("pull_request_review.submitted")
        )
        val otherId = QualifiedId(UUID.randomUUID(), "other.example.com")
        every { redisService.getAuthorMappings(conversationId) } returns mapOf(
            "Octocat" to userId,
            "other" to otherId
        )
        val model = original.copy(
            review = original.review!!.copy(
                state = "changes_requested",
                user = User("", "reviewer"),
                body = "Please update this with @other."
            ),
            pullRequest = original.pullRequest!!.copy(user = User("", "octocat"))
        )
        val text = handler.handleEvent("pull_request_review", model).orEmpty()
        val mentions = handler.repositoryMentions(
            "pull_request_review",
            model,
            text,
            conversationId,
            redisService
        )

        assertEquals(
            "🔄 **Pull request** update: **changes_requested** by **reviewer cc @octocat**",
            text.trim().lineSequence().first()
        )
        assertEquals(listOf(userId, otherId), mentions.map { it.userId })
        assertEquals(
            listOf("@octocat", "@other"),
            mentions.map {
                text.substring(it.offset, it.offset + it.length)
            }
        )

        for (mappings in listOf(emptyMap(), mapOf("reviewer" to userId, "octocat" to userId))) {
            every { redisService.getAuthorMappings(conversationId) } returns mappings
            assertTrue(
                handler
                    .repositoryMentions(
                        "pull_request_review",
                        model,
                        text,
                        conversationId,
                        redisService
                    ).isEmpty()
            )
        }
        every { redisService.getAuthorMappings(conversationId) } returns mapOf("octocat" to userId)
        val approved = model.copy(review = model.review!!.copy(state = "approved", body = "LGTM"))
        assertTrue(
            handler
                .repositoryMentions(
                    "pull_request_review",
                    approved,
                    handler.handleEvent("pull_request_review", approved).orEmpty(),
                    conversationId,
                    redisService
                ).isEmpty()
        )
    }

    @Test
    fun `Actions require exact tagged names and preserve emoji offsets`() {
        every { redisService.getAuthorMappings(conversationId) } returns mapOf("octocat" to userId)
        val text = "🚀 @octocat please check Octocat octocat @Octocat @unknown and @octocat"

        val mentions = actionsMentions(text, conversationId, redisService)

        assertEquals(listOf(3, text.lastIndexOf('@')), mentions.map { it.offset })
        assertEquals(listOf(userId, userId), mentions.map { it.userId })
        assertEquals(listOf(8, 8), mentions.map { it.length })
    }

    @Test
    fun `Actions do not mention partial names email addresses or URL paths`() {
        every { redisService.getAuthorMappings(conversationId) } returns mapOf("octocat" to userId)
        val text = "@octocat2 @octocat-bot @octocat[bot] octocat@example.com person@octocat.com " +
            "https://example.com/@octocat https://example.com/octocat"
        assertTrue(actionsMentions(text, conversationId, redisService).isEmpty())
    }

    @Test
    fun `review and comment bodies mention other users only with exact tags`() {
        val handler = TemplateHandler()
        every { redisService.getAuthorMappings(conversationId) } returns mapOf(
            "target" to userId,
            "author" to QualifiedId(UUID.randomUUID(), "user.example.com")
        )
        for (event in listOf(
            "pull_request_review",
            "pull_request_review_comment",
            "issue_comment"
        )) {
            val action = if (event == "pull_request_review") "submitted" else "created"
            val original = KtxSerializer.json.decodeFromString<GitHubResponse>(
                TestFixtures.event("$event.$action")
            )
            val body = "🚀 @target please check; @author @Target target"
            val author = User("", "author")
            val model = original.copy(
                review = original.review?.copy(body = body, user = author),
                comment = original.comment?.copy(body = body, user = author),
                pullRequest = original.pullRequest?.copy(title = body),
                issue = original.issue?.copy(title = body)
            )
            val text = handler.handleEvent(event, model).orEmpty()
            val mentions = handler.repositoryMentions(
                event,
                model,
                text,
                conversationId,
                redisService
            )

            assertEquals(1, mentions.size, event)
            assertEquals(text.lastIndexOf(body) + 3, mentions.single().offset, event)
            assertEquals(userId, mentions.single().userId, event)
        }
    }

    @Test
    fun `issues mention tags in rendered title and body but exclude original author`() {
        val handler = TemplateHandler()
        every { redisService.getAuthorMappings(conversationId) } returns mapOf(
            "target" to userId,
            "author" to QualifiedId(UUID.randomUUID(), "user.example.com")
        )
        val original = KtxSerializer.json.decodeFromString<GitHubResponse>(
            TestFixtures.event("issues.opened")
        )
        for (action in listOf("opened", "reopened", "closed")) {
            val model = original.copy(
                action = action,
                issue = original.issue!!.copy(
                    title = "🚀 @target & @author",
                    body = "Please ask @target and @author, not @Target",
                    user = User("", "author")
                )
            )
            val text = handler.handleEvent("issues", model).orEmpty()
            val mentions = handler.repositoryMentions(
                "issues",
                model,
                text,
                conversationId,
                redisService
            )

            assertEquals(if (action == "closed") 1 else 2, mentions.size, action)
            assertTrue(mentions.all { it.userId == userId })
            assertTrue(
                mentions.all { text.substring(it.offset, it.offset + it.length) == "@target" }
            )
        }
    }

    @Test
    fun `only the requested reviewer receives a mention at the rendered position`() {
        every { redisService.getAuthorMapping(conversationId, "Octocat") } returns userId
        val text = TemplateHandler().handleEvent("pull_request", response).orEmpty()

        val mention = reviewRequestMentions(
            "pull_request",
            response,
            conversationId,
            redisService
        ).single()

        assertEquals(userId, mention.userId)
        assertEquals("@Octocat", text.substring(mention.offset, mention.offset + mention.length))
    }

    @Test
    fun `other notifications never mention users even when a reviewer is present`() {
        assertTrue(
            reviewRequestMentions("issues", response, conversationId, redisService).isEmpty()
        )
        for (action in listOf("opened", "closed", "review_request_removed")) {
            assertTrue(
                reviewRequestMentions(
                    "pull_request",
                    response.copy(action = action),
                    conversationId,
                    redisService
                ).isEmpty()
            )
        }
    }

    @Test
    fun `unmapped reviewers and team requests have no mentions`() {
        every { redisService.getAuthorMapping(conversationId, "Octocat") } returns null
        assertTrue(
            reviewRequestMentions("pull_request", response, conversationId, redisService).isEmpty()
        )
        val teamRequest = response.copy(requestedReviewer = null)
        assertTrue(
            reviewRequestMentions(
                "pull_request",
                teamRequest,
                conversationId,
                redisService
            ).isEmpty()
        )
        assertNull(TemplateHandler().handleEvent("pull_request", teamRequest))
    }

    @Test
    fun `mappings from another conversation domain are not used`() {
        val otherConversation = QualifiedId(conversationId.id, "another.example.com")
        every { redisService.getAuthorMapping(otherConversation, "Octocat") } returns null
        assertTrue(
            reviewRequestMentions(
                "pull_request",
                response,
                otherConversation,
                redisService
            ).isEmpty()
        )
    }
}
