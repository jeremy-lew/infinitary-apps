package com.getinfinitary.app

import android.app.Application
import android.content.Context
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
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

/** Diagnostic only (a tmp/ branch): random row moves, frame by frame, until one ends in "pending composition". */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class PendingPageProbe(private val seed: Int) {
    @get:Rule val compose = createComposeRule()

    data class Card(val id: String, val offer: Int)

    private class Body(context: Context) : View(context) {
        init { isFocusable = true; isFocusableInTouchMode = true }
    }

    private class Before { var ids: List<String> = emptyList(); var shown: String? = null }

    private val random = Random(seed)
    private val near = if (seed % 4 == 3) 0 else 1
    private val field = seed % 2 == 0
    private val bodies = mutableMapOf<String, View>()
    private var stage by mutableStateOf(List(3 + seed % 5) { Card("c$it", 0) })
    private var dark by mutableStateOf(false)
    private lateinit var pager: PagerState
    private lateinit var scope: CoroutineScope

    @Composable
    private fun Page(card: Card, shown: Boolean, keepsBody: Boolean) {
        val measuresAgain = remember { MeasuresAgain() }
        val inputMode = LocalInputModeManager.current
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).measuresAgain(measuresAgain)) {
                Text(if (shown) "${card.id} shown" else card.id, Modifier.padding(16.dp))
                if (!keepsBody) Box(Modifier.fillMaxWidth().height(320.dp))
                else key(listOf(card.offer, dark)) {
                    Box(Modifier.fillMaxWidth()) {
                        AndroidView(
                            factory = { Body(it).also { body -> bodies[card.id] = body } },
                            modifier = Modifier.fillMaxWidth().height(320.dp).padding(horizontal = 16.dp).focusLeavesPageOnPress(inputMode),
                            onRelease = { measuresAgain.now() },
                        )
                    }
                }
                if (field) BasicTextField("", {}, Modifier.fillMaxWidth().height(48.dp))
                Spacer(Modifier.height(900.dp))
            }
        }
    }

    @Composable
    private fun Row() {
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
            beyondViewportPageCount = near, modifier = Modifier.fillMaxSize().testTag("row"),
        ) { index ->
            val card = stage[index]
            key(card.id) { Page(card, shown = pager.currentPage == index, keepsBody = abs(pager.currentPage - index) <= near) }
        }
    }

    @Test
    fun probe() {
        val log = ArrayDeque<String>()
        fun say(word: String) { log.addLast(word); if (log.size > 26) log.removeFirst() }
        var made = 0
        var down = false
        var result = "stays open"
        fun frame() { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent { Row() }
            repeat(4) { frame() }
            repeat(90) { step ->
                repeat(1 + random.nextInt(3)) {
                    when (random.nextInt(14)) {
                        0, 1, 2 -> {
                            val id = stage.getOrNull(pager.currentPage)?.id
                            val body = bodies[id]
                            compose.runOnIdle { if (body?.isAttachedToWindow == true && body.requestFocus()) say("focus:$id") }
                        }
                        3, 4 -> if (!down) {
                            compose.onNodeWithTag("row").performTouchInput { down(Offset(width / 2f, height - 40f)) }; down = true; say("down")
                        }
                        5, 6, 7 -> if (down) {
                            val dx = random.nextInt(-420, 421).toFloat()
                            compose.onNodeWithTag("row").performTouchInput { moveBy(Offset(dx, 0f)) }; say("drag:${dx.toInt()}")
                        }
                        8 -> if (down) { compose.onNodeWithTag("row").performTouchInput { up() }; down = false; say("up") }
                        9 -> { val to = random.nextInt(stage.size); compose.runOnIdle { scope.launch { pager.animateScrollToPage(to) } }; say("turn:$to") }
                        10 -> {
                            val at = random.nextInt(stage.size)
                            val all = random.nextBoolean()
                            compose.runOnIdle { stage = stage.mapIndexed { i, card -> if (all || i == at) card.copy(offer = card.offer + 1) else card } }
                            say(if (all) "revise:all" else "revise:${stage[at].id}")
                        }
                        11 -> if (stage.size > 1) {
                            val at = if (random.nextBoolean()) pager.currentPage.coerceIn(0, stage.size - 1) else random.nextInt(stage.size)
                            say("leaves:${stage[at].id}"); compose.runOnIdle { stage = stage.filterIndexed { i, _ -> i != at } }
                        }
                        12 -> if (stage.size < 9) {
                            val at = random.nextInt(stage.size + 1); val card = Card("n${made++}", 0)
                            say("arrives:${card.id}@$at"); compose.runOnIdle { stage = stage.toMutableList().apply { add(at, card) } }
                        }
                        13 -> if (random.nextInt(3) == 0) { compose.runOnIdle { dark = !dark }; say("theme") }
                    }
                }
                val frames = if (random.nextInt(3) == 0) 1 + random.nextInt(12) else 1
                say("f$frames[p${pager.currentPage}/${stage.size}]")
                repeat(frames) { frame() }
            }
        } catch (e: Throwable) {
            val all = generateSequence(e) { it.cause }.toList()
            val pending = all.firstOrNull { "pending composition" in (it.message ?: "") }
            val told = pending ?: all.last()
            val frames = told.stackTrace.filter { "androidx" in it.className || "getinfinitary" in it.className }.take(70).joinToString(";") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            result = (if (pending != null) "CLOSES PENDING" else "CLOSES OTHER ${told.javaClass.simpleName}: ${told.message?.take(160)?.replace('\n', ' ')}") + "|" + frames
        }
        println("PROBE|seed$seed near$near field$field|${log.joinToString(" ")}|$result")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun seeds(): List<Array<Any>> = List(1200) { arrayOf<Any>(it) }
    }
}
