package com.niki914.zafiro.app.session

import com.niki914.logging.Logger
import com.niki914.zafiro.api.Agent
import com.niki914.zafiro.api.AgentControl
import com.niki914.zafiro.api.AgentManager
import com.niki914.zafiro.api.TurnStart
import com.niki914.zafiro.api.model.AgentState
import com.niki914.zafiro.api.model.Draft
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
        kickOffIfIdle()
    }

    // WHY: arming a session on an idle conversation must produce visible progress instead of a dead button.
    private fun kickOffIfIdle() {
        val agent = findService<AgentManager>()?.main ?: return
        if (agent.status.value.isRunning || agent.conversation.value.turns.isEmpty()) return
        scope.launch {
            delay(CONTINUE_DELAY_MS)
            if (activeFlow.value) {
                continueTurn(round = 0)
            }
        }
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
        val previousDraft = agent.draft.value
        agent.updateDraft { it.copy(text = prompt) }
        when (agent.stream(SOURCE)) {
            TurnStart.Started -> Logger.i(TAG, "auto continue round=$round promptLength=${prompt.length}")

            TurnStart.Busy -> {
                restoreDraft(agent, prompt, previousDraft)
                Logger.d(TAG, "auto continue skipped reason=busy")
            }

            TurnStart.DraftEmpty -> {
                restoreDraft(agent, prompt, previousDraft)
                Logger.d(TAG, "auto continue skipped reason=draftEmpty")
            }
        }
    }

    // WHY: restore only when the draft still holds the injected text so concurrent user typing is never clobbered.
    private fun restoreDraft(agent: Agent, prompt: String, previous: Draft) {
        agent.updateDraft { current ->
            if (current.text == prompt) previous else current
        }
    }
}
