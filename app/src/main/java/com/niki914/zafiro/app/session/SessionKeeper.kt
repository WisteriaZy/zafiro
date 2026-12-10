package com.niki914.zafiro.app.session

import com.niki914.logging.Logger
import com.niki914.zafiro.api.AgentControl
import com.niki914.zafiro.api.AgentManager
import com.niki914.zafiro.api.TurnStart
import com.niki914.zafiro.api.model.AgentState
import com.niki914.zafiro.api.model.TurnOutcome
import com.niki914.zafiro.api.model.isRunning
import com.niki914.zafiro.repo.DEFAULT_SESSION_PROMPT
import com.niki914.zafiro.repo.XRepo
import com.niki914.zafiro.service.findService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// WHY: a kept-alive session never lets the model end the conversation; each completed turn re-injects a continuation prompt.
object SessionKeeper {

    private const val TAG = "niki914_zafiro_SessionKeeper"

    // WHY: long enough that the previous turn's terminal state is fully folded before the next draft is consumed.
    private const val CONTINUE_DELAY_MS = 600L
    private const val SOURCE = "session_keepalive"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val activeFlow = MutableStateFlow(false)
    val active: StateFlow<Boolean> = activeFlow.asStateFlow()

    private var watchJob: Job? = null

    fun start() {
        if (activeFlow.value) return
        activeFlow.value = true
        Logger.i(TAG, "session armed")
        watchJob?.cancel()
        watchJob = scope.launch { watch() }
        // WHY: starting a session must immediately send the continuation prompt so the model has something to do.
        scope.launch { continueTurn(round = 0) }
    }

    fun stop() {
        val wasActive = disarm()
        if (wasActive) {
            Logger.i(TAG, "session disarmed")
        }
        requestStop()
    }

    private fun disarm(): Boolean {
        val wasActive = activeFlow.value
        activeFlow.value = false
        val job = watchJob
        watchJob = null
        job?.cancel()
        return wasActive
    }

    private fun requestStop() {
        findService<AgentControl>()?.stop()
    }

    private suspend fun watch() {
        val control = findService<AgentControl>()
        if (control == null) {
            Logger.w(TAG, "agent control unavailable, session disarmed")
            disarm()
            return
        }

        var roundSeen = false
        var autoRounds = 0
        var continuing = false

        control.status.collect { status ->
            if (!activeFlow.value) return@collect
            if (status.isRunning) {
                roundSeen = true
                return@collect
            }
            if (status !is AgentState.Idle) return@collect

            when (status.lastOutcome) {
                // WHY: a user stop or an explicit interrupt is an intentional exit from the session.
                TurnOutcome.Interrupted -> {
                    roundSeen = false
                    Logger.i(TAG, "session interrupted by user")
                    disarm()
                }

                TurnOutcome.Completed -> {
                    if (!roundSeen || continuing) return@collect
                    val maxRounds = XRepo.floatingBallSessionMaxRounds()
                    if (autoRounds >= maxRounds) {
                        roundSeen = false
                        Logger.i(TAG, "auto continue limit reached rounds=$autoRounds")
                        disarm()
                        return@collect
                    }
                    roundSeen = false
                    autoRounds++
                    continuing = true
                    scope.launch {
                        try {
                            delay(CONTINUE_DELAY_MS)
                            continueTurn(autoRounds)
                        } finally {
                            continuing = false
                        }
                    }
                }

                TurnOutcome.Failed -> {
                    roundSeen = false
                }

                // WHY: a reset idle state carries no outcome, so there is nothing to continue.
                null -> {
                    roundSeen = false
                }
            }
        }
        Logger.i(TAG, "status stream completed, session disarmed")
        disarm()
    }

    private suspend fun continueTurn(round: Int) {
        if (!activeFlow.value) return
        val agent = findService<AgentManager>()?.main
        if (agent == null) {
            Logger.w(TAG, "agent manager unavailable, session disarmed")
            disarm()
            return
        }
        val prompt = XRepo.floatingBallSessionPrompt().trim().ifBlank { DEFAULT_SESSION_PROMPT }
        // WHY: the agent mutates turn bookkeeping without synchronization, so submission stays on the main thread.
        val start = withContext(Dispatchers.Main.immediate) {
            val previousDraft = agent.draft.value
            agent.updateDraft { it.copy(text = prompt) }
            val result = agent.stream(SOURCE)
            if (result != TurnStart.Started) {
                // WHY: restore only when the draft still holds the injected text so concurrent typing is never lost.
                agent.updateDraft { current -> if (current.text == prompt) previousDraft else current }
            }
            result
        }
        when (start) {
            TurnStart.Started -> Logger.i(TAG, "session turn started round=$round")
            TurnStart.Busy -> Logger.d(TAG, "session turn skipped reason=busy")
            TurnStart.DraftEmpty -> Logger.d(TAG, "session turn skipped reason=draftEmpty")
        }
    }
}
