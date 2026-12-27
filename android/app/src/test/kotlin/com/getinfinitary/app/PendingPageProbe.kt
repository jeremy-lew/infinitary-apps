package com.getinfinitary.app

import android.app.Application
import android.content.Context
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.layout.PrefetchRequest
import androidx.compose.foundation.lazy.layout.PrefetchRequestScope
import androidx.compose.foundation.lazy.layout.PrefetchScheduler
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild

/**
 * Diagnostic only (a tmp/ branch): random row moves with the pager's prefetching on, as on a phone, until one ends in
 * "pending composition"; the later runs then drop moves from it one by one while it still ends that way.
 */
@OptIn(ExperimentalFoundationApi::class)
@Suppress("DEPRECATION")
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class PendingPageProbe(private val run: Int) {
    @get:Rule val compose = createComposeRule()

    data class Card(val id: String, val offer: Int)

    /** cards | near | field | guard, then one list of moves a frame. */
    data class Plan(val cards: Int, val near: Int, val field: Boolean, val guard: Boolean, val frames: List<List<String>>) {
        fun text() = "$cards,$near,$field,$guard/" + frames.joinToString("/") { it.joinToString(" ") }
        fun without(from: Int, count: Int): Plan {
            var at = 0
            return copy(frames = frames.map { frame -> frame.filter { val i = at++; i < from || i >= from + count } })
        }
        val size get() = frames.sumOf { it.size }
        companion object {
            fun of(text: String): Plan {
                val parts = text.split("/")
                val (cards, near, field, guard) = parts[0].split(",")
                return Plan(cards.toInt(), near.toInt(), field.toBoolean(), guard.toBoolean(), parts.drop(1).map { frame -> frame.split(" ").filter { it.isNotEmpty() } })
            }
            /** still: the row stands on one card and only updates arrive. single: one change a frame. many: several a frame. */
            fun random(seed: Int): Plan {
                val random = Random(seed)
                val style = seed % 3
                val cards = 2 + random.nextInt(7)
                fun change() = when (random.nextInt(10)) {
                    0 -> "revise:all"
                    1, 2, 3 -> "revise:shown"
                    4 -> "revise:${random.nextInt(9)}"
                    5, 6 -> "leaves:${random.nextInt(9)}"
                    7 -> "leaves:shown"
                    8 -> "arrives:${random.nextInt(9)}"
                    else -> if (random.nextInt(3) == 0) "theme" else "arrives:${random.nextInt(9)}"
                }
                val frames = List(16) { at ->
                    buildList {
                        if (style == 0) { if (at == 0) add("jump:${random.nextInt(cards)}") }
                        else when (random.nextInt(6)) { 0, 1 -> add("scroll:${random.nextInt(-700, 701)}"); 2 -> add("scroll:${random.nextInt(-1700, 1701)}"); 3 -> add("turn:${random.nextInt(9)}") }
                        if (at > 0 && random.nextInt(2) == 0) add("focus")
                        if (at > 0 && random.nextInt(2) == 0) repeat(if (style == 1) 1 else 1 + random.nextInt(4)) { add(change()) }
                        if (random.nextInt(4) > 0) add("prefetch:${1 + random.nextInt(4)}") else if (random.nextBoolean()) add("part:1")
                    }
                }
                return Plan(cards, if (seed % 16 == 15) 0 else 1, seed % 2 == 0, true, frames)
            }
        }
        private val changes = setOf("revise", "leaves", "arrives", "theme")
        /** What a plan shows by closing: the same way Play's trace did, with no movement, with one change at a time. */
        fun kinds(result: String): List<String> {
            if (!result.startsWith("CLOSES")) return emptyList()
            if (!result.startsWith("CLOSES PENDING")) return listOf("other")
            val still = frames.all { frame -> frame.none { it.startsWith("scroll") || it.startsWith("turn") } }
            val single = frames.all { frame -> frame.count { it.substringBefore(":") in changes } <= 1 }
            return listOfNotNull("any", "around".takeIf { "keepAroundItems" in result }, "still".takeIf { still }, "single".takeIf { single }, "stillsingle".takeIf { still && single })
        }
    }

    private inner class Body(context: Context) : View(context) {
        var name = ""
        init { isFocusable = true; isFocusableInTouchMode = true }
        override fun onFocusChanged(gain: Boolean, direction: Int, from: android.graphics.Rect?) { super.onFocusChanged(gain, direction, from); trace += " $name:focus=$gain" }
        override fun onDetachedFromWindow() { trace += " $name:off"; super.onDetachedFromWindow() }
    }
    private var trace = ""

    private class Before { var ids: List<String> = emptyList(); var shown: String? = null }

    private class Later : PrefetchScheduler {
        val waiting = ArrayDeque<PrefetchRequest>()
        override fun schedulePrefetch(prefetchRequest: PrefetchRequest) { waiting.addLast(prefetchRequest) }
        fun run(count: Int, nanos: Long) {
            val scope = object : PrefetchRequestScope { override fun availableTimeNanos() = nanos }
            repeat(count) {
                val request = waiting.firstOrNull() ?: return
                if (!with(request) { scope.execute() }) waiting.remove(request)
            }
        }
    }

    private lateinit var plan: Plan
    private val later = Later()
    private val bodies = mutableMapOf<String, View>()
    private val live = sortedSetOf<String>()
    private var stage by mutableStateOf(emptyList<Card>())
    private var dark by mutableStateOf(false)
    private lateinit var pager: PagerState
    private lateinit var scope: CoroutineScope
    private var touch = ""

    @Composable
    private fun Page(card: Card, shown: Boolean, keepsBody: Boolean) {
        val measuresAgain = remember { MeasuresAgain() }
        val inputMode = LocalInputModeManager.current
        touch = "${inputMode.inputMode}"
        trace += " ${card.id}(shown=$shown,body=$keepsBody)"
        DisposableEffect(card.id) { live += card.id; onDispose { live -= card.id } }
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).measuresAgain(measuresAgain)) {
                Text(if (shown) "${card.id} shown" else card.id, Modifier.padding(16.dp))
                if (!keepsBody) Box(Modifier.fillMaxWidth().height(320.dp))
                else key(listOf(card.offer, dark)) {
                    Box(Modifier.fillMaxWidth()) {
                        if (plan.guard) AndroidView(
                            factory = { Body(it).also { body -> body.name = card.id; bodies[card.id] = body } },
                            modifier = Modifier.fillMaxWidth().height(320.dp).padding(horizontal = 16.dp).focusLeavesPageOnPress(inputMode),
                            onRelease = { measuresAgain.now() },
                        ) else PressPage(
                            Modifier.fillMaxWidth().height(320.dp).padding(horizontal = 16.dp),
                            factory = { Body(it).also { body -> body.name = card.id; bodies[card.id] = body } }, update = {},
                            onRelease = { measuresAgain.now() },
                        )
                    }
                }
                if (plan.field) BasicTextField("", {}, Modifier.fillMaxWidth().height(48.dp))
                Spacer(Modifier.height(900.dp))
            }
        }
    }

    @Composable
    private fun Row() {
        val view = LocalView.current
        remember(view) { view.setTag(androidx.compose.foundation.R.id.compose_prefetch_scheduler, later); view }
        val stage = stage
        pager = rememberPagerState { stage.size }
        scope = rememberCoroutineScope()
        val ids = stage.map { it.id }
        val before = remember { Before() }
        before.shown?.takeIf { it !in ids }?.let { left ->
            val index = before.ids.indexOf(left).coerceAtMost(ids.size - 1)
            if (index >= 0 && index != pager.currentPage) pager.requestScrollToPage(index)
        }
        SideEffect { before.ids = ids; before.shown = stage.getOrNull(pager.currentPage)?.id }
        HorizontalPager(
            state = pager, key = { stage[it].id }, contentPadding = PaddingValues(horizontal = 16.dp), pageSpacing = 8.dp,
            beyondViewportPageCount = plan.near, modifier = Modifier.fillMaxSize().testTag("row"),
        ) { index ->
            val card = stage[index]
            key(card.id) { Page(card, shown = pager.currentPage == index, keepsBody = abs(pager.currentPage - index) <= plan.near) }
        }
    }

    private var made = 0

    /** Kept outside the test's own output, which a halted worker loses. */
    private fun say(line: String) { println(line); java.io.File("/tmp/probe-lines.txt").appendText(line.replace('\n', ' ') + "\n") }

    private fun now() = java.time.Instant.now().toEpochMilli()

    private fun move(word: String) {
        val (name, value) = "$word:".split(":")
        when (name) {
            "focus" -> compose.runOnIdle { bodies[stage.getOrNull(pager.currentPage)?.id]?.takeIf { it.isAttachedToWindow }?.requestFocus() }
            "revise" -> compose.runOnUiThread { stage = stage.mapIndexed { i, card -> if (value == "all" || i == (if (value == "shown") pager.currentPage else value.toInt() % stage.size)) card.copy(offer = card.offer + 1) else card } }
            "leaves" -> compose.runOnUiThread {
                val at = if (value == "shown") pager.currentPage else value.toInt() % stage.size
                if (stage.size > 1) stage = stage.filterIndexed { i, _ -> i != at }
            }
            "arrives" -> compose.runOnUiThread { if (stage.size < 10) stage = stage.toMutableList().apply { add(value.toInt() % (size + 1), Card("n${made++}", 0)) } }
            "theme" -> compose.runOnUiThread { dark = !dark }
            "turn" -> compose.runOnIdle { val to = value.toInt() % stage.size; scope.launch { pager.animateScrollToPage(to) } }
            "scroll" -> compose.runOnIdle { scope.launch { withFrameNanos { pager.dispatchRawDelta(value.toFloat()) } } }
            "jump" -> compose.runOnIdle { scope.launch { pager.scrollToPage(value.toInt() % stage.size) } }
            "prefetch" -> compose.runOnIdle { later.run(value.toInt(), 1_000_000_000L) }
            "part" -> compose.runOnIdle { later.run(1, 1L) }
        }
    }

    private fun frame() { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }

    /** The frame it closed in, or -1. */
    private fun play(tell: Boolean): Pair<Int, String> {
        var at = 0
        val told = StringBuilder()
        try {
            ShadowBuild.setFingerprint("a-phone")
            stage = List(plan.cards) { Card("c$it", 0) }
            compose.mainClock.autoAdvance = false
            compose.setContent { Row() }
            repeat(4) { frame() }
            plan.frames.forEachIndexed { index, moves ->
                at = index
                trace += " |f$index ${moves.joinToString(" ")}:"
                moves.filter { !it.startsWith("prefetch") && !it.startsWith("part") }.forEach(::move)
                frame()
                moves.filter { it.startsWith("prefetch") || it.startsWith("part") }.forEach(::move)
                if (tell && moves.isNotEmpty()) compose.runOnIdle {
                    told.append(" f$index[${moves.joinToString(" ")} -> page ${pager.currentPage}${"%+.2f".format(pager.currentPageOffsetFraction)} of ${stage.joinToString(",") { it.id }}; visible ${pager.layoutInfo.visiblePagesInfo.joinToString(",") { "${it.key}" }}; live ${live.joinToString(",")}; focus ${bodies.filterValues { it.isFocused }.keys}; waiting ${later.waiting.size}]")
                }
            }
        } catch (e: Throwable) {
            val all = generateSequence(e) { it.cause }.toList()
            val pending = all.firstOrNull { "pending composition" in (it.message ?: "") }
            val last = pending ?: all.last()
            val frames = last.stackTrace.filter { "androidx" in it.className || "getinfinitary" in it.className || "android.view" in it.className }.take(90).joinToString(";") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            if (tell) say("PROBE|trace|${plan.text()}|$trace")
            return at to (if (pending != null) "CLOSES PENDING" else "CLOSES OTHER ${last.javaClass.simpleName}: ${last.message?.take(160)?.replace('\n', ' ')}") + "|" + told + "|" + frames
        }
        if (tell) say("PROBE|trace|${plan.text()}|$trace")
        return -1 to "stays open|$told|"
    }

    /** Says where a run that never ends is stuck, and ends the worker so the job still reports. */
    private val watch = Thread {
        try { Thread.sleep(90_000) } catch (_: InterruptedException) { return@Thread }
        val stuck = Thread.getAllStackTraces().entries.filter { (thread, _) -> "Main" in thread.name || "main" in thread.name }
        say("PROBE|stuck$run|${if (::plan.isInitialized) plan.text() else ""}|" + stuck.joinToString(" ## ") { (thread, trace) -> thread.name + ": " + trace.take(60).joinToString(";") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } })
        Runtime.getRuntime().halt(3)
    }.apply { isDaemon = true }

    @Test
    fun probe() {
        watch.start()
        try { look() } finally { watch.interrupt() }
    }

    private fun look() {
        val start = System.getProperty("probe.start")?.toLong() ?: now().also { System.setProperty("probe.start", "$it") }
        fun get(name: String) = System.getProperty("probe.$name")
        fun put(name: String, value: Any) { System.setProperty("probe.$name", "$value") }
        if (run < TOLD.size * 2) {
            plan = Plan.of(TOLD[run / 2]).copy(guard = run % 2 == 0)
            say("PROBE|smallest told${run / 2} ${if (plan.guard) "today" else "fixed"}|${plan.text()}|${play(tell = true).second}")
            return
        }
        if (run < EXPLORE) {
            if (now() - start > 14 * 60_000L) return
            plan = Plan.random(run).copy(guard = false)
            val (at, result) = play(tell = false)
            val short = if (at < 0) plan else plan.copy(frames = plan.frames.take(at + 1))
            val kinds = short.kinds(result)
            say("PROBE|explore$run style${run % 3} near${plan.near}|${kinds.joinToString("+")}|${result.substringBefore("|")}|${if (kinds.isEmpty()) "" else short.text()}")
            kinds.forEach { kind -> if ((get("plan.$kind")?.let { Plan.of(it).size } ?: 9999) > short.size) { put("plan.$kind", short.text()); put("chunk.$kind", (short.size + 1) / 2); put("from.$kind", 0) } }
            return
        }
        // Each kind takes its turn at being cut down, so one slow kind holds up no other.
        val kind = KINDS[run % KINDS.size]
        val best = Plan.of(get("plan.$kind") ?: return)
        if (now() - start > 20 * 60_000L && get("chunk.$kind") != "0") put("chunk.$kind", 0)
        var chunk = get("chunk.$kind").toInt()
        var from = get("from.$kind").toInt()
        if (chunk == 0) {
            if (get("told.$kind") != null) return
            put("told.$kind", "yes")
            plan = best
            say("PROBE|smallest $kind|${plan.text()}|${play(tell = true).second}")
            return
        }
        plan = best.without(from, chunk)
        val (at, result) = play(tell = false)
        val short = if (at < 0) plan else plan.copy(frames = plan.frames.take(at + 1))
        if (kind in short.kinds(result)) put("plan.$kind", short.text()) else from += chunk
        if (from >= Plan.of(get("plan.$kind")).size) { chunk /= 2; from = 0 }
        put("chunk.$kind", chunk); put("from.$kind", from)
    }

    companion object {
        private const val EXPLORE = 6000
        private val TOLD = listOf(
            "8,1,true,true/jump:7/focus leaves:8/",
            "8,1,true,true/jump:7//focus//leaves:0////",
            "8,1,true,true/scroll:1418 prefetch:4/turn:6 focus revise:shown/",
            "8,1,true,true/jump:3//focus//scroll:400/scroll:500/scroll:500/scroll:500//",
            "8,1,true,true/jump:3//focus//leaves:shown////",
            "8,1,true,true/jump:3//focus//revise:shown leaves:4////",
            "4,1,false,true/turn:3/focus revise:shown leaves:2/",
            "6,1,false,true//focus theme/",
        )
        private val KINDS = listOf("any", "around", "still", "single", "stillsingle", "other")

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun runs(): List<Array<Any>> = List(EXPLORE + 900) { arrayOf<Any>(it) }
    }
}
