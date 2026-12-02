package com.wire.github

import com.wire.github.response.model.GitHubResponse
import com.wire.github.util.TemplateHandler
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.WireMessage

internal fun reviewRequestMentions(
    event: String,
    response: GitHubResponse,
    conversationId: QualifiedId,
    redisService: RedisService
): List<WireMessage.Mention> {
    if (event != "pull_request" || response.action != "review_requested") return emptyList()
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
    return mentionRanges(event, response).flatMap { range ->
        textMentions(text.substring(range), others).map { mention ->
            mention.copy(offset = mention.offset + range.first)
        }
    }
}
