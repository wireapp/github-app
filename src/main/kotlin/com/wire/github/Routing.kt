package com.wire.github

import com.wire.github.metrics.UsageMetrics
import com.wire.github.request.model.ActionsNotificationRequest
import com.wire.github.response.model.GitHubResponse
import com.wire.github.util.KtxSerializer
import com.wire.github.util.TemplateHandler
import com.wire.sdk.WireAppSdk
import com.wire.sdk.model.QualifiedId
import com.wire.sdk.model.WireMessage
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.http.auth.parseAuthorizationHeader
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.authorization
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.application
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import org.koin.core.context.GlobalContext

@Suppress("LongMethod")
@OptIn(ExperimentalSerializationApi::class)
fun Application.configureRouting() {
    install(plugin = ContentNegotiation) {
        json(KtxSerializer.json)
    }

    val wireAppSdk = GlobalContext.get().get<WireAppSdk>()
    val redisService = GlobalContext.get().get<RedisService>()
    val templateHandler = GlobalContext.get().get<TemplateHandler>()
    val usageMetrics = GlobalContext.get().get<UsageMetrics>()

    routing {
        trace {
            application.log.debug(it.buildText())
        }

        get("/health") {
            call.response.status(value = HttpStatusCode.OK)
        }

        post("/{$PARAM_CONVERSATION_ID}/{$PARAM_CONVERSATION_DOMAIN}") {
            // Headers
            val event = call.request.headers["X-GitHub-Event"]
            val signature = call.request.headers["X-Hub-Signature"]
            val delivery = call.request.headers["X-GitHub-Delivery"]

            requireNotNull(event)
            requireNotNull(signature)
            requireNotNull(delivery)

            // Path Parameter
            val conversationId = call.parameters[PARAM_CONVERSATION_ID]
                ?: return@post call.respondText(
                    status = HttpStatusCode.BadRequest,
                    text = "Missing $PARAM_CONVERSATION_ID"
                )

            val conversationDomain = call.parameters[PARAM_CONVERSATION_DOMAIN]
                ?: return@post call.respondText(
                    status = HttpStatusCode.BadRequest,
                    text = "Missing $PARAM_CONVERSATION_DOMAIN"
                )

            // Payload
            val payload = call.receiveText()

            // Validation of received signature
            val isSignatureValid = try {
                redisService.isWebhookSignatureValid(
                    conversationId = conversationId,
                    conversationDomain = conversationDomain,
                    signature = signature,
                    payload = payload
                )
            } catch (exception: IOException) {
                application.log.warn(
                    "No secret stored for conversation $conversationId@$conversationDomain, " +
                        "rejecting $event delivery $delivery",
                    exception
                )

                // A missing secret can never validate on retry, so this is a permanent
                // rejection (403) rather than a server error (500) GitHub would redeliver.
                return@post call.respond(
                    status = HttpStatusCode.Forbidden,
                    message = "Invalid Signature for Conversation"
                )
            }
            if (!isSignatureValid) {
                application.log.warn(
                    "Invalid signature for conversation $conversationId@$conversationDomain, " +
                        "rejecting $event delivery $delivery"
                )
                return@post call.respond(
                    status = HttpStatusCode.Forbidden,
                    message = "Invalid Signature for Conversation"
                )
            }

            usageMetrics.onWebhookEventReceived(event = event)

            val response = try {
                KtxSerializer.json.decodeFromString<GitHubResponse>(payload)
            } catch (exception: SerializationException) {
                application.log.error("Failed to deserialize $event delivery $delivery", exception)
                return@post call.response.status(HttpStatusCode.BadRequest)
            }

            // Handle event response and send message
            val messageTemplate = templateHandler.handleEvent(
                event = event,
                response = response
            )

            if (messageTemplate == null) {
                usageMetrics.onUnsupportedEvent(
                    event = event,
                    action = response.action
                )
                return@post call.response.status(HttpStatusCode.OK)
            }

            val qualifiedConversationId = QualifiedId(
                id = UUID.fromString(conversationId),
                domain = conversationDomain
            )
            val mentions = call.resolveMentions {
                templateHandler.repositoryMentions(
                    event,
                    response,
                    messageTemplate,
                    qualifiedConversationId,
                    redisService
                )
            }

            // Null means the lookup failed: deliver anyway, as the reviewer may be mapped.
            if (isReviewRequest(event, response) && mentions?.isEmpty() == true) {
                application.log.info(
                    "Requested reviewer is not mapped, skipping $event delivery $delivery"
                )
                return@post call.response.status(HttpStatusCode.OK)
            }

            wireAppSdk.getApplicationManager().sendMessage(
                message = WireMessage.Text.create(
                    conversationId = qualifiedConversationId,
                    text = messageTemplate,
                    mentions = mentions.orEmpty()
                )
            )
            usageMetrics.onNotificationSent(event = event)

            return@post call.response.status(HttpStatusCode.OK)
        }

        configureActionsRoute(
            wireAppSdk = wireAppSdk,
            redisService = redisService
        )
    }
}

private const val PARAM_CONVERSATION_ID = "conversationId"
private const val PARAM_CONVERSATION_DOMAIN = "conversationDomain"

private fun Route.configureActionsRoute(
    wireAppSdk: WireAppSdk,
    redisService: RedisService
) {
    post("/actions/{$PARAM_CONVERSATION_ID}/{$PARAM_CONVERSATION_DOMAIN}") {
        val conversationId = call.parameters[PARAM_CONVERSATION_ID]
            ?: return@post call.respondActionsError(
                HttpStatusCode.BadRequest,
                "Missing conversation ID"
            )
        val conversationDomain = call.parameters[PARAM_CONVERSATION_DOMAIN]
            ?: return@post call.respondActionsError(
                HttpStatusCode.BadRequest,
                "Missing conversation domain"
            )
        val conversationUuid = runCatching { UUID.fromString(conversationId) }.getOrNull()
            ?: return@post call.respondActionsError(
                HttpStatusCode.BadRequest,
                "Invalid conversation ID"
            )
        val qualifiedConversationId = QualifiedId(conversationUuid, conversationDomain)

        if (!call.request.contentType().match(ContentType.Application.Json)) {
            return@post call.respondActionsError(
                HttpStatusCode.UnsupportedMediaType,
                "Content-Type must be application/json"
            )
        }

        val bearerToken = call.bearerToken()
            ?: return@post call.respondActionsError(
                HttpStatusCode.Unauthorized,
                "Bearer authorization is required"
            )

        if (!redisService.isActionsTokenValid(qualifiedConversationId, bearerToken)) {
            application.log.warn(
                "Invalid Actions token for conversation $conversationId@$conversationDomain"
            )
            return@post call.respondActionsError(
                HttpStatusCode.Forbidden,
                "Invalid conversation credentials"
            )
        }

        val request = call.receiveActionsRequest(qualifiedConversationId)
            ?: return@post

        val mentions = call.resolveMentions {
            actionsMentions(request.text, qualifiedConversationId, redisService)
        }
        wireAppSdk.getApplicationManager().sendMessage(
            message = WireMessage.Text.create(
                conversationId = qualifiedConversationId,
                text = request.text,
                mentions = mentions.orEmpty()
            )
        )
        call.response.status(HttpStatusCode.OK)
    }
}

private suspend fun ApplicationCall.receiveActionsRequest(
    conversationId: QualifiedId
): ActionsNotificationRequest? {
    val request = try {
        KtxSerializer.json.decodeFromString<ActionsNotificationRequest>(receiveText())
    } catch (exception: SerializationException) {
        application.log.debug(
            "Invalid Actions payload for conversation {}",
            conversationId,
            exception
        )
        respondActionsError(HttpStatusCode.BadRequest, "Invalid JSON payload")
        return null
    }

    return if (request.text.isBlank()) {
        respondActionsError(HttpStatusCode.BadRequest, "Text must not be blank")
        null
    } else {
        request
    }
}

private suspend fun ApplicationCall.respondActionsError(
    status: HttpStatusCode,
    message: String
) {
    respondText(text = message, status = status)
}

private fun ApplicationCall.bearerToken(): String? {
    val authorization = request.authorization()?.trim()
    val header = authorization
        ?.let { runCatching { parseAuthorizationHeader(it) }.getOrNull() }
        as? HttpAuthHeader.Single

    return header?.blob?.takeIf {
        header.authScheme.equals("Bearer", ignoreCase = true) &&
            it.isNotEmpty() &&
            it.none(Char::isWhitespace)
    }
}

/** Returns null when the lookup fails, as opposed to an empty list when nobody is mentioned. */
@Suppress("TooGenericExceptionCaught") // Optional enrichment must not prevent message delivery.
private fun ApplicationCall.resolveMentions(
    resolve: () -> List<WireMessage.Mention>
): List<WireMessage.Mention>? =
    try {
        resolve()
    } catch (exception: java.util.concurrent.CancellationException) {
        throw exception
    } catch (exception: Exception) {
        application.log.warn(
            "Failed to resolve mentions; sending notification without mentions",
            exception
        )
        null
    }
