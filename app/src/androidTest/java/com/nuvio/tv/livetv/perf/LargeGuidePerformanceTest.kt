package com.nuvio.tv.livetv.perf

import android.content.Intent
import android.net.Uri
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.MainActivity
import com.nuvio.tv.livetv.ui.LiveTvViewModel
import com.nuvio.tv.livetv.ui.LoadingEntryPoint
import com.nuvio.tv.ui.navigation.NuvioNavHost
import com.nuvio.tv.ui.navigation.Screen
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.ceil

/**
 * Opt-in fixture benchmark on a disposable emulator, using the production repository
 * and the real Live TV navigation/Compose screen. No production hooks or account keys.
 * Separate instrumentation invocations seed the disk and measure cached navigation.
 */
@RunWith(AndroidJUnit4::class)
class LargeGuidePerformanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val base: String get() = requireNotNull(args.getString("guidePerfBase")).trimEnd('/')
    private val count: Int get() = requireNotNull(args.getString("guidePerfChannels")).toInt()
    private val guideCount: Int get() = requireNotNull(args.getString("guidePerfMapped")).toInt()
    private val groupSize: Int get() = requireNotNull(args.getString("guidePerfGroupSize")).toInt()
    private val loading get() = EntryPointAccessors.fromApplication(context.applicationContext, LoadingEntryPoint::class.java)
    private val prefs get() = loading.liveTvPreferences()
    private val repo get() = loading.liveTvRepository()

    private fun requireFixture() {
        assumeTrue("Opt-in local fixture only", args.containsKey("guidePerfBase"))
        require(Uri.parse(base).let { it.scheme == "http" && it.host in setOf("10.0.2.2", "127.0.0.1") })
        require(count in 100..200_000 && groupSize >= 40 && count >= groupSize * 3 && guideCount in 1..count)
        // Never add a synthetic playlist to someone else's real profile.
        require(android.os.Build.FINGERPRINT.contains("generic") ||
            android.os.Build.FINGERPRINT.contains("emulator") || android.os.Build.MODEL.contains("sdk", ignoreCase = true)) {
            "Only run on a disposable emulator"
        }
        assertTrue("Benchmark requires the constrained memory tier; budget heap=${MemoryBudget.heapMb} MiB, runtime max heap=${Runtime.getRuntime().maxMemory() / (1024 * 1024)} MiB", MemoryBudget.isLowRamTier)
    }

    private fun now() = SystemClock.elapsedRealtime()
    private fun heapUsedKb(): Long = Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1024 }
    private fun memory() = JSONObject().put("heapUsedKb", heapUsedKb())
        .put("heapMaxKb", Runtime.getRuntime().maxMemory() / 1024)
        .put("pssKb", Debug.getPss())
    private class PeakSampler : AutoCloseable {
        private val peakHeapKb = AtomicLong()
        private val peakPssKb = AtomicLong()
        private val thread = Thread({
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val used = Runtime.getRuntime().let { (it.totalMemory() - it.freeMemory()) / 1024 }
                    peakHeapKb.accumulateAndGet(used) { a, b -> maxOf(a, b) }
                    peakPssKb.accumulateAndGet(Debug.getPss()) { a, b -> maxOf(a, b) }
                    Thread.sleep(2_000)
                }
            } catch (_: InterruptedException) { }
        }, "guide-perf-memory").apply { isDaemon = true; start() }
        fun snapshot() = JSONObject().put("peakSampledHeapKb", peakHeapKb.get()).put("peakSampledPssKb", peakPssKb.get())
        override fun close() { thread.interrupt(); thread.join(5_000) }
    }
    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    // gfxinfo is collected from Android's renderer, not the Compose test clock.
    // The reset immediately before the D-pad burst excludes launch and group setup.
    private fun gfxFrames(dump: String): List<Long> {
        var header: List<String> = emptyList()
        return dump.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(',')
            if (parts.firstOrNull() == "Flags") { header = parts; return@mapNotNull null }
            if (line.contains("---PROFILEDATA---")) { header = emptyList(); return@mapNotNull null }
            if (header.isEmpty() || parts.size < header.size - 1 || parts.firstOrNull() != "0") return@mapNotNull null
            val intended = parts.getOrNull(header.indexOf("IntendedVsync"))?.toLongOrNull() ?: return@mapNotNull null
            val complete = parts.getOrNull(header.indexOf("FrameCompleted"))?.toLongOrNull() ?: return@mapNotNull null
            (complete - intended).takeIf { intended > 0 && it in 1..10_000_000_000L }
        }.sorted().toList()
    }
    private fun report(name: String, data: JSONObject) {
        val file = File(requireNotNull(context.getExternalFilesDir(null)), "guide-perf-$name.json")
        file.writeText(data.put("channels", count).put("guideChannels", guideCount)
            .put("groupSize", groupSize).put("lowRamTier", MemoryBudget.isLowRamTier).toString(2))
    }
    private fun await(timeout: Long, message: String, ok: () -> Boolean) {
        val deadline = now() + timeout
        while (now() < deadline) {
            if (ok()) return
            Thread.sleep(25)
        }
        assertTrue(message, ok())
    }

    @Test fun seedFixture() {
        requireFixture()
        runBlocking {
            withTimeout(60_000) { prefs.activeProfileReady.first { it } }
            assertTrue("Use a clean emulator; existing playlist present", prefs.currentPlaylists().isEmpty())
            assertTrue("Use a clean emulator; existing guide present", prefs.currentEpgSources().isEmpty())
            prefs.updateSettings { it.copy(showPreview = false, resumeLastInPreview = false,
                autoPlayLastChannel = false, keepLiveOnHome = false, previewHomeChannels = false,
                showAllChannelsGroup = true, groupDuplicateChannels = false,
                openLiveTvTab = "guide", browseByChannelName = true, modernInterface = true,
                cleanChannelNames = true, channelSort = com.nuvio.tv.livetv.model.ChannelSort.NAME,
                homeRowSource = "favorites") }
        }
        repo.ensureLoaded()
        val start = now()
        val peak = PeakSampler()
        try {
            val source = runBlocking {
                repo.addPlaylist("Guide performance fixture", "$base/playlist.m3u",
                    epgUrl = "$base/guide.xml.gz", importVod = false)
            }
            await(1_200_000, "Fixture import/EPG match did not complete: " + repo.status.value) {
                repo.channels.value.size == count && repo.autoMatches.value.size >= guideCount &&
                    repo.status.value.loadedOnce && !repo.status.value.loading
            }
            assertEquals(count, repo.channels.value.count { it.sourceId == source })
            assertEquals(guideCount, repo.autoMatches.value.size)
            val importMs = now() - start
            val favorites = repo.channels.value.take(37).map { it.key }
            runBlocking { prefs.setFavoritesIn(favorites, favorites.toSet()) }
            assertEquals(37, runBlocking { withTimeout(60_000) { prefs.userState.first { it.favorites.size == 37 } } }.favorites.size)
            report("seed", JSONObject().put("importAndMatchMs", importMs)
                .put("seededFavorites", 37).put("matched", repo.autoMatches.value.size).put("memory", memory()).put("peakMemory", peak.snapshot()))
        } finally { peak.close() }
    }

    @Test fun cachedGuideNavigation() {
        requireFixture()
        val label = requireNotNull(args.getString("guidePerfLabel")).also { require(it.matches(Regex("[a-z0-9-]{1,32}"))) }
        runBlocking {
            withTimeout(60_000) { prefs.activeProfileReady.first { it } }
            val sources = prefs.currentPlaylists()
            assertEquals("Run seedFixture first on a disposable emulator", 1, sources.size)
            assertEquals("$base/playlist.m3u", sources.single().url)
            assertEquals(37, prefs.userState.first().favorites.size)
        }
        val vm = AtomicReference<LiveTvViewModel?>()
        val route = AtomicReference("")
        val frames = Collections.synchronizedList(mutableListOf<Long>())
        val dropped = AtomicInteger()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, missed ->
            frames.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
            dropped.addAndGet(missed)
        }
        val frameThread = HandlerThread("guide-perf-frames").apply { start() }
        val window = AtomicReference<Window?>()
        val start = now()
        val peak = PeakSampler()
        var attached = false
        try {
            ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
                scenario.onActivity { activity ->
                    window.set(activity.window)
                    activity.setContent {
                        NuvioTheme {
                            val nav = rememberNavController()
                            NuvioNavHost(nav, startDestination = Screen.LiveTv.route)
                            val entry by nav.currentBackStackEntryAsState()
                            SideEffect { route.set(entry?.destination?.route.orEmpty()) }
                            entry?.takeIf { it.destination.route == Screen.LiveTv.route }?.let { owner ->
                                val model = hiltViewModel<LiveTvViewModel>(owner)
                                SideEffect { vm.set(model) }
                            }
                        }
                    }
                }
                // A Compose instrumentation rule drives the frame clock while waiting for UI
                // idleness / a condition. Blocking the test thread with plain Thread.sleep
                // here can leave the just-installed navigation composition unadvanced.
                var lastLog = 0L
                compose.waitUntil(180_000) {
                    val model = vm.get()
                    val state = model?.uiState?.value
                    if (now() - lastLog >= 5_000) {
                        android.util.Log.i("GuidePerf", "route=${route.get()} model=${model != null} settings=${model?.settingsLoaded?.value} menu=${model?.menuStyleLoaded?.value} rows=${state?.channels?.size} catalog=${state?.allVisibleChannels?.size} repository=${repo.channels.value.size}")
                        lastLog = now()
                    }
                    route.get() == Screen.LiveTv.route && model?.let {
                        it.settingsLoaded.value && it.menuStyleLoaded.value && it.uiState.value.channels.isNotEmpty()
                    } == true
                }
                val model = requireNotNull(vm.get())
                val firstRowsMs = now() - start
                // Validate populated, visible guide (not just a loading screen or empty group).
                val firstName = "Perf Channel 000001"
                compose.waitUntil(120_000) {
                    compose.onAllNodes(hasText(firstName)).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onAllNodes(hasText(firstName))[0].assertIsDisplayed()
                val firstVisibleMs = now() - start
                // Require at least one real current listing before reporting a usable EPG.
                compose.waitUntil(120_000) {
                    compose.onAllNodes(hasText("Perf Programme 000001", substring = true)).fetchSemanticsNodes().isNotEmpty()
                }
                val guideVisibleMs = now() - start
                await(180_000, "Stored catalogue and group index did not restore") {
                    model.uiState.value.groups.count { it.title.startsWith("Perf Group ") } == (count + groupSize - 1) / groupSize &&
                        model.uiState.value.allVisibleChannels.size == count
                }
                val catalogueReadyMs = now() - start
                val groups = model.uiState.value.groups.filter { it.title.startsWith("Perf Group ") }.sortedBy { it.title }
                val groupTimes = JSONArray()
                // Measure real ViewModel group selection, with a rendered-row assertion.
                for (index in listOf(1, 2, 0, 1, 0)) {
                    val group = groups[index]
                    val t = now()
                    instrumentation.runOnMainSync { model.selectGroup(group.id) }
                    await(30_000, "Selected group did not populate: " + group.title) {
                        model.uiState.value.selectedGroupId == group.id &&
                            model.uiState.value.channels.size == groupSize
                    }
                    val stateMs = now() - t
                    val name = "Perf Channel %06d".format(java.util.Locale.US, index * groupSize + 1)
                    compose.waitUntil(30_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onAllNodes(hasText(name))[0].assertIsDisplayed()
                    groupTimes.put(JSONObject().put("group", group.title).put("stateMs", stateMs).put("visibleMs", now() - t))
                }
                val focused = compose.onAllNodes(hasText(firstName) and
                    SemanticsMatcher.keyIsDefined(SemanticsActions.RequestFocus))[0]
                focused.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
                focused.assertIsFocused()
                val before = memory()
                // Measure only the D-pad burst, excluding test setup and its semantic assertions.
                scenario.onActivity { it.window.addOnFrameMetricsAvailableListener(listener, Handler(frameThread.looper)); attached = true }
                shell("dumpsys gfxinfo "+context.packageName+" reset")
                val scrollStart = now()
                repeat(30) {
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
                    // Let each real D-pad event settle before sending the next one;
                    // otherwise the test clock can coalesce 30 inputs into only a few frames.
                    compose.waitForIdle()
                    instrumentation.waitForIdleSync()
                    Thread.sleep(75)
                }
                compose.waitForIdle()
                val scrollMs = now() - scrollStart
                // Drain the renderer callback queue before detaching the listener.
                Thread.sleep(300)
                val gfxDump = shell("dumpsys gfxinfo "+context.packageName+" framestats")
                File(requireNotNull(context.getExternalFilesDir(null)), "guide-perf-$label-gfxinfo.txt").writeText(gfxDump)
                scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener); attached = false }
                // Do not pass a benchmark that merely navigated the toolbar or stayed on the first row.
                val visibleNumbers = compose.onAllNodes(hasText("Perf Channel ", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes().flatMap { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty()
                            .mapNotNull { Regex("Perf Channel (\\d{6})").find(it.text)?.groupValues?.get(1)?.toInt() }
                    }
                assertTrue("D-pad did not scroll the guide: $visibleNumbers", visibleNumbers.any { it >= 12 })
                val callbacks = synchronized(frames) { frames.filter { it > 0 }.sorted() }
                val gfx = gfxFrames(gfxDump)
                val ns = if (gfx.size >= 10) gfx else callbacks
                val frameSource = if (gfx.size >= 10) "gfxinfo" else "FrameMetrics"
                android.util.Log.i("GuidePerf", "navigation verified firstRowsMs=$firstRowsMs firstVisibleMs=$firstVisibleMs guideVisibleMs=$guideVisibleMs catalogueReadyMs=$catalogueReadyMs groups=$groupTimes scrollMs=$scrollMs furthest=${visibleNumbers.maxOrNull()} gfxFrames=${gfx.size} frameCallbacks=${callbacks.size}")
                // Navigation and memory remain valid if the emulator renderer exposes
                // too few frames. Mark frame percentiles unavailable, never invent them.
                val frameStatus = if (ns.size >= 10) "measured" else "insufficient"
                fun percentile(p: Double): Any = if (frameStatus == "measured")
                    ns[(ceil(p * ns.size).toInt() - 1).coerceIn(ns.indices)] / 1_000_000.0
                    else JSONObject.NULL
                // Measure actual logo-only updates after scrolling, not just a cached helper's runtime.
                // An off-screen channel uses a local inert URL, so this measures
                // propagation through the production display and guide lists, not image download.
                val navMemory = peak.snapshot()
                val afterScroll = memory()
                val target = model.displayChannels.value.last()
                val targetIndex = model.displayChannels.value.lastIndex
                val guideIndex = model.uiState.value.allVisibleChannels.indexOfFirst { it.key == target.key }
                assertTrue(guideIndex >= 0)
                val logoUpdates = JSONArray()
                repeat(3) { iteration ->
                    val logo = "$base/unused-logo-$iteration.png"
                    val t = now()
                    runBlocking { prefs.setChannelLogo(target.key, logo) }
                    compose.waitUntil(60_000) {
                        val channel = model.displayChannels.value.getOrNull(targetIndex)
                        channel?.key == target.key && channel.logo == logo
                    }
                    val displayMs = now() - t
                    compose.waitUntil(60_000) {
                        val channel = model.uiState.value.allVisibleChannels.getOrNull(guideIndex)
                        channel?.key == target.key && channel.logo == logo
                    }
                    logoUpdates.put(JSONObject().put("displayMs", displayMs).put("guideMs", now() - t))
                }
                runBlocking { prefs.setChannelLogo(target.key, null) }
                compose.waitUntil(60_000) {
                    val channel = model.uiState.value.allVisibleChannels.getOrNull(guideIndex)
                    channel?.key == target.key && channel.logo == target.logo
                }
                compose.waitUntil(60_000) {
                    val channel = model.displayChannels.value.getOrNull(targetIndex)
                    channel?.key == target.key && channel.logo == target.logo
                }
                // The old v1 test clock could apply changes on a background snapshot
                // sender (observed in the baseline), corrupting the slot table. v2 uses
                // a queued StandardTestDispatcher. Drain pending UI work at teardown;
                // do not include this stabilization in the navigation/propagation timings.
                compose.waitForIdle()
                instrumentation.waitForIdleSync()
                report(label, JSONObject().put("firstRowsMs", firstRowsMs)
                    .put("logoUpdates", logoUpdates).put("navigationPeakMemory", navMemory).put("firstVisibleMs", firstVisibleMs)
                    .put("guideVisibleMs", guideVisibleMs).put("catalogueReadyObservedMs", catalogueReadyMs).put("groupSwitches", groupTimes)
                    .put("scroll", JSONObject().put("keys", 30).put("elapsedMs", scrollMs)
                        .put("frames", ns.size).put("frameStatus", frameStatus).put("frameSource", frameSource)
                        .put("gfxFrames", gfx.size).put("frameCallbacks", callbacks.size).put("droppedMetricCallbacks", dropped.get())
                        .put("p50Ms", percentile(.5)).put("p95Ms", percentile(.95)).put("p99Ms", percentile(.99))
                        .put("over16_67Ms", if (frameStatus == "measured") ns.count { it > 16_666_667L } else JSONObject.NULL))
                    .put("memoryBeforeScroll", before).put("memoryAfterScroll", afterScroll)
                    .put("furthestVisibleChannel", visibleNumbers.maxOrNull()).put("peakMemory", peak.snapshot()))
            }
        } finally {
            if (attached) instrumentation.runOnMainSync { window.get()?.removeOnFrameMetricsAvailableListener(listener) }
            frameThread.quitSafely()
            peak.close()
        }
    }
    /** Playback + guide + Home soak using a locally generated video, never a user stream. */
    @Test fun playbackGuideSoak() {
        requireFixture()
        val label = requireNotNull(args.getString("guidePerfLabel")).also { require(it.matches(Regex("[a-z0-9-]{1,32}"))) }
        runBlocking {
            withTimeout(60_000) { prefs.activeProfileReady.first { it } }
            assertEquals("$base/playlist.m3u", prefs.currentPlaylists().single().url)
            prefs.updateSettings { it.copy(showPreview = true, openFullscreenOnSelect = false,
                keepLiveOnHome = false, previewHomeChannels = false, rewindAlways = false,
                resumeLastInPreview = false, autoPlayLastChannel = false) }
        }
        val vm = AtomicReference<LiveTvViewModel?>()
        val navRef = AtomicReference<androidx.navigation.NavHostController?>()
        val route = AtomicReference("")
        val peak = PeakSampler()
        val sampleList = JSONArray()
        val start = now()
        val pressureEvents = Collections.synchronizedList(mutableListOf<String>())
        val pressureScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        val pressureJob = pressureScope.launch {
            com.nuvio.tv.livetv.data.MemoryPressure.events.collect { pressureEvents.add(it.name) }
        }
        val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        var completedCycles = 0
        val pressureTarget = "/data/local/tmp/nuvio-guide-pressure-target"
        var requestedMiB = 0
        fun requestPressure(amount: Int) {
            require(amount in 0..512)
            requestedMiB = amount
            val fd = instrumentation.uiAutomation.executeShellCommand(
                "printf '%s\\n' $amount > $pressureTarget && cat $pressureTarget")
            val confirmed = android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText().trim() }
            check(confirmed == amount.toString()) { "Guest pressure control was not written" }
        }
        fun sample(stage: String, extra: JSONObject = JSONObject()) {
            val info = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            sampleList.put(extra.put("stage", stage).put("elapsedMs", now() - start)
                .put("memory", memory()).put("systemAvailableKb", info.availMem / 1024)
                .put("systemThresholdKb", info.threshold / 1024).put("systemLow", info.lowMemory))
            // Persist before each transition so an LMK still leaves valid partial evidence.
            report(label, JSONObject().put("completedCycles", completedCycles)
                .put("samples", sampleList).put("peakMemory", peak.snapshot())
                .put("pressureEvents", JSONArray(synchronized(pressureEvents) { pressureEvents.toList() })))
        }
        // Feedback is based on the app's real ActivityManager readings, not the
        // newer policy under test. Keep the guest ABOVE its ordinary low-memory
        // threshold when possible. Both arms see the same independent workload.
        fun pressureWindow(stage: String) {
            var streak = 0
            var longest = 0
            repeat(38) {
                val info = android.app.ActivityManager.MemoryInfo().also(am::getMemoryInfo)
                val availableMiB = info.availMem / (1024 * 1024)
                val thresholdMiB = info.threshold / (1024 * 1024)
                if (availableMiB < thresholdMiB - 16) {
                    sample("$stage-released-below-floor", JSONObject().put("requestedMiB", requestedMiB))
                    requestPressure(0)
                    error("Guest crossed pressure floor; released bounded load")
                }
                val target = thresholdMiB + 20
                val delta = availableMiB - target
                val adjustment = when {
                    delta >= 12 -> minOf(32, (delta / 4).toInt() * 4)
                    delta <= -8 -> maxOf(-32, (delta / 4).toInt() * 4)
                    else -> 0
                }
                val next = (requestedMiB + adjustment).coerceIn(0, 512)
                if (next != requestedMiB) requestPressure(next)
                sample(stage, JSONObject().put("requestedMiB", requestedMiB))
                if (availableMiB <= thresholdMiB + 32) {
                    streak++
                    longest = maxOf(longest, streak)
                } else streak = 0
                if (longest >= 12) return
                Thread.sleep(1_000)
            }
            error("Did not observe 12 consecutive app-visible low-headroom samples: $stage longest=$longest")
        }
        try {
            ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        NuvioTheme {
                            val nav = rememberNavController()
                            NuvioNavHost(nav, startDestination = Screen.LiveTv.route)
                            val entry by nav.currentBackStackEntryAsState()
                            SideEffect {
                                navRef.set(nav)
                                route.set(entry?.destination?.route.orEmpty())
                            }
                            entry?.takeIf { it.destination.route == Screen.LiveTv.route }?.let { owner ->
                                val model = hiltViewModel<LiveTvViewModel>(owner)
                                SideEffect { vm.set(model) }
                            }
                        }
                    }
                }
                compose.waitUntil(180_000) {
                    route.get() == Screen.LiveTv.route && vm.get()?.let {
                        it.settingsLoaded.value && it.menuStyleLoaded.value &&
                            it.uiState.value.allVisibleChannels.size == count &&
                            it.uiState.value.groups.count { g -> g.title.startsWith("Perf Group ") } >= 3
                    } == true
                }
                val model = requireNotNull(vm.get())
                val groups = model.uiState.value.groups.filter { it.title.startsWith("Perf Group ") }.sortedBy { it.title }
                fun position(): Long {
                    var p = -1L
                    instrumentation.runOnMainSync { p = model.playback.player?.currentPosition ?: -1L }
                    return p
                }
                fun requireProgress(key: String) {
                    compose.waitUntil(90_000) {
                        model.playbackState.value.let { it.channelKey == key && it.isPlaying &&
                            it.hasRenderedVideoFrame && it.error == null && it.videoHeight > 0 }
                    }
                    val p = position()
                    assertTrue("Decoder position unavailable", p >= 0)
                    compose.waitUntil(20_000) { position() >= p + 2_000 }
                    assertTrue("Playback error: " + model.playbackState.value.error, model.playbackState.value.error == null)
                }
                sample("guide-ready")
                repeat(3) { cycle ->
                    val g = groups[cycle]
                    instrumentation.runOnMainSync { model.selectGroup(g.id) }
                    compose.waitUntil(60_000) {
                        model.uiState.value.selectedGroupId == g.id && model.uiState.value.channels.size == groupSize
                    }
                    val channel = model.uiState.value.channels.first()
                    val number = cycle * groupSize + 1
                    val name = "Perf Channel %06d".format(java.util.Locale.US, number)
                    compose.waitUntil(60_000) { compose.onAllNodes(hasText(name)).fetchSemanticsNodes().isNotEmpty() }
                    compose.onAllNodes(hasText(name))[0].assertIsDisplayed()
                    assertTrue("Fixture stream mismatch: " + channel.url, channel.url == "$base/never-play/$number.ts")
                    val tune = now()
                    instrumentation.runOnMainSync { model.previewGuideChannel(channel) }
                    requireProgress(channel.key)
                    sample("preview-$cycle", JSONObject().put("tuneAndAdvanceMs", now() - tune)
                        .put("videoHeight", model.playbackState.value.videoHeight))
                    instrumentation.runOnMainSync { com.nuvio.tv.livetv.ui.LiveTvFullscreen.request() }
                    compose.waitUntil(30_000) { com.nuvio.tv.livetv.ui.LiveTvFullscreen.active.value }
                    requireProgress(channel.key)
                    // Hold actual video playback for 15 seconds, then check continued progress.
                    val hold = position()
                    Thread.sleep(15_000)
                    requireProgress(channel.key)
                    assertTrue("Playback stalled in fullscreen", position() >= hold + 10_000)
                    sample("fullscreen-$cycle")
                    if (cycle == 0) {
                        val beforePressure = position()
                        try {
                            pressureWindow("fullscreen-pressure")
                            requireProgress(channel.key)
                            assertTrue("Video failed to advance through sustained pressure", position() >= beforePressure + 10_000)
                        } finally {
                            requestPressure(0)
                        }
                        sample("fullscreen-pressure-recovered")
                    }
                    repeat(3) {
                        if (com.nuvio.tv.livetv.ui.LiveTvFullscreen.active.value) {
                            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                            compose.waitForIdle()
                            Thread.sleep(300)
                        }
                    }
                    compose.waitUntil(30_000) { !com.nuvio.tv.livetv.ui.LiveTvFullscreen.active.value }
                    requireProgress(channel.key)
                    sample("guide-return-$cycle")
                    // Open the actual Home route and return. The configured no-background
                    // playback setting is identical in both arms.
                    instrumentation.runOnMainSync { requireNotNull(navRef.get()).navigate(Screen.Home.route) { launchSingleTop = true } }
                    compose.waitUntil(45_000) { route.get() == Screen.Home.route }
                    Thread.sleep(5_000)
                    sample("home-$cycle")
                    if (cycle == 2) {
                        try { pressureWindow("home-pressure") }
                        finally { requestPressure(0) }
                        sample("home-pressure-released")
                    }
                    instrumentation.runOnMainSync { requireNotNull(navRef.get()).popBackStack() }
                    compose.waitUntil(60_000) {
                        route.get() == Screen.LiveTv.route && model.uiState.value.allVisibleChannels.size == count
                    }
                    completedCycles++
                    sample("recovered-guide-$cycle")
                }
                instrumentation.runOnMainSync { model.playback.stop() }
                Thread.sleep(5_000)
                sample("stopped-recovered")
                assertEquals(3, completedCycles)
            }
        } finally {
            runCatching { requestPressure(0) }
            pressureJob.cancel()
            peak.close()
        }
    }
}
