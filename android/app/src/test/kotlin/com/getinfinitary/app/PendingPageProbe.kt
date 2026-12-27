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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config

/** Diagnostic only (a tmp/ branch): which moves of a card row end in "pending composition has not been applied". */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class PendingPageProbe(private val name: String, private val plan: Plan) {
    data class Plan(val cards: Int, val start: Int, val near: Int, val focused: Boolean, val field: Boolean, val how: String, val moves: List<Int>)

    @get:Rule val compose = createComposeRule()

    class Card(val id: String) {
        var offer by mutableIntStateOf(0)
        var body: View? = null
    }

    private class Body(context: Context) : View(context) {
        init { isFocusable = true; isFocusableInTouchMode = true }
    }

    @Composable
    private fun Page(card: Card, shown: Boolean, keepsBody: Boolean) {
        val measuresAgain = remember { MeasuresAgain() }
        val inputMode = LocalInputModeManager.current
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).measuresAgain(measuresAgain)) {
                Text(if (shown) "${card.id} shown" else card.id, Modifier.padding(16.dp))
                if (!keepsBody) Box(Modifier.fillMaxWidth().height(320.dp))
                else key(card.offer) {
                    Box(Modifier.fillMaxWidth()) {
                        AndroidView(
                            factory = { Body(it).also { body -> card.body = body } },
                            modifier = Modifier.fillMaxWidth().height(320.dp).padding(horizontal = 16.dp).focusLeavesPageOnPress(inputMode),
                            onRelease = { measuresAgain.now() },
                        )
                    }
                }
                if (plan.field) BasicTextField("", {}, Modifier.fillMaxWidth().height(48.dp))
                Spacer(Modifier.height(900.dp))
            }
        }
    }

    @Test
    fun probe() {
        val log = StringBuilder()
        var result = "stays open"
        try {
            val stage = mutableStateListOf<Card>().apply { repeat(plan.cards) { add(Card("card-$it")) } }
            val pager = PagerState(currentPage = plan.start) { stage.size }
            lateinit var scope: CoroutineScope
            compose.setContent {
                scope = rememberCoroutineScope()
                HorizontalPager(
                    state = pager, key = { stage[it].id }, contentPadding = PaddingValues(horizontal = 16.dp), pageSpacing = 8.dp,
                    beyondViewportPageCount = plan.near, modifier = Modifier.fillMaxSize().testTag("row"),
                ) { index ->
                    val card = stage[index]
                    key(card.id) { Page(card, shown = pager.currentPage == index, keepsBody = abs(pager.currentPage - index) <= plan.near) }
                }
            }
            compose.waitForIdle()
            val card = stage[plan.start]
            if (plan.focused) compose.runOnIdle { check(card.body!!.requestFocus()) { "no focus" } }
            compose.waitForIdle()
            for (move in plan.moves) {
                val to = (pager.currentPage + move).coerceIn(0, stage.size - 1)
                log.append(" ${pager.currentPage}>$to")
                when (plan.how) {
                    "swipe" -> compose.onNodeWithTag("row").performTouchInput { if (move > 0) swipeLeft() else swipeRight() }
                    "turn" -> compose.runOnIdle { scope.launch { pager.animateScrollToPage(to) } }
                    "jump" -> compose.runOnIdle { scope.launch { pager.scrollToPage(to) } }
                    "swipe-revised" -> {
                        compose.onNodeWithTag("row").performTouchInput { if (move > 0) swipeLeft() else swipeRight() }
                        compose.runOnIdle { stage.forEach { it.offer += 1 } }
                    }
                    "revised" -> compose.runOnIdle { stage.forEach { it.offer += 1 } }
                    "revised-turn" -> compose.runOnIdle { scope.launch { pager.animateScrollToPage(to) }; stage.forEach { it.offer += 1 } }
                    "leaves" -> compose.runOnIdle { stage.removeAt(pager.currentPage) }
                }
                compose.waitForIdle()
            }
            log.append(" at ${pager.currentPage}, focus ${card.body?.isFocused}")
        } catch (e: Throwable) {
            result = generateSequence(e) { it.cause }.last().let { "${it.javaClass.simpleName}: ${it.message?.take(220)}" }
            if ("pending composition" in result) result = "CLOSES PENDING | " + e.stackTraceToString().lines().filter { "at androidx" in it || "at android" in it }.take(90).joinToString(" ; ") { it.trim().removePrefix("at ").substringBefore("(") + "(" + it.substringAfter("(") }
            else result = "CLOSES OTHER $result"
        }
        println("PROBE|$name|$log|$result")
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun plans(): List<Array<Any>> = buildList {
            fun plan(p: Plan) { add(arrayOf("n${p.cards}s${p.start}b${p.near}${if (p.focused) "F" else "-"}${if (p.field) "T" else "-"}-${p.how}-${p.moves.joinToString("")}", p)) }
            for (near in listOf(1, 0)) for (field in listOf(false, true)) for (cards in listOf(3, 4, 5, 6)) for (start in listOf(0, cards / 2, cards - 1)) {
                for (how in listOf("swipe", "turn")) {
                    val step = if (start == cards - 1) -1 else 1
                    plan(Plan(cards, start, near, true, field, how, List(3) { step }))
                    if (!field) plan(Plan(cards, start, near, false, field, how, List(3) { step }))
                    if (!field) plan(Plan(cards, start, near, true, field, how, listOf(step, step, -step, -step)))
                }
                if (!field) {
                    val far = if (start == cards - 1) -(cards - 1) else cards - 1
                    for (how in listOf("turn", "jump")) plan(Plan(cards, start, near, true, field, how, listOf(far)))
                    for (how in listOf("revised", "leaves", "revised-turn", "swipe-revised")) plan(Plan(cards, start, near, true, field, how, List(2) { if (start == cards - 1) -1 else 1 }))
                }
            }
        }
    }
}
