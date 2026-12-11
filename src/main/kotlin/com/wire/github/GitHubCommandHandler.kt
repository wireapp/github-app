package com.wire.github

import com.wire.github.metrics.UsageMetrics
import com.wire.github.util.ENV_VAR_HOST
import com.wire.github.util.ActionsTokenGenerator
import com.wire.github.util.SessionIdentifierGenerator
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.WireMessage
import com.wire.sdk.model.WireUser
import org.slf4j.LoggerFactory
import io.lettuce.core.RedisException
import com.wire.sdk.exception.WireException

internal class GitHubCommandHandler(
    private val redisService: RedisService,
    private val usageMetrics: UsageMetrics,
    private val getUsers: suspend (List<QualifiedId>) -> List<WireUser>,
    private val host: String = ENV_VAR_HOST,
    private val generateSecret: () -> String = SessionIdentifierGenerator::generate,
    private val generateActionsToken: () -> String = ActionsTokenGenerator::generate
) {
    sealed interface Response {
        data class Message(
            val text: String
        ) : Response

        data class Reaction(
            val emoji: String
        ) : Response
    }

    private val logger = LoggerFactory.getLogger(this::class.java)

    suspend fun response(
        command: String,
        conversationId: QualifiedId,
        mentions: List<WireMessage.Mention> = emptyList(),
        senderId: QualifiedId? = null
    ): Response? =
        when {
            command.equals(HELP_COMMAND, ignoreCase = true) -> trackedHelp(help())
            command.equals(
                WEBHOOK_HELP_COMMAND,
                ignoreCase = true
            ) -> trackedHelp(webhookHelp(conversationId))
            command.equals(
                ACTIONS_HELP_COMMAND,
                ignoreCase = true
            ) -> trackedHelp(actionsHelp(conversationId))
            command
                .trimEnd()
                .split(Regex("\\s+"))
                .joinToString(" ")
                .equals(MAPPINGS_LIST_COMMAND, ignoreCase = true) -> listMappings(conversationId)
            command
                .split(Regex("\\s+"), limit = 3)
                .take(2)
                .joinToString(" ")
                .equals(MENTIONS_UNMAP_COMMAND, ignoreCase = true) ->
                removeMapping(command, conversationId)
            command
                .split(Regex("\\s+"), limit = 3)
                .take(2)
                .joinToString(" ")
                .equals(MENTIONS_MAP_COMMAND, ignoreCase = true) ->
                registerMapping(command, conversationId, mentions, senderId)
            else -> null
        }

    private fun registerMapping(
        command: String,
        conversationId: QualifiedId,
        mentions: List<WireMessage.Mention>,
        senderId: QualifiedId?
    ): Response? {
        val match = MAPPING_COMMAND.matchEntire(command.trimEnd())
        val mention = mentions.singleOrNull()
        val login = match
            ?.groupValues
            ?.get(1)
            .orEmpty()
            .removePrefix("@")
        val target = match?.groups?.get(2)
        val selectedUser = mention?.takeIf {
            it.offset == target?.range?.first && it.length == target.value.length
        }
        val userId = selectedUser?.userId
            ?: senderId.takeIf { target?.value.equals("@me", ignoreCase = true) }
        return if (!GITHUB_LOGIN.matches(login) || userId == null) {
            Response.Message(
                "Usage: `$MENTIONS_MAP_COMMAND <github-login> @Wire user` " +
                    "(select one user from Wire's mention picker, or use @me to map yourself)."
            )
        } else {
            try {
                redisService.setAuthorMapping(conversationId, login, userId)
                Response.Reaction("✅")
            } catch (exception: RedisException) {
                logger.error("Failed to save GitHub author mapping", exception)
                Response.Reaction("❌")
            }
        }
    }

    private suspend fun listMappings(conversationId: QualifiedId): Response? =
        try {
            val mappings = redisService.getAuthorMappings(conversationId)
            Response.Message(
                if (mappings.isEmpty()) {
                    "No GitHub mappings in this conversation."
                } else {
                    val names = getUsers(mappings.values.distinct()).associate { it.id to it.name }
                    "GitHub mappings in this conversation:\n" +
                        mappings.entries
                            .sortedBy { it.key.lowercase() }
                            .joinToString(
                                "\n"
                            ) { (login, user) ->
                                val name = names[user]?.takeIf { it.isNotBlank() } ?: "Unknown user"
                                "@$login → ${plainDisplayName(name)}"
                            }
                }
            )
        } catch (exception: RedisException) {
            logger.error("Failed to list GitHub author mappings", exception)
            Response.Reaction("❌")
        } catch (exception: WireException) {
            logger.error("Failed to load mapped Wire users", exception)
            Response.Reaction("❌")
        }

    private fun removeMapping(
        command: String,
        conversationId: QualifiedId
    ): Response? {
        val parts = command.trimEnd().split(Regex("\\s+"))
        val login = parts.getOrNull(2).orEmpty().removePrefix("@")
        return if (parts.size != UNMAP_WORD_COUNT || !GITHUB_LOGIN.matches(login)) {
            Response.Message("Usage: `$MENTIONS_UNMAP_COMMAND <github-login>`.")
        } else {
            try {
                if (redisService.removeAuthorMapping(conversationId, login)) {
                    Response.Reaction("✅")
                } else {
                    Response.Reaction("❌")
                }
            } catch (exception: RedisException) {
                logger.error("Failed to remove GitHub author mapping", exception)
                Response.Reaction("❌")
            }
        }
    }

    fun help(): String =
        "GitHub App supports repository webhooks and workflow-authored Actions notifications.\n\n" +
            HELP_COMMANDS

    fun webhookHelp(conversationId: QualifiedId): String {
        val webhookUrl = "$normalizedHost/${conversationId.id}/${conversationId.domain}"
        return "GitHub repository webhook setup:\n\n" +
            "1. Open **Settings / Webhooks / Add webhook** in the repository\n" +
            "2. Set **Payload URL**: $webhookUrl\n" +
            "3. Set **Content-Type**: application/json\n" +
            "4. Set **Secret**: ${getOrCreateSecret(conversationId)}\n" +
            "5. Select the repository events to receive\n" +
            "6. For centralized Actions notifications, select **Workflow runs** and " +
            "**Workflow jobs**"
    }

    private fun actionsHelp(conversationId: QualifiedId): String {
        val actionsUrl = "$normalizedHost/actions/${conversationId.id}/${conversationId.domain}"
        return "GitHub Actions notification setup:\n\n" +
            "1. Open **Settings / Secrets and Variables / Actions / New repository secret**\n" +
            "1.1 Store this URL as **WIRE_WEBHOOK_URL**:\n$actionsUrl\n" +
            "1.2 Store this token as **WIRE_ACTIONS_TOKEN**:\n" +
            "`${getOrCreateActionsToken(conversationId)}`\n\n" +
            "2. Use the reusable action into your **.yml**/**.yaml** files:\n\n" +
            "```yaml\n" +
            "uses: wireapp/github-app/.github/actions/notify-wire@v1\n" +
            "with:\n" +
            "  webhook-url: \${{ secrets.WIRE_WEBHOOK_URL }}\n" +
            "  token: \${{ secrets.WIRE_ACTIONS_TOKEN }}\n" +
            "  text: Message to send to Wire\n" +
            "```"
    }

    private fun trackedHelp(response: String): Response =
        Response.Message(response).also { usageMetrics.onHelpCommand() }

    private fun getOrCreateSecret(conversationId: QualifiedId): String =
        redisService.getWebhookSecret(conversationId)
            ?: generateSecret().also {
                redisService.setWebhookSecret(conversationId, it)
            }

    private fun getOrCreateActionsToken(conversationId: QualifiedId): String =
        redisService.getActionSecret(conversationId)
            ?: generateActionsToken().also {
                redisService.setActionSecret(conversationId, it)
            }

    private val normalizedHost: String
        get() = host.trimEnd('/')

    companion object {
        private const val UNMAP_WORD_COUNT = 3
        const val MENTIONS_MAP_COMMAND = "/github map"
        const val MAPPINGS_LIST_COMMAND = "/github map list"
        const val MENTIONS_UNMAP_COMMAND = "/github unmap"
        private val MAPPING_COMMAND = Regex(
            MENTIONS_MAP_COMMAND.replace(" ", "\\s+") + "\\s+([^\\s]+)\\s+(.+)",
            RegexOption.IGNORE_CASE
        )
        private val GITHUB_LOGIN = Regex(
            "[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,37}[a-zA-Z0-9])?(?:\\[bot\\])?"
        )
        const val HELP_COMMAND = "/github help"
        const val WEBHOOK_HELP_COMMAND = "/github webhook help"
        const val ACTIONS_HELP_COMMAND = "/github actions help"
        const val HELP_COMMANDS =
            "Available commands:\n" +
                "- `$MENTIONS_MAP_COMMAND <github-login> @Wire user` - map a GitHub user\n" +
                "- `$MENTIONS_MAP_COMMAND <github-login> @me` - map yourself\n" +
                "- `$MAPPINGS_LIST_COMMAND` - list mappings in this conversation\n" +
                "- `$MENTIONS_UNMAP_COMMAND <github-login>` - remove a mapping\n" +
                "- `$WEBHOOK_HELP_COMMAND` - configure GitHub repository webhooks\n" +
                "- `$ACTIONS_HELP_COMMAND` - send custom messages from GitHub Actions\n" +
                "- `$HELP_COMMAND` - Show this help message"
    }
}

private fun plainDisplayName(name: String): String =
    name.replace(Regex("[\\r\\n]+"), " ").replace(Regex("[\\\\`*_{}\\[\\]()<>#+.!|~-]")) {
        "\\${it.value}"
    }
