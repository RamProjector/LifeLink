package com.lifelink.app.data.realtime

import android.util.Log
import com.lifelink.app.core.auth.AuthSession
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.broadcastFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Duration.Companion.seconds

private const val CHAT_REALTIME_TAG = "LifeLinkChatRealtime"
private const val CHAT_MESSAGE_CREATED_EVENT = "message_created"

internal fun conversationRealtimeTopic(conversationId: String): String {
    require(conversationId.isNotBlank()) { "A conversation is required for a Realtime channel." }
    return "conversation:$conversationId"
}

internal fun matchesConversationMessageBroadcast(
    conversationId: String,
    payload: JsonObject,
): Boolean {
    if (conversationId.isBlank()) return false
    val eventConversationId = payload["conversation_id"]?.jsonPrimitive?.contentOrNull
    val eventMessageId = payload["message_id"]?.jsonPrimitive?.contentOrNull
    return eventConversationId == conversationId && !eventMessageId.isNullOrBlank()
}

/**
 * Private Broadcasts are change hints only. A matching hint causes the screen
 * to reload the canonical message history from FastAPI; no message body,
 * attachment URL, or participant data is trusted from the Realtime payload.
 */
internal class ChatRealtimeClient(
    supabaseUrl: String,
    publishableKey: String,
    private val sessionFlow: StateFlow<AuthSession?>,
) {
    private val client = createSupabaseClient(supabaseUrl, publishableKey) {
        accessToken = { sessionFlow.value?.accessToken }
        install(Realtime) {
            heartbeatInterval = 15.seconds
            reconnectDelay = 7.seconds
            maxAttempts = 5
        }
    }
    private val channelMutex = Mutex()

    @Suppress("TooGenericExceptionCaught") // The external Realtime transport may report protocol, socket, or decoding failures.
    fun observeConversation(conversationId: String): Flow<Unit> = channelFlow {
        if (conversationId.isBlank()) return@channelFlow
        val initialSession = sessionFlow.value ?: return@channelFlow

        channelMutex.withLock {
            val currentSession = sessionFlow.value
                ?.takeIf { it.sessionIdentity == initialSession.sessionIdentity }
                ?: return@withLock
            val channel = client.channel(conversationRealtimeTopic(conversationId)) {
                isPrivate = true
            }
            val subscriptionJob = checkNotNull(currentCoroutineContext()[Job])
            var latestAccessToken = currentSession.accessToken

            val eventJob = launch {
                try {
                    channel.broadcastFlow<JsonObject>(CHAT_MESSAGE_CREATED_EVENT).collect { payload ->
                        if (matchesConversationMessageBroadcast(conversationId, payload)) {
                            // The event is only a hint. The UI fetches the full, authorized history.
                            send(Unit)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(CHAT_REALTIME_TAG, "The conversation event stream stopped; history refresh remains active.", failure)
                }
            }
            val sessionJob = launch {
                sessionFlow.collect { session ->
                    when {
                        session == null || session.sessionIdentity != initialSession.sessionIdentity -> {
                            subscriptionJob.cancel(
                                CancellationException("The authenticated LifeLink session changed."),
                            )
                        }
                        session.accessToken != latestAccessToken -> {
                            latestAccessToken = session.accessToken
                            try {
                                channel.updateAuth(latestAccessToken)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                Log.w(CHAT_REALTIME_TAG, "The private channel token could not be refreshed.", failure)
                                subscriptionJob.cancel(
                                    CancellationException("The Realtime channel could not refresh its session token."),
                                )
                            }
                        }
                    }
                }
            }

            try {
                client.realtime.setAuth(currentSession.accessToken)
                channel.subscribe(blockUntilSubscribed = true)
                Log.d(CHAT_REALTIME_TAG, "Subscribed to private message hints for the active conversation.")
                awaitCancellation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Polling and reconnect refresh remain active when Realtime is unavailable.
                Log.w(CHAT_REALTIME_TAG, "Private conversation events are unavailable; using history refresh.", failure)
            } finally {
                withContext(NonCancellable) {
                    eventJob.cancelAndJoin()
                    sessionJob.cancelAndJoin()
                    runCatching { client.realtime.removeChannel(channel) }
                        .onFailure { Log.w(CHAT_REALTIME_TAG, "The private conversation channel could not be removed cleanly.", it) }
                }
            }
        }
    }
}
