package com.lifelink.app.data.remote

import com.lifelink.app.BuildConfig
import com.lifelink.app.DebugFileLogger
import com.lifelink.app.core.auth.AuthSession
import com.lifelink.app.domain.ConversationRealtimeEvent
import com.lifelink.app.domain.ConversationRealtimeSource
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.logging.LogLevel
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.RealtimeChannel
import io.github.jan.supabase.realtime.broadcastFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.time.Duration.Companion.seconds

internal class SupabaseConversationRealtimeDataSource(
    private val session: StateFlow<AuthSession?>,
    applicationScope: CoroutineScope,
) : ConversationRealtimeSource {
    private val client = createSupabaseClient(
        BuildConfig.SUPABASE_URL,
        BuildConfig.SUPABASE_PUBLISHABLE_KEY,
    ) {
        accessToken = { session.value?.accessToken }
        defaultLogLevel = LogLevel.ERROR
        install(Realtime) {
            disconnectOnSessionLoss = false
            disconnectOnNoSubscriptions = true
            heartbeatInterval = 15.seconds
            reconnectDelay = 5.seconds
        }
    }

    init {
        applicationScope.launch {
            var previousUserId: String? = session.value?.userId
            var previousSessionIdentity: String? = session.value?.sessionIdentity
            var previousAccessToken: String? = session.value?.accessToken
            session.collect { activeSession ->
                val activeUserId = activeSession?.userId
                val activeSessionIdentity = activeSession?.sessionIdentity
                val activeAccessToken = activeSession?.accessToken
                // A same-account sign-out/sign-in is still a new security boundary.
                // Tear down channels before the replacement session can reuse them.
                if (
                    activeUserId != previousUserId ||
                    activeSessionIdentity != previousSessionIdentity
                ) {
                    runCatching { client.realtime.removeAllChannels() }
                    client.realtime.disconnect()
                }
                if (activeAccessToken != null && activeAccessToken != previousAccessToken) {
                    try {
                        client.realtime.setAuth(activeAccessToken)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        DebugFileLogger.warning(
                            "conversation-realtime",
                            "Realtime token refresh failed (${error.javaClass.simpleName}); it will retry on reconnect.",
                        )
                    }
                }
                previousUserId = activeUserId
                previousSessionIdentity = activeSessionIdentity
                previousAccessToken = activeAccessToken
            }
        }
    }

    @Suppress("LongMethod") // Owns the paired-channel lifecycle and cancellation cleanup.
    override fun observeConversation(
        conversationId: String,
        ownerId: String,
    ): Flow<ConversationRealtimeEvent> = channelFlow {
        val initialSession = session.value
        if (
            conversationId.isBlank() ||
            ownerId.isBlank() ||
            initialSession?.userId != ownerId
        ) {
            return@channelFlow
        }

        val initialSessionIdentity = initialSession.sessionIdentity
        val conversationChannel = client.channel("conversation:$conversationId") {
            isPrivate = true
        }
        val accessChannel = client.channel("conversation-access:$conversationId") {
            isPrivate = true
        }

        val statusJob = launch {
            combine(conversationChannel.status, accessChannel.status) { conversation, access ->
                conversation == RealtimeChannel.Status.SUBSCRIBED &&
                    access == RealtimeChannel.Status.SUBSCRIBED
            }.distinctUntilChanged().collect { subscribed ->
                if (subscribed && session.value?.userId == ownerId) {
                    send(ConversationRealtimeEvent.Reconnected)
                }
            }
        }

        val eventJob = launch {
            merge(
                conversationChannel.broadcastFlow<JsonObject>("message_created")
                    .mapNotNull { payload ->
                        parseConversationRealtimeEvent(
                            event = "message_created",
                            payload = payload,
                            conversationId = conversationId,
                            ownerId = ownerId,
                        )
                    },
                conversationChannel.broadcastFlow<JsonObject>("read_state_changed")
                    .mapNotNull { payload ->
                        parseConversationRealtimeEvent(
                            event = "read_state_changed",
                            payload = payload,
                            conversationId = conversationId,
                            ownerId = ownerId,
                        )
                    },
                conversationChannel.broadcastFlow<JsonObject>("typing_changed")
                    .mapNotNull { payload ->
                        parseConversationRealtimeEvent(
                            event = "typing_changed",
                            payload = payload,
                            conversationId = conversationId,
                            ownerId = ownerId,
                        )
                    },
                accessChannel.broadcastFlow<JsonObject>("conversation_access_revoked")
                    .mapNotNull { payload ->
                        parseConversationRealtimeEvent(
                            event = "conversation_access_revoked",
                            payload = payload,
                            conversationId = conversationId,
                            ownerId = ownerId,
                        )
                    },
            ).collect { event ->
                if (session.value?.userId == ownerId) send(event)
            }
        }

        val sessionJob = launch {
            session.collect { activeSession ->
                if (!isConversationSessionCurrent(ownerId, initialSessionIdentity, activeSession)) {
                    this@channelFlow.cancel(
                        CancellationException("LifeLink authentication session changed during conversation subscription"),
                    )
                }
            }
        }

        try {
            withTimeout(CHANNEL_SUBSCRIBE_TIMEOUT_SECONDS.seconds) {
                conversationChannel.subscribe(blockUntilSubscribed = true)
                accessChannel.subscribe(blockUntilSubscribed = true)
            }
            awaitCancellation()
        } finally {
            sessionJob.cancel()
            eventJob.cancel()
            statusJob.cancel()
            runCatching { client.realtime.removeChannel(conversationChannel) }
            runCatching { client.realtime.removeChannel(accessChannel) }
        }
    }.flowOn(Dispatchers.IO)

    private companion object {
        const val CHANNEL_SUBSCRIBE_TIMEOUT_SECONDS = 20L
    }
}

internal fun isConversationSessionCurrent(
    ownerId: String,
    initialSessionIdentity: String,
    currentSession: AuthSession?,
): Boolean =
    currentSession?.userId == ownerId &&
        currentSession.sessionIdentity == initialSessionIdentity

internal fun parseConversationRealtimeEvent(
    event: String,
    payload: JsonObject,
    conversationId: String,
    ownerId: String,
    now: Instant = Instant.now(),
): ConversationRealtimeEvent? {
    if (payload.stringValue("conversation_id") != conversationId) return null

    return when (event) {
        "message_created" -> ConversationRealtimeEvent.MessageCreated
        "read_state_changed" -> {
            if (payload.stringValue("user_id") == ownerId) {
                null
            } else {
                ConversationRealtimeEvent.ReadStateChanged
            }
        }
        "typing_changed" -> {
            if (payload.stringValue("user_id") == ownerId) {
                null
            } else {
                val active = payload["is_typing"]?.jsonPrimitive?.booleanOrNull == true
                val expiresAt = payload.stringValue("expires_at")
                val notExpired = expiresAt?.let { value ->
                    runCatching { OffsetDateTime.parse(value).toInstant().isAfter(now) }.getOrDefault(false)
                } == true
                ConversationRealtimeEvent.TypingChanged(active && notExpired)
            }
        }
        "conversation_access_revoked" -> ConversationRealtimeEvent.AccessRevoked
        else -> null
    }
}

private fun JsonObject.stringValue(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull
