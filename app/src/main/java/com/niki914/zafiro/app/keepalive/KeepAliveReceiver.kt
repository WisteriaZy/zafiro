package com.niki914.zafiro.app.keepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.niki914.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

// WHY: broadcasts arrive without a UI, so work is offloaded to a short async scope while goAsync keeps it alive.
class KeepAliveReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            KeepAliveController.ACTION_TICK,
            -> {
                val appContext = context.applicationContext
                val pending = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        KeepAliveController.onTick(appContext)
                    } catch (throwable: Throwable) { // githooks:ignore bare-catch
                        Logger.w(TAG, "keep-alive tick failed: ${throwable.message}", throwable)
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private companion object {
        private const val TAG = "niki914_zafiro_KeepAliveReceiver"
    }
}
