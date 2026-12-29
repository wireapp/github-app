package com.wire.github

import com.wire.github.response.model.GitHubResponse
import com.wire.github.util.TemplateHandler
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.WireMessage
import java.util.UUID

internal fun isReviewRequest(
    event: String,
    response: GitHubResponse
): Boolean = event == "pull_request" && response.action == "review_requested"

internal fun reviewRequestMentions(
    event: String,
    response: GitHubResponse,
    conversationId: QualifiedId,
    redisService: RedisService
): List<WireMessage.Mention> {
    if (!isReviewRequest(event, response)) return emptyList()
    return response.requestedReviewer
        ?.login
        ?.let { login ->
            redisService.getAuthorMapping(conversationId, login)?.let { userId ->
                // The review-request template starts with the requested reviewer's @login.
                listOf(WireMessage.Mention(userId = userId, offset = 0, length = login.length + 1))
            }
        }.orEmpty()
}

internal fun actionsMentions(
    text: String,
    conversationId: QualifiedId,
    redisService: RedisService
): List<WireMessage.Mention> {
    val mappings = redisService.getAuthorMappings(conversationId)
    return textMentions(text, mappings)
}

private fun textMentions(
    text: String,
    mappings: Map<String, QualifiedId>
): List<WireMessage.Mention> {
    if (mappings.isEmpty()) return emptyList()
    val logins = mappings.keys.joinToString("|", transform = Regex::escape)
    val pattern = Regex("(?<![\\w/@])@($logins)(?![\\w@/\\[-])")
    return pattern
        .findAll(text)
        .map { match ->
            WireMessage.Mention(
                mappings.getValue(match.groupValues[1]),
                match.range.first,
                match.value.length
            )
        }.toList()
}

internal fun TemplateHandler.repositoryMentions(
    event: String,
    response: GitHubResponse,
    text: String,
    conversationId: QualifiedId,
    redisService: RedisService
): List<WireMessage.Mention> {
    val author = when (event) {
        "pull_request_review" -> response.review?.user?.login ?: response.sender.login
        "pull_request_review_comment", "issue_comment" -> response.comment?.user?.login
        "issues" -> response.issue?.user?.login
        else -> return reviewRequestMentions(event, response, conversationId, redisService)
    }
    val mappings = redisService.getAuthorMappings(conversationId)
    val authorIds = mappings.filterKeys { it.equals(author, ignoreCase = true) }.values.toSet()
    val others = mappings.filter { (login, userId) ->
        !login.equals(author, ignoreCase = true) && userId !in authorIds
    }
    val bodyMentions = if (others.isEmpty()) {
        emptyList()
    } else {
        mentionRanges(event, response).flatMap { range ->
            textMentions(text.substring(range), others).map { mention ->
                mention.copy(offset = mention.offset + range.first)
            }
        }
    }
    return requestedChangesMention(event, response, text, others) + bodyMentions
}

private fun requestedChangesMention(
    event: String,
    response: GitHubResponse,
    text: String,
    mappings: Map<String, QualifiedId>
): List<WireMessage.Mention> {
    if (event != "pull_request_review" ||
        response.action != "submitted" ||
        response.review?.changesRequested != true
    ) {
        return emptyList()
    }
    val login = response.pullRequest?.user?.login
    val recipient = mappings[login] ?: mappings.entries
        .singleOrNull { it.key.equals(login, ignoreCase = true) }
        ?.value
    val offset = text.indexOf("@$login")
    return if (recipient != null && login != null && offset >= 0) {
        listOf(WireMessage.Mention(recipient, offset, login.length + 1))
    } else {
        emptyList()
    }
}

private fun TemplateHandler.mentionRanges(
    event: String,
    response: GitHubResponse
): List<IntRange> {
    val content = mutableMapOf<String, String>()

    fun mark(value: String?): String? =
        value?.let {
            val marker = UUID.randomUUID().toString()
            content[marker] = it
            marker
        }
    val marked = when (event) {
        "pull_request_review" -> response.copy(
            review = response.review?.let { it.copy(body = mark(it.body)) }
        )
        "pull_request_review_comment", "issue_comment" -> response.copy(
            comment = response.comment?.let { it.copy(body = mark(it.body)) }
        )
        "issues" -> response.copy(
            issue = response.issue?.let {
                it.copy(
                    title = mark(it.title)!!,
                    body = mark(it.body)
                )
            }
        )
        else -> return emptyList()
    }
    val rendered = handleEvent(event, marked).orEmpty()
    // Placeholders distinguish user-authored fields from identical text in headers.
    var adjustment = 0
    return content.entries
        .mapNotNull { (marker, value) ->
            rendered.indexOf(marker).takeIf { it >= 0 }?.let { Triple(it, marker, value) }
        }.sortedBy { it.first }
        .map { (offset, marker, value) ->
            val start = offset + adjustment
            adjustment += value.length - marker.length
            start until start + value.length
        }
}
