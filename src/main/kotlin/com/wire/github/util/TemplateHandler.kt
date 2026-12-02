package com.wire.github.util

import com.github.mustachejava.DefaultMustacheFactory
import com.github.mustachejava.Mustache
import com.github.mustachejava.MustacheNotFoundException
import com.wire.github.response.model.GitHubResponse
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Locale
import java.util.UUID
import org.slf4j.LoggerFactory

class TemplateHandler {
    private val logger = LoggerFactory.getLogger(this::class.java)
    private val mustacheFactory = DefaultMustacheFactory()

    fun handleEvent(
        event: String,
        response: GitHubResponse
    ): String? =
        try {
            val template = compileTemplate(
                event = event,
                action = response.action
            )
            logger.info("Template found for this action: ${template.name}")

            populateTemplate(
                mustache = template,
                model = response
            )
        } catch (exception: MustacheNotFoundException) {
            logger.info("MustacheNotFoundException: $exception")
            null
        }

    fun mentionRanges(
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

    private fun compileTemplate(
        event: String,
        action: String?
    ): Mustache {
        val path = action?.let {
            String.format(
                Locale.getDefault(),
                "$TEMPLATE_DIRECTORY/%s/%s.%s.template",
                LANGUAGE_ENGLISH,
                event,
                it
            )
        } ?: String.format(
            Locale.getDefault(),
            "$TEMPLATE_DIRECTORY/%s/%s.template",
            LANGUAGE_ENGLISH,
            event
        )

        return mustacheFactory.compile(path)
    }

    private fun populateTemplate(
        mustache: Mustache,
        model: GitHubResponse
    ): String? =
        StringWriter()
            .apply {
                mustache.execute(PrintWriter(this), model).flush()
            }.toString()
            .takeIf { it.isNotBlank() }

    private companion object {
        const val LANGUAGE_ENGLISH = "en"
        const val TEMPLATE_DIRECTORY = "templates"
    }
}
