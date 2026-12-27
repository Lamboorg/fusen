package com.lamboorg.stickycards

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders the main screens as PNGs into app/build/screens (CI pushes them to the `screens` branch) so the UI can
 * be looked at. It never fails the build: a step that doesn't work is written to errors.txt and skipped.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-xxhdpi")
class ScreenshotTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val outDir = File(System.getProperty("user.dir") ?: ".", "build/screens").apply { mkdirs() }
    private val errors = StringBuilder()

    private fun settle(ms: Long = 600) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            rule.mainClock.advanceTimeBy(50)
            Thread.sleep(10)
        }
    }

    private fun waitFor(text: String, timeout: Long = 60_000) {
        val end = System.currentTimeMillis() + timeout
        while (rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty()) {
            settle(100)
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $text")
        }
    }

    private fun tap(text: String, last: Boolean = false) {
        waitFor(text)
        val n = rule.onAllNodesWithText(text)
        val node = if (last) n.onLast() else n.onFirst()
        try {
            node.performScrollTo()
        } catch (e: Throwable) {
            // not in a scrolling container
        }
        node.performClick()
        settle()
    }

    private fun shot(name: String) {
        settle(1500)
        var bmp: Bitmap? = null
        rule.activityRule.scenario.onActivity { act ->
            val v = act.window.decorView
            val b = Bitmap.createBitmap(v.width.coerceAtLeast(1), v.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            v.draw(android.graphics.Canvas(b))
            bmp = b
        }
        val b = bmp ?: return
        File(outDir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun back() {
        rule.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
    }

    private fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            errors.append(name).append(": ").append(e.toString().take(600)).append('\n')
        }
    }

    @Test
    fun screens() {
        val app = ApplicationProvider.getApplicationContext<StickyApp>()
        app.settings.darkMode = 0
        step("study") {
            waitFor("開始", 120_000)
            shot("01_study_all_red")
        }
        step("piles") {
            // 1 orange, 5 yellow, 30 light green, 3 green: each pile should be as tall as its count
            rule.runOnUiThread {
                val st = app.ui!!
                val d = st.deck!!
                d.cards.forEachIndexed { i, c ->
                    val lv = when {
                        i == 0 -> 1
                        i <= 5 -> 2
                        i <= 35 -> 3
                        i <= 38 -> 4
                        else -> 0
                    }
                    if (lv > 0) d.state(c).apply { level = lv; seen = true }
                }
                st.changed()
            }
            shot("02_study_piles")
        }
        step("session") {
            tap("開始")
            waitFor("ヒント")
            shot("03_session_write")
            // draw until the comparison shows (a one-stroke kanji finishes after the first stroke)
            var n = 0
            while (rule.onAllNodesWithText("あなた").fetchSemanticsNodes().isEmpty() && n < 12) {
                rule.onNodeWithTag("writingPad", useUnmergedTree = true).performTouchInput {
                    swipe(Offset(width * 0.25f, height * (0.25f + (n % 3) * 0.2f)), Offset(width * 0.75f, height * (0.3f + (n % 3) * 0.2f)), 150)
                }
                settle(200)
                n++
                if (n == 2) shot("04_session_writing")
            }
            if (rule.onAllNodesWithText("あなた").fetchSemanticsNodes().isEmpty()) tap("答え")
            shot("05_session_compare")
            tap("わかる")
            back()
            settle()
            shot("06_session_summary")
            tap("閉じる")
        }
        step("list") {
            tap("一覧")
            shot("07_list_badge")
        }
        step("map") {
            tap("Flip")
            shot("08_flip_map")
            tap("Flip")
        }
        step("detail") {
            val first = app.assets.open("decks/jlpt_kanji_n5.txt").bufferedReader().readLine().trim()
            tap(first)
            shot("09_detail_kanji")
            back()
        }
        step("search") {
            tap("辞書")
            rule.onAllNodes(hasSetTextAction()).onFirst().performTextInput("日本")
            settle(1500)
            shot("10_search_nihon")
        }
        step("word") {
            // [0] is the search field itself
            rule.onAllNodesWithText("日本")[1].performClick()
            settle()
            waitFor("例文")
            shot("11_word_detail")
        }
        step("sentence") {
            rule.onAllNodesWithTag("example").onFirst().performScrollTo().performClick()
            settle()
            waitFor("含まれる言葉")
            shot("12_sentence")
            back()
        }
        step("save page") {
            tap("保存")
            waitFor("どのデックに保存する")
            shot("13_save_to_deck")
            back()
            back()
        }
        step("sentence stickies") {
            // three sentence stickies in Saved: the study card, its answer, the list, the Flip map and the detail
            val sentences = listOf(
                "日本は中国の東方にある。" to "Japan lies to the east of China.",
                "彼は、しばしば、無駄骨を折る。" to "He often makes futile efforts.",
                "ソフイーは未知の差し出し人からまた手紙が来るのを心待ちにしていた。" to "Sophie was eagerly waiting for another letter from the unknown sender.",
            )
            rule.runOnUiThread {
                for ((ja, en) in sentences) {
                    app.store.addTo(com.lamboorg.stickycards.data.DeckStore.SAVED, com.lamboorg.stickycards.data.Card(com.lamboorg.stickycards.data.CardKind.SENTENCE, ja, "", en))
                }
                // whatever an earlier step left open
                app.ui!!.endSession()
                app.ui!!.details.clear()
                app.ui!!.openDeck(com.lamboorg.stickycards.data.DeckStore.SAVED)
            }
            settle(1500)
            tap("勉強", last = true)
            tap("開始")
            shot("17_sentence_study")
            tap("答えを見る")
            waitFor("含まれる言葉")
            shot("18_sentence_answer")
            back()
            settle()
            tap("一覧")
            shot("19_sentence_list")
            tap("Flip")
            shot("20_sentence_flip")
            tap("Flip")
            rule.runOnUiThread {
                val st = app.ui!!
                st.details.add(com.lamboorg.stickycards.ui.Detail.Cards(st.deck!!.cards.toList(), 2))
            }
            waitFor("含まれる言葉")
            shot("21_sentence_detail")
            back()
        }
        step("settings") {
            tap("設定", last = true)
            shot("14_settings")
            tap("SRS", last = true)
            waitFor("待ち時間")
            shot("15_srs")
            back()
        }
        step("dark") {
            app.settings.darkMode = 1
            settle()
            tap("勉強", last = true)
            shot("16_study_dark")
        }
        File(outDir, "errors.txt").writeText(errors.toString())
    }
}
