package com.niki914.zafiro.app.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.niki914.logging.Logger
import com.niki914.shizuku.ShizukuClient
import com.niki914.zafiro.api.util.runCatchingCancellable
import com.niki914.zafiro.app.notification.ResidentNotificationManager
import com.niki914.zafiro.business.permission.Channel
import com.niki914.zafiro.business.permission.Permission
import com.niki914.zafiro.business.permission.PermissionManager
import com.niki914.zafiro.business.permission.PermissionState
import com.niki914.zafiro.repo.XRepo
import com.niki914.zafiro.runtime.service.AgentRuntimeService
import com.niki914.zafiro.service.findService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes

// WHY: keep-alive combines a sticky foreground service, an AlarmManager tick and Shizuku-backed silent grant repair.
object KeepAliveController {

    private const val TAG = "niki914_zafiro_KeepAlive"
    const val ACTION_TICK = "com.niki914.zafiro.action.KEEP_ALIVE_TICK"

    private const val ALARM_REQUEST_CODE = 41_001

    private val TICK_INTERVAL_MS = 15.minutes.inWholeMilliseconds
    private val WATCHDOG_INTERVAL_MS = 5.minutes.inWholeMilliseconds

    private const val SERVICE_START_SETTLE_MS = 400L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var observeJob: Job? = null
    private var watchdogJob: Job? = null

    fun start(context: Context) {
        if (observeJob != null) return
        val appContext = context.applicationContext
        observeJob = scope.launch {
            // WHY: flows start at defaults until settings hydrate, so a bare false must not cancel a persisted alarm.
            var sawEnabled = false
            XRepo.keepAliveEnabledSetting.collect { enabled ->
                if (enabled) {
                    sawEnabled = true
                    enable(appContext)
                } else if (sawEnabled) {
                    disable(appContext)
                }
            }
        }
    }

    // WHY: alarm delivery must re-enter here from a cold process, so everything is re-derived from settings.
    suspend fun onTick(context: Context) {
        if (!XRepo.keepAliveEnabled()) return
        ensureForegroundService(context)
        scheduleTick(context)
        restoreGrants(context)
        startWatchdog(context)
    }

    private suspend fun enable(context: Context) {
        Logger.i(TAG, "keep-alive enabled")
        ensureForegroundService(context)
        scheduleTick(context)
        restoreGrants(context)
        startWatchdog(context)
    }

    private fun disable(context: Context) {
        Logger.i(TAG, "keep-alive disabled")
        watchdogJob?.cancel()
        watchdogJob = null
        cancelTick(context)
    }

    private fun startWatchdog(context: Context) {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(WATCHDOG_INTERVAL_MS)
                if (!XRepo.keepAliveEnabled()) break
                ensureForegroundService(context)
                restoreGrants(context)
            }
        }
    }

    suspend fun ensureForegroundService(context: Context) {
        if (AgentRuntimeService.isRunning()) return
        runCatchingCancellable { ResidentNotificationManager.start(context) }
            .onFailure { Logger.w(TAG, "foreground service start failed: ${it.message}") }
        delay(SERVICE_START_SETTLE_MS)
        if (AgentRuntimeService.isRunning()) return
        startForegroundServiceViaShell(context)
    }

    // WHY: background FGS starts are blocked for regular apps, but a Shizuku shell (uid 2000) may start it.
    private suspend fun startForegroundServiceViaShell(context: Context) {
        val client = runCatchingCancellable { ShizukuClient.create(context) }.getOrNull()
        if (client == null || !client.isAuthorized) return
        val component = "${context.packageName}/${AgentRuntimeService::class.java.name}"
        val result = runCatchingCancellable {
            client.exec("am start-foreground-service -n $component", timeoutMillis = 5_000L)
        }.getOrNull()
        Logger.i(
            TAG,
            "shell start-foreground-service exit=${result?.exitCode} running=${AgentRuntimeService.isRunning()}"
        )
    }

    private suspend fun restoreGrants(context: Context) {
        val permissions = findService<PermissionManager>() ?: return

        // WHY: arming happens regardless of shell availability so a later loss can still be repaired.
        val accessibilityStatus = permissions.status(Permission.ACCESSIBILITY)
        if (accessibilityStatus == PermissionState.GRANTED) {
            if (!XRepo.keepAliveAccessibilityArmed()) {
                XRepo.setKeepAliveAccessibilityArmed(true)
            }
        }

        val client = runCatchingCancellable { ShizukuClient.create(context) }.getOrNull()
        if (client == null || !client.isAuthorized) return

        if (permissions.status(Permission.BATTERY_OPTIMIZATION) != PermissionState.GRANTED) {
            Logger.i(TAG, "battery whitelist missing, restoring via shizuku")
            permissions.request(Permission.BATTERY_OPTIMIZATION, Channel.SHIZUKU)
        }

        if (accessibilityStatus != PermissionState.GRANTED && XRepo.keepAliveAccessibilityArmed()) {
            Logger.i(TAG, "accessibility service lost, restoring via shizuku")
            permissions.request(Permission.ACCESSIBILITY, Channel.SHIZUKU)
        }
    }

    // WHY: exposed for onTaskRemoved so the next tick can revive the service without waiting for the loop.
    fun scheduleNextTick(context: Context) {
        scheduleTick(context)
    }

    private fun scheduleTick(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        runCatchingCancellable {
            alarms.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + TICK_INTERVAL_MS,
                tickIntent(context),
            )
        }.onFailure { Logger.w(TAG, "schedule keep-alive tick failed: ${it.message}") }
    }

    private fun cancelTick(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        runCatchingCancellable { alarms.cancel(tickIntent(context)) }
    }

    private fun tickIntent(context: Context): PendingIntent {
        val intent = Intent(context, KeepAliveReceiver::class.java).setAction(ACTION_TICK)
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
