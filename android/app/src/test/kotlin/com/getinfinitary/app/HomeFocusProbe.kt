package com.getinfinitary.app

import android.app.ActivityManager
import android.app.Application
import android.graphics.Rect
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.layout.PrefetchRequest
import androidx.compose.foundation.lazy.layout.PrefetchRequestScope
import androidx.compose.foundation.lazy.layout.PrefetchScheduler
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.webkit.JavaScriptExecutionException
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import com.getinfinitary.kit.PhoneCard
import com.getinfinitary.kit.PhoneSession
import com.getinfinitary.kit.StandInComputer
import com.getinfinitary.kit.list
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowWebView
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Diagnostic only (a tmp/ branch): the app's own Home, its real cards, row, bodies and session, while a card whose page
 * holds focus leaves, is revised or is turned away from. Chromium alone is stood in for.
 */
@OptIn(ExperimentalFoundationApi::class)
@Suppress("DEPRECATION")
abstract class HomeFocusProbe(private val run: Int) : PhoneScreenFixture() {
    @Implements(WebView::class)
    class Page : ShadowWebView() {
        @RealObject private lateinit var view: WebView
        var listener: WebViewCompat.WebMessageListener? = null

        // WebView hands its measuring, its place and a focus request to Chromium, which hands each back to View; no
        // Chromium stands here to do so.
        @Implementation(methodName = "onMeasure")
        fun measures(width: Int, height: Int) {
            Shadow.directlyOn<Unit, View>(view, View::class.java, "setMeasuredDimension", int(View.MeasureSpec.getSize(width)), int(View.MeasureSpec.getSize(height)))
        }

        @Implementation(methodName = "setFrame")
        fun placed(left: Int, top: Int, right: Int, bottom: Int): Boolean =
            Shadow.directlyOn<Boolean, View>(view, View::class.java, "setFrame", int(left), int(top), int(right), int(bottom))

        @Implementation(methodName = "requestFocus")
        fun takesFocus(direction: Int, from: Rect?): Boolean = Shadow.directlyOn<Boolean, View>(
            view, View::class.java, "requestFocus", int(direction), ClassParameter.from(Rect::class.java, from),
        )

        private fun int(value: Int) = ClassParameter.from(Int::class.javaPrimitiveType, value)
    }

    @Implements(WebViewCompat::class)
    class Messages {
        companion object {
            @Implementation @JvmStatic
            fun addWebMessageListener(view: WebView, name: String, origins: Set<String>, listener: WebViewCompat.WebMessageListener) {
                Shadow.extract<Page>(view).listener = listener
            }
            @Implementation @JvmStatic fun removeWebMessageListener(view: WebView, name: String) = Unit
        }
    }

    @Implements(WebViewFeature::class)
    class Features {
        companion object {
            @Implementation @JvmStatic fun isFeatureSupported(feature: String): Boolean = feature == WebViewFeature.WEB_MESSAGE_LISTENER
        }
    }

    private object NoReply : JavaScriptReplyProxy() {
        override fun postMessage(message: String) = Unit
        override fun postMessage(arrayBuffer: ByteArray) = Unit
        override fun executeJavaScript(script: String, answer: WebViewOutcomeReceiver<String, JavaScriptExecutionException>?) = Unit
    }

    private var row = ""
    private var style = ""

    /** Outermost, so what the test's own end throws is told too. */
    @get:Rule(order = -1) val told = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                try { base.evaluate() } catch (e: Throwable) { say("PROBE|row|$style|TEARDOWN ${named(e)}|$row|${stack(e)}") }
            }
        }
    }

    private class Later : PrefetchScheduler {
        val waiting = ArrayDeque<PrefetchRequest>()
        override fun schedulePrefetch(prefetchRequest: PrefetchRequest) { waiting.addLast(prefetchRequest) }
        fun run(count: Int) {
            val scope = object : PrefetchRequestScope { override fun availableTimeNanos() = 1_000_000_000L }
            repeat(count) {
                val request = waiting.firstOrNull() ?: return
                if (!with(request) { scope.execute() }) waiting.remove(request)
            }
        }
    }

    private val window get() = (compose as AndroidComposeTestRule<*, *>).activity.window.decorView
    private val chart = StandInComputer.home.list[0]
    private var seq = 0
    private var stage = listOf<JsonObject>()
    private var made = 0
    private val later = Later()
    private val drawn = mutableSetOf<CardBody>()
    private lateinit var computer: StandInComputer
    private lateinit var session: PhoneSession

    private fun card(id: String, unread: Boolean) = JsonObject(chart.jsonObject + mapOf(
        "id" to JsonPrimitive(id), "title" to JsonPrimitive("Chart $id"), "lifecycleId" to JsonPrimitive("life-$id"),
        "offerId" to JsonPrimitive("offer-$id-0"), "currentUpdateId" to JsonPrimitive("update-$id-0"), "currentUpdateSeen" to JsonPrimitive(!unread),
    ))

    private fun JsonObject.id() = (getValue("id") as JsonPrimitive).content
    private fun JsonObject.revised() = JsonObject(this + mapOf("offerId" to JsonPrimitive("offer-${id()}-${++made}"), "body" to JsonPrimitive("<p>The chart changed $made times.</p>")))

    private fun views(view: View = window): List<View> = listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
    private fun bodies() = views().filterIsInstance<CardBody>()
    private fun idOf(body: CardBody) = (CardBody::class.java.getDeclaredField("card").apply { isAccessible = true }.get(body) as PhoneCard).id
    private fun shown() = bodies().firstOrNull { it.front }

    private fun frame() {
        touched()
        ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        for (body in bodies()) if (drawn.add(body)) { body.isFocusable = true; body.isFocusableInTouchMode = true; Shadow.extract<Page>(body).listener!!.onPostMessage(
            body, WebMessageCompat("""{"id":1,"message":{"type":"drawn","height":900}}"""), Uri.parse(CardBody.ORIGIN), true, NoReply,
        ) }
    }

    /** A finger's touch puts the window in touch mode; a window Robolectric builds is not. */
    private fun touched() = compose.runOnUiThread {
        val info = View::class.java.getDeclaredField("mAttachInfo").apply { isAccessible = true }.get(window)
        val mode = info.javaClass.getDeclaredField("mInTouchMode").apply { isAccessible = true }
        if (!mode.getBoolean(info)) {
            mode.setBoolean(info, true)
            android.view.ViewTreeObserver::class.java.getDeclaredMethod("dispatchOnTouchModeChanged", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(window.viewTreeObserver, true)
        }
    }

    private fun push() = computer.frame("t" to "push", "seq" to ++seq, "channel" to "inf:cards", "payload" to JsonArray(stage))

    private fun at(value: String): Int = if (value == "all") -1 else if (value == "shown") stage.indexOfFirst { it.id() == shown()?.let(::idOf) } else value.toInt() % stage.size

    private fun chord(code: Int, alt: Boolean = false) = press(window, code, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_SHIFT_ON or
        KeyEvent.META_SHIFT_LEFT_ON or if (alt) KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON else 0)

    private var took = false

    private fun move(word: String) {
        val (name, value) = "$word:".split(":")
        when (name) {
            "focus" -> {
                touched()
                val lines = mutableListOf<String>()
                compose.runOnUiThread {
                    val body = shown() ?: return@runOnUiThread
                    fun asks(name: String, vararg args: Any?) = runCatching {
                        View::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(body, *args)
                    }.getOrElse { "threw ${it.cause ?: it}" }
                    val listener = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { old, new ->
                        lines += "moved ${old?.javaClass?.simpleName}>${new?.javaClass?.simpleName} by " + Throwable().stackTrace.drop(1).take(45).joinToString(";") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    }
                    window.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
                    lines += "size ${body.width}x${body.height} visible ${body.visibility} shown ${body.isShown} enabled ${body.isEnabled} focusable ${body.isFocusable}/${body.isFocusableInTouchMode} touch ${body.isInTouchMode} attached ${body.isAttachedToWindow} can ${asks("canTakeFocus")} blocked ${asks("hasAncestorThatBlocksDescendantFocus")} valid ${asks("isLayoutValid")} windowFocus ${body.hasWindowFocus()}"
                    lines += "asked ${runCatching { body.requestFocus() }.getOrElse { "threw $it" }} focused ${body.isFocused}"
                    lines += "asked view ${asks("requestFocusNoSearch", View.FOCUS_DOWN, null)} focused ${body.isFocused}"
                    window.viewTreeObserver.removeOnGlobalFocusChangeListener(listener)
                }
                if (shown()?.isFocused != true) {
                    lines += "tapped ${runCatching { compose.onNodeWithTag("card-row").performTouchInput { down(center); up() } }.exceptionOrNull()} focused ${shown()?.isFocused}"
                }
                took = took || shown()?.isFocused == true
                say("PROBE|focus|$row|" + lines.joinToString(" ## "))
            }
            "next" -> chord(KeyEvent.KEYCODE_RIGHT_BRACKET)
            "back" -> chord(KeyEvent.KEYCODE_LEFT_BRACKET)
            "new" -> chord(KeyEvent.KEYCODE_RIGHT_BRACKET, alt = true)
            "down" -> compose.onNodeWithTag("card-row").performTouchInput { down(center) }
            "by" -> compose.onNodeWithTag("card-row").performTouchInput { moveBy(Offset(value.toFloat(), 0f)) }
            "up" -> compose.onNodeWithTag("card-row").performTouchInput { up() }
            "prefetch" -> compose.runOnUiThread { later.run(value.toInt()) }
            "leaves" -> { val i = at(value); if (stage.size > 1 && i >= 0) stage = stage.filterIndexed { n, _ -> n != i } }
            "revise" -> { val i = at(value); stage = stage.mapIndexed { n, card -> if (n == i || value == "all") card.revised() else card } }
            "arrives" -> stage = stage.toMutableList().apply { add(value.toInt() % (size + 1), card("n${made++}", unread = true)) }
        }
    }

    private fun named(e: Throwable): String {
        val all = generateSequence(e) { it.cause }.toList()
        val last = all.firstOrNull { "pending composition" in (it.message ?: "") } ?: all.last()
        return "${last.javaClass.simpleName}: ${last.message?.take(110)?.replace('\n', ' ')?.replace('|', '/')}"
    }

    private fun stack(e: Throwable): String {
        val all = generateSequence(e) { it.cause }.toList()
        val last = all.firstOrNull { "pending composition" in (it.message ?: "") } ?: all.last()
        return last.stackTrace.take(95).joinToString(";") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    }

    private fun say(line: String) { println(line); java.io.File("/tmp/probe-lines.txt").appendText(line.replace('\n', ' ') + "\n") }

    /** `cards,near,unread,shown/moves of a frame/...`, with `*n` for n frames of nothing. */
    private fun play() {
        val parts = row.split("/")
        val (cards, near, unread, first) = parts[0].split(",")
        val new = unread.split("+").mapNotNull { it.toIntOrNull() }
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryClass(if (near == "1") 256 else 128)
        ShadowBuild.setFingerprint("a-phone")
        computer = StandInComputer()
        // No row stands yet, so the window can take the test's own prefetching before the row reads it.
        session = inReach(computer, cards = JsonArray(emptyList()), decoding = Dispatchers.Main)
        views().first { it.javaClass.simpleName == "AndroidComposeView" }.setTag(androidx.compose.foundation.R.id.compose_prefetch_scheduler, later)
        stage = List(cards.toInt()) { card("c$it", unread = false) }
        push()
        until { computer.answer(JsonArray(stage)); session.cards.value.size == stage.size }
        compose.waitForIdle()
        val to = first.toInt()
        if (to <= stage.size / 2) repeat(to) { chord(KeyEvent.KEYCODE_RIGHT_BRACKET) } else repeat(stage.size - to) { chord(KeyEvent.KEYCODE_LEFT_BRACKET) }
        compose.mainClock.autoAdvance = false
        if (new.isNotEmpty()) { stage = stage.mapIndexed { i, card -> if (i in new) JsonObject(card + ("currentUpdateSeen" to JsonPrimitive(false)) + ("currentUpdateId" to JsonPrimitive("update-new-$i"))) else card }; push() }
        repeat(4) { frame() }
        val start = shown()?.let(::idOf)
        var at = "ready"
        try {
            for ((index, moves) in parts.drop(1).withIndex()) {
                if (moves.startsWith("*")) { repeat(moves.drop(1).toInt()) { at = "f$index.$it"; frame() }; continue }
                at = "f$index"
                val before = stage
                moves.split(" ").filter { it.isNotEmpty() && !it.startsWith("prefetch") }.forEach(::move)
                if (stage != before) push()
                frame()
                moves.split(" ").filter { it.startsWith("prefetch") }.forEach(::move)
            }
        } catch (e: Throwable) {
            say("PROBE|row|$style|CLOSES ${named(e)}|focus=$took|$row|$at from $start|${stack(e)}")
            return
        }
        say("PROBE|row|$style|stays|focus=$took|$row|from $start to ${shown()?.let(::idOf)}, right=${start == "c$first"}, holds ${views().firstOrNull { it.isFocused }?.javaClass?.simpleName}, waiting ${later.waiting.size}|")
    }

    private val watch = Thread {
        try { Thread.sleep(120_000) } catch (_: InterruptedException) { return@Thread }
        val stuck = Thread.getAllStackTraces().entries.filter { (thread, _) -> "ain" in thread.name }
        say("PROBE|stuck|$row|" + stuck.joinToString(" ## ") { (thread, trace) -> thread.name + ": " + trace.take(60).joinToString(";") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } })
        Runtime.getRuntime().halt(3)
    }.apply { isDaemon = true }

    @Test
    fun probe() {
        val began = System.getProperty("probe.start")?.toLong() ?: System.currentTimeMillis().also { System.setProperty("probe.start", "$it") }
        if (System.currentTimeMillis() - began > 24 * 60_000L) return
        val planned = ROWS.getOrNull(run)
        style = planned?.first ?: "random"
        row = planned?.second ?: random(run)
        watch.start()
        try { play() } finally { watch.interrupt() }
    }

    companion object {
        private val SIZES = listOf(2, 3, 4, 6, 8)

        /** Every row told by hand: the everyday moves first. */
        val ROWS: List<Pair<String, String>> = buildList {
            for (near in listOf(1, 0)) for (n in SIZES) for (s in 0 until n) for (u in listOf(-1) + (0 until n)) {
                if (u == s || (near == 0 && n > 4)) continue
                val new = if (u < 0) "" else "$u"
                add("answered at rest near$near ${if (u < 0) "none unread" else if (kotlin.math.abs(u - s) > 1) "far unread" else "next unread"}" to "$n,$near,$new,$s/focus/*2/leaves:shown/*8/prefetch:2/*2")
            }
            for (n in SIZES) for ((s, way) in listOf(n - 1 to "next", 0 to "back")) {
                add("wrap $way" to "$n,1,,$s/focus/*2/$way/*45")
                add("wrap $way thrice" to "$n,1,,$s/focus/*2/$way/*4/$way/*4/$way/*45")
            }
            for (n in SIZES) for (s in 0 until n) for (u in 0 until n) if (u != s && kotlin.math.abs(u - s) > 1) add("new button" to "$n,1,$u,$s/focus/*2/new/*45")
            for (n in listOf(4, 6, 8)) for (s in 0 until n) for (k in listOf(1, 3, 6, 12)) for (way in listOf("next", "back")) add("answered $k frames into a turn" to "$n,1,,$s/focus/*2/$way/*$k/leaves:shown/*30")
            for (n in listOf(3, 5)) for (s in 0 until n) for (k in listOf(0, 1, 2, 3, 4, 6, 8, 10, 14)) for (way in listOf("next", "back")) {
                add("revised into a turn" to "$n,1,,$s/focus/*2/$way/*$k/revise:$s/*30")
                add("next one leaves into a turn" to "$n,1,,$s/focus/*2/$way/*$k/leaves:${(s + 1) % n}/*30")
            }
            for (n in SIZES) for (s in 0 until n) for (at in listOf(0, n - 1)) add("answered as a new one arrives" to "$n,1,,$s/focus/*2/leaves:shown arrives:$at/*8/prefetch:2/*2")
            for (n in listOf(3, 5, 8)) for (s in 0 until n) for (o in 0 until n) if (o != s) {
                add("revised as another leaves" to "$n,1,,$s/focus/*2/revise:$s leaves:$o/*8")
                add("another leaves at rest" to "$n,1,,$s/focus/*2/leaves:$o/*8")
            }
            for (n in listOf(3, 5, 8)) for (s in 0 until n) for (by in listOf(-300, 300)) for (k in listOf(0, 1, 2, 3)) {
                val drag = List(4) { "by:$by" }.mapIndexed { i, step -> if (i == k) "$step revise:$s" else step }.joinToString("/")
                add("revised under a finger" to "$n,1,,$s/focus/*2/down/$drag/up/*30")
                add("answered under a finger" to "$n,1,,$s/focus/*2/down/${drag.replace("revise:$s", "leaves:shown")}/up/*30")
            }
            for (n in listOf(4, 8)) for (s in 0 until n) for (way in listOf(-1, 1)) add("two quick swipes" to "$n,1,,$s/focus/*2/" + List(3) { "down/by:${way * 350}/by:${way * 350}/up/*5" }.joinToString("/") + "/*30")
        }

        fun random(seed: Int): String {
            val random = Random(seed)
            val n = 2 + random.nextInt(7)
            val new = (0 until n).filter { random.nextInt(4) == 0 }.joinToString("+")
            fun change() = when (random.nextInt(8)) {
                0, 1 -> "leaves:shown"; 2 -> "leaves:${random.nextInt(9)}"; 3, 4 -> "revise:shown"; 5 -> "revise:${random.nextInt(9)}"; 6 -> "revise:all"
                else -> "arrives:${random.nextInt(9)}"
            }
            var finger = false
            return "$n,1,$new,${random.nextInt(n)}/focus/" + (0 until 16).joinToString("/") { at ->
                buildList {
                    if (finger) { if (random.nextInt(3) == 0) { add("up"); finger = false } else add("by:${random.nextInt(-500, 501)}") }
                    else when (random.nextInt(10)) { 0 -> add("next"); 1 -> add("back"); 2 -> add("new"); 3, 4 -> { add("down"); finger = true } }
                    if (!finger && at > 0 && random.nextInt(3) == 0) add("focus")
                    if (random.nextInt(3) == 0) repeat(1 + random.nextInt(3)) { add(change()) }
                    if (random.nextInt(2) == 0) add("prefetch:${1 + random.nextInt(3)}")
                }.joinToString(" ")
            } + if (finger) "/up/*10" else "/*10"
        }

        const val SHARDS = 4
        /** The told rows shuffled in one fixed order, so a run cut short still holds some of every kind; then random ones. */
        fun shard(which: Int): List<Array<Any>> {
            val told = ROWS.indices.shuffled(Random(7))
            return told.filterIndexed { i, _ -> i % SHARDS == which }.take(3).map { arrayOf<Any>(it) }
        }
    }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", instrumentedPackages = ["androidx.webkit"],
    shadows = [HomeFocusProbe.Page::class, HomeFocusProbe.Messages::class, HomeFocusProbe.Features::class])
class HomeFocusProbe0(run: Int) : HomeFocusProbe(run) {
    companion object { @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun runs() = HomeFocusProbe.shard(0) }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", instrumentedPackages = ["androidx.webkit"],
    shadows = [HomeFocusProbe.Page::class, HomeFocusProbe.Messages::class, HomeFocusProbe.Features::class])
class HomeFocusProbe1(run: Int) : HomeFocusProbe(run) {
    companion object { @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun runs() = HomeFocusProbe.shard(1) }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", instrumentedPackages = ["androidx.webkit"],
    shadows = [HomeFocusProbe.Page::class, HomeFocusProbe.Messages::class, HomeFocusProbe.Features::class])
class HomeFocusProbe2(run: Int) : HomeFocusProbe(run) {
    companion object { @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun runs() = HomeFocusProbe.shard(2) }
}

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", instrumentedPackages = ["androidx.webkit"],
    shadows = [HomeFocusProbe.Page::class, HomeFocusProbe.Messages::class, HomeFocusProbe.Features::class])
class HomeFocusProbe3(run: Int) : HomeFocusProbe(run) {
    companion object { @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}") fun runs() = HomeFocusProbe.shard(3) }
}
