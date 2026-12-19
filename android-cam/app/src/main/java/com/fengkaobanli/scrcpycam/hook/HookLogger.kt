package com.fengkaobanli.scrcpycam.hook

import android.os.SystemClock
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.ConcurrentHashMap

/**
 * Defensive logging and safe-execution wrapper for all Xposed callbacks.
 * Throttles repeated errors to avoid spamming LSPosed logs and guarantees hook errors
 * never crash the target app (WeChat, Alipay, etc.).
 */
object HookLogger {
    private const val PREFIX = "[ScrcpyCam] "
    private val lastLogTime = ConcurrentHashMap<String, Long>()

    fun info(message: String) {
        try {
            XposedBridge.log("$PREFIX$message")
        } catch (_: Throwable) {
        }
    }

    fun warnThrottled(key: String, message: String, intervalMs: Long = 5_000L) {
        val now = SystemClock.uptimeMillis()
        val prev = lastLogTime[key] ?: 0L
        if (now - prev >= intervalMs) {
            lastLogTime[key] = now
            info("WARN($key): $message")
        }
    }

    inline fun safeHook(key: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            warnThrottled(key, "${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
