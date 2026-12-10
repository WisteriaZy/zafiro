package com.niki914.zafiro.chat

import com.niki914.logging.Logger
import com.niki914.okia.Okia
import com.niki914.zafiro.api.util.runCatchingCancellable
import com.niki914.zafiro.settings.RuntimeEnvironment

private const val LOG_TAG = "niki914_zafiro_ChannelFailover"

// WHY: evaluates whether a failed attempt is a channel-level failure that another provider could survive.
internal fun LlmErrorCode?.isChannelFallbackWorthy(): Boolean = when (this) {
    null,
    LlmErrorCode.ConfigRequired,
    LlmErrorCode.Auth,
    LlmErrorCode.Quota,
    LlmErrorCode.RateLimit,
    LlmErrorCode.Overloaded,
    LlmErrorCode.Transport,
    LlmErrorCode.RetryExhausted,
    LlmErrorCode.IdleTimeout,
    -> true

    LlmErrorCode.TurnConflict,
    LlmErrorCode.Parse,
    LlmErrorCode.HookFailed,
    LlmErrorCode.ToolExecutionFailed,
    LlmErrorCode.OutputTruncated,
    LlmErrorCode.Repetition,
    -> false
}

// WHY: builds the ordered attempt chain; null keeps the bound config so the primary attempt is unchanged.
internal suspend fun resolveChannelCandidates(boundConfigId: String): List<String?> {
    val fallbackIds = runCatchingCancellable {
        RuntimeEnvironment.awaitSettingsGateway()
            .readLlmFallbackConfigIds(boundConfigId.takeIf { it.isNotBlank() })
    }.getOrDefault(emptyList())
    return listOf(null) + fallbackIds
        .filter { it.isNotBlank() && it != boundConfigId }
        .distinct()
}

// WHY: holds a turn's events until the first content arrives so a failed attempt can be replayed without duplicate output.
internal class ChannelFailoverGate(
    private val sink: suspend (LlmStreamEvent) -> Unit,
) {
    private val pending = mutableListOf<LlmStreamEvent>()
    private var passThrough = false

    var failure: LlmStreamEvent.Error? = null
        private set

    // WHY: once content is visible a replay would duplicate the reply, so switching becomes unsafe.
    val emittedContent: Boolean get() = passThrough

    suspend fun accept(event: LlmStreamEvent) {
        if (passThrough) {
            sink(event)
            return
        }
        when (event) {
            is LlmStreamEvent.TextDelta,
            is LlmStreamEvent.ThinkingStarted,
            is LlmStreamEvent.ThinkingEnded,
            is LlmStreamEvent.ToolPending,
            is LlmStreamEvent.ToolRunning,
            is LlmStreamEvent.ToolSucceeded,
            is LlmStreamEvent.ToolFailed,
            -> {
                passThrough = true
                flush()
                sink(event)
            }

            is LlmStreamEvent.Error -> {
                failure = event
                pending.add(event)
            }

            else -> pending.add(event)
        }
    }

    suspend fun flush() {
        pending.forEach { sink(it) }
        pending.clear()
    }

    fun discard() {
        pending.clear()
    }

    fun shouldSwitch(hasNextCandidate: Boolean): Boolean =
        !passThrough && failure?.code.isChannelFallbackWorthy() == true && hasNextCandidate

    // WHY: rewinds the failed attempt's user message and announces the switch before the next candidate runs.
    suspend fun switchToBackup(
        session: Okia,
        anchorLeafId: String?,
        fromLabel: String,
        toId: String?,
        attempt: Int,
        candidateCount: Int,
    ) {
        Logger.w(
            LOG_TAG,
            "channel unavailable from=$fromLabel to=$toId code=${failure?.code}"
        )
        discard()
        if (anchorLeafId != null) {
            runCatchingCancellable { session.rewind(anchorLeafId) }
                .onFailure { Logger.w(LOG_TAG, "rewind before channel switch failed: ${it.message}") }
        }
        sink(
            LlmStreamEvent.Retrying(
                attempt = attempt,
                maxAttempts = candidateCount,
                delayMs = 0L,
                reason = "channel_fallback",
            )
        )
    }
}
