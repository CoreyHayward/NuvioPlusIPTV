package com.nuvio.tv.livetv.data

import android.app.ActivityManager
import android.os.SystemClock
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import com.nuvio.tv.core.image.PlaybackImageCache
import com.nuvio.tv.livetv.model.LiveTvLoadReport
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * Tells the app when to let go of things it can read again (guide hours off screen, pictures).
 *
 * Two signals: Android's own warnings (the box is short of memory, or the app left the screen),
 * and the app's own memory limit getting nearly full. Android never warns about the second, and
 * it is the one that crashes small TVs (a 224 MB limit full while the box itself has room).
 * Nothing playing, recording or on screen is touched.
 */
object MemoryPressure {
    enum class Reason { APP_LIMIT, SYSTEM_LOW, LEFT_SCREEN }

    private val _events = MutableSharedFlow<Reason>(extraBufferCapacity = 4)
    val events: SharedFlow<Reason> = _events.asSharedFlow()

    private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                when {
                    // In the background (and possibly next to be closed), or every screen hidden.
                    level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> _events.tryEmit(Reason.LEFT_SCREEN)
                    // On screen, but the box is running low (older Android versions send this).
                    level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> _events.tryEmit(Reason.SYSTEM_LOW)
                }
            }
            override fun onLowMemory() { _events.tryEmit(Reason.SYSTEM_LOW) }
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
        })
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            val lowTier = MemoryBudget.isLowRamTier
            val policy = MemoryPressurePolicy(lowTier)
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val ram = ActivityManager.MemoryInfo()
            var lastReportAt: Long? = null
            while (true) {
                delay(if (lowTier) 5_000L else 15_000L)
                val rt = Runtime.getRuntime()
                val max = rt.maxMemory()
                val used = rt.totalMemory() - rt.freeMemory()
                val validRam = lowTier && manager != null && runCatching {
                    manager.getMemoryInfo(ram)
                }.isSuccess
                val now = SystemClock.elapsedRealtime()
                val action = policy.sample(now, used, max, MemoryBudget.heapMb * 1024L * 1024L,
                    availableBytes = if (validRam) ram.availMem else Long.MAX_VALUE,
                    thresholdBytes = if (validRam) ram.threshold else 0L,
                    osLow = validRam && ram.lowMemory)
                if (action != null) {
                    // No ImageLoader construction just to evict pictures.
                    PlaybackImageCache.trimForPressure()
                    val reason = when(action) {
                        MemoryPressurePolicy.Action.APP_LIMIT -> Reason.APP_LIMIT
                        MemoryPressurePolicy.Action.SYSTEM_LOW -> Reason.SYSTEM_LOW
                    }
                    _events.tryEmit(reason)
                    if (lastReportAt?.let { now - it >= REPORT_EVERY_MS } != false) {
                        lastReportAt = now
                        val status = if (reason == Reason.SYSTEM_LOW && validRam)
                            "System memory low (${ram.availMem shr 20} MB free)"
                        else "App memory nearly full (${used shr 20} of ${max shr 20} MB)"
                        LiveTvLoadReport.add("$status: let go of guide hours and pictures not on screen")
                    }
                }
            }
        }
    }

    private const val REPORT_EVERY_MS = 60 * 60_000L
}
