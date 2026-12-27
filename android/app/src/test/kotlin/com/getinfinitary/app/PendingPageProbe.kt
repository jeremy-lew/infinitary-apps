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
            /** Each frame can bring several changes at once, as one update from the computer does. */
            fun random(seed: Int): Plan {
                val random = Random(seed)
                fun change() = when (random.nextInt(10)) {
                    0 -> "revise:all"
                    1, 2 -> "revise:shown"
                    3 -> "revise:${random.nextInt(9)}"
                    4, 5 -> "leaves:${random.nextInt(9)}"
                    6 -> "leaves:shown"
                    7, 8 -> "arrives:${random.nextInt(9)}"
                    else -> "theme"
                }
                val frames = List(14) {
                    buildList {
                        when (random.nextInt(6)) { 0, 1 -> add("scroll:${random.nextInt(-700, 701)}"); 2 -> add("scroll:${random.nextInt(-1700, 1701)}"); 3 -> add("turn:${random.nextInt(9)}") }
                        if (random.nextInt(2) == 0) add("focus")
                        if (random.nextInt(2) == 0) repeat(1 + random.nextInt(4)) { add(change()) }
                        if (random.nextInt(4) > 0) add("prefetch:${1 + random.nextInt(4)}") else if (random.nextBoolean()) add("part:1")
                    }
                }
                return Plan(3 + random.nextInt(6), if (seed % 8 == 7) 0 else 1, seed % 2 == 0, seed % 5 != 4, frames)
            }
        }
    }

    private class Body(context: Context) : View(context) {
        init { isFocusable = true; isFocusableInTouchMode = true }
    }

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
        DisposableEffect(card.id) { live += card.id; onDispose { live -= card.id } }
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).measuresAgain(measuresAgain)) {
                Text(if (shown) "${card.id} shown" else card.id, Modifier.padding(16.dp))
                if (!keepsBody) Box(Modifier.fillMaxWidth().height(320.dp))
                else key(listOf(card.offer, dark)) {
                    Box(Modifier.fillMaxWidth()) {
                        AndroidView(
                            factory = { Body(it).also { body -> bodies[card.id] = body } },
                            modifier = Modifier.fillMaxWidth().height(320.dp).padding(horizontal = 16.dp)
                                .then(if (plan.guard) Modifier.focusLeavesPageOnPress(inputMode) else Modifier),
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
        pager = rememberPagerState { stage.size }
        scope = rememberCoroutineScope()
        val stage = stage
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
            return at to (if (pending != null) "CLOSES PENDING" else "CLOSES OTHER ${last.javaClass.simpleName}: ${last.message?.take(160)?.replace('\n', ' ')}") + "|" + told + "|" + frames
        }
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
        if (run < EXPLORE) {
            val found = get("found")?.toInt() ?: 0
            if (found >= 25 || now() - start > 12 * 60_000L) return
            plan = Plan.random(run)
            val (at, result) = play(tell = false)
            if (result.startsWith("CLOSES OTHER")) {
                val kind = result.substringBefore("|")
                if (get(kind) == null) { put(kind, 1); say("PROBE|other|${plan.copy(frames = plan.frames.take(at + 1)).text()}|$result") }
            }
            say("PROBE|explore$run near${plan.near} field${plan.field} guard${plan.guard}|$touch at$at|$result")
            if (result.startsWith("CLOSES PENDING")) {
                put("found", found + 1)
                val short = plan.copy(frames = plan.frames.take(at + 1))
                if ((get("plan")?.let { Plan.of(it).size } ?: 9999) > short.size) { put("plan", short.text()); put("chunk", short.size / 2); put("from", 0) }
            }
            return
        }
        val best = Plan.of(get("plan") ?: return)
        if (now() - start > 20 * 60_000L && get("chunk") != "0") put("chunk", 0)
        var chunk = get("chunk").toInt()
        var from = get("from").toInt()
        if (chunk == 0) {
            if (get("told") != null) return
            put("told", "yes")
            plan = best
            say("PROBE|smallest near${plan.near} field${plan.field} guard${plan.guard}|${plan.text()}|${play(tell = true).second}")
            return
        }
        plan = best.without(from, chunk)
        val (at, result) = play(tell = false)
        if (result.startsWith("CLOSES PENDING")) {
            put("plan", plan.copy(frames = plan.frames.take(at + 1)).text())
            say("PROBE|shrink$run|${plan.text()}|$result")
        } else from += chunk
        if (from >= Plan.of(get("plan")).size) { chunk /= 2; from = 0 }
        put("chunk", chunk); put("from", from)
    }

    companion object {
        private const val EXPLORE = 6000

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun runs(): List<Array<Any>> = List(EXPLORE + 500) { arrayOf<Any>(it) }
    }
}
