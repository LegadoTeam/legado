package io.legado.app.ui.book.search

import android.graphics.Bitmap
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.updateLayoutParams
import androidx.core.widget.NestedScrollView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.ui.widget.TitleBar
import io.legado.app.utils.dpToPx
import io.legado.app.utils.getPrefString
import io.legado.app.utils.putPrefString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SearchResultFilterUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun wrappedInstructionsAndMultilineFilterShareTheCompactDialog() {
        val key = PreferKey.searchResultFilter
        val original = context.getPrefString(key)
        val initial = "作者甲\nFantasy"
        val edited = "$initial\n科幻"
        try {
            context.putPrefString(key, initial)
            ActivityScenario.launch(SearchActivity::class.java).use { scenario ->
                fun openFilter() {
                    closeSoftKeyboard()
                    scenario.onActivity {
                        it.findViewById<TitleBar>(R.id.title_bar).menu
                            .performIdentifierAction(R.id.menu_search_result_filter, 0)
                    }
                }
                openFilter()
                fun editor() = onView(withId(R.id.edit_view)).inRoot(isDialog())
                val viewport = onView(withId(R.id.search_result_filter_scroll)).inRoot(isDialog())
                editor().check(matches(withText(initial)))
                // Simulate reduced space without depending on a particular emulator keyboard.
                viewport.check { view, _ ->
                    val scroll = view as NestedScrollView
                    val input = scroll.findViewById<EditText>(R.id.edit_view)
                    scroll.updateLayoutParams {
                        width = minOf(scroll.width, 264.dpToPx())
                        height = input.height + 8.dpToPx()
                    }
                }
                viewport.check { view, _ -> view.scrollTo(0, 0) }
                onView(withId(R.id.tv_hint)).inRoot(isDialog())
                    .check(matches(isCompletelyDisplayed())).check { view, _ ->
                        val hint = view as TextView
                        assertEquals(hint.context.getString(R.string.search_result_filter_hint), hint.text.toString())
                        assertEquals(R.id.edit_view, hint.labelFor)
                        val layout = checkNotNull(hint.layout)
                        val last = layout.lineCount - 1
                        assertTrue(last > 0)
                        assertEquals(0, layout.getEllipsisCount(last))
                        assertEquals(hint.text.length, layout.getLineEnd(last))
                        assertTrue(layout.getLineBottom(last) <= hint.height - hint.paddingTop - hint.paddingBottom)
                    }
                screenshot("search-filter-instructions")
                viewport.check { view, _ ->
                    val scroll = view as NestedScrollView
                    assertTrue(scroll.canScrollVertically(1))
                    scroll.scrollTo(0, scroll.getChildAt(0).height)
                    assertTrue(scroll.scrollY > 0)
                }
                editor().check(matches(isCompletelyDisplayed())).check(matches(withText(initial)))
                    .perform(replaceText(edited))
                closeSoftKeyboard()
                editor().check(matches(withText(edited)))
                screenshot("search-filter-keywords")
                onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                assertEquals(edited, context.getPrefString(key))
                openFilter()
                editor().check(matches(withText(edited)))
                onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
            }
        } finally {
            context.putPrefString(key, original)
        }
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }
}
