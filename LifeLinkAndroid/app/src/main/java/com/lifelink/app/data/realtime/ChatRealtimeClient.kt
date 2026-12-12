package com.lifelink.app.data.realtime

import android.util.Log
import java.io.IOException
import com.lifelink.app.core.auth.AuthSession
import io.github.jan.supabase.createSupabaseClient
import io.github.jan.supabase.realtime.Realtime
import io.github.jan.supabase.realtime.broadcastFlow
import io.github.jan.supabase.realtime.channel
import io.github.jan.supabase.realtime.realtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.retryWhen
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
private const val CHAT_REALTIME_INITIAL_RETRY_DELAY_MILLIS = 2_000L
private const val CHAT_REALTIME_MAX_RETRY_DELAY_MILLIS = 30_000L
private const val CHAT_REALTIME_MAX_BACKOFF_EXPONENT = 4L
private const val CHAT_REALTIME_MAX_RETRY_EXPONENT = 4L

internal fun chatRealtimeRetryDelayMillis(attempt: Long): Long {
    val exponent = attempt.coerceIn(0L, CHAT_REALTIME_MAX_RETRY_EXPONENT).toInt()
    return (CHAT_REALTIME_INITIAL_RETRY_DELAY_MILLIS * (1L shl exponent))
        .coerceAtMost(CHAT_REALTIME_MAX_RETRY_DELAY_MILLIS)
}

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

    fun observeConversation(conversationId: String): Flow<Unit> =
        channelFlow {
            if (conversationId.isBlank()) return@channelFlow
            val initialSession = sessionFlow.value ?: return@channelFlow
            subscribeToConversation(conversationId, initialSession, this)
        }.retryWhen { failure, attempt ->
            if (failure is CancellationException) {
                false
            } else {
                Log.w(
                    CHAT_REALTIME_TAG,
                    "Private conversation events disconnected; retrying while history refresh remains active.",
                    failure,
                )
                delay(chatRealtimeRetryDelayMillis(attempt))
                true
            }
        }

    private suspend fun subscribeToConversation(
        conversationId: String,
        initialSession: AuthSession,
        scope: ProducerScope<Unit>,
    ) {
        channelMutex.withLock {
            val activeSession = sessionFlow.value
                ?.takeIf { it.sessionIdentity == initialSession.sessionIdentity }
                ?: return@withLock
            val channel = client.channel(conversationRealtimeTopic(conversationId)) {
                isPrivate = true
            }
            val subscriptionJob = checkNotNull(scope.coroutineContext[Job])
            val eventJob = launchMessageEventCollector(scope, channel, conversationId, scope)
            val sessionJob = launchSessionTokenMonitor(scope, channel, initialSession, subscriptionJob)

            try {
                client.realtime.setAuth(activeSession.accessToken)
                channel.subscribe(blockUntilSubscribed = true)
                Log.d(CHAT_REALTIME_TAG, "Subscribed to private message hints for the active conversation.")
                eventJob.join()
                throw IOException("The private conversation event stream ended.")
            } finally {
                withContext(NonCancellable) {
                    eventJob.cancelAndJoin()
                    sessionJob.cancelAndJoin()
                    runCatching { client.realtime.removeChannel(channel) }
                        .onFailure {
                            Log.w(CHAT_REALTIME_TAG, "The private conversation channel could not be removed cleanly.", it)
                        }
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // The socket flow may fail with protocol or decoding exceptions.
    private fun launchMessageEventCollector(
        scope: CoroutineScope,
        channel: io.github.jan.supabase.realtime.RealtimeChannel,
        conversationId: String,
        output: SendChannel<Unit>,
    ): Job = scope.launch {
        try {
            channel.broadcastFlow<JsonObject>(CHAT_MESSAGE_CREATED_EVENT).collect { payload ->
                if (matchesConversationMessageBroadcast(conversationId, payload)) {
                    // The event is only a hint. The UI fetches the full, authorized history.
                    output.send(Unit)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(CHAT_REALTIME_TAG, "The conversation event stream stopped unexpectedly.", failure)
            throw IOException("The private conversation event stream stopped.", failure)
        }
    }

    private fun launchSessionTokenMonitor(
        scope: CoroutineScope,
        channel: io.github.jan.supabase.realtime.RealtimeChannel,
        initialSession: AuthSession,
        subscriptionJob: Job,
    ): Job = scope.launch {
        var latestAccessToken = initialSession.accessToken
        sessionFlow.collect { session ->
            when {
                session == null || session.sessionIdentity != initialSession.sessionIdentity -> {
                    subscriptionJob.cancel(
                        CancellationException("The authenticated LifeLink session changed."),
                    )
                }
                session.accessToken != latestAccessToken -> {
                    latestAccessToken = session.accessToken
                    refreshChannelToken(channel, latestAccessToken)
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // The channel's auth refresh is owned by the external transport.
    private suspend fun refreshChannelToken(
        channel: io.github.jan.supabase.realtime.RealtimeChannel,
        accessToken: String,
    ) {
        try {
            channel.updateAuth(accessToken)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(CHAT_REALTIME_TAG, "The private channel token could not be refreshed.", failure)
            throw IOException("The private Realtime channel token could not be refreshed.", failure)
        }
    }

}
