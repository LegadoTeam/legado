package io.legado.app.ui.code

import android.app.Activity
import android.app.Instrumentation
import android.app.SearchManager
import android.content.ClipboardManager
import android.content.Intent
import android.content.ClipData
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.os.Parcel
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.WebView
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.MultiAutoCompleteTextView
import androidx.core.view.ViewCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.children
import androidx.core.content.FileProvider
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.NoMatchingViewException
import androidx.test.espresso.action.GeneralClickAction
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.Tap
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.withDecorView
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.withTagKey
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.gson.JsonObject
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.event.HandleStateChangeEvent
import io.github.rosemoe.sora.widget.component.EditorTextActionWindow
import io.legado.app.R
import io.legado.app.help.CacheManager
import io.legado.app.data.appDb
import io.legado.app.data.entities.ReplaceRule
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.RssSource
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.LocalConfig
import io.legado.app.ui.association.FileAssociationActivity
import io.legado.app.ui.association.ImportBookSourceDialog
import io.legado.app.ui.association.ImportBookSourceViewModel
import io.legado.app.ui.association.ImportRssSourceDialog
import io.legado.app.ui.association.ImportRssSourceViewModel
import io.legado.app.ui.book.source.edit.BookSourceEditActivity
import io.legado.app.ui.book.source.edit.BookSourceEditAdapter
import io.legado.app.ui.book.source.edit.BookSourceEditViewModel
import io.legado.app.ui.widget.dialog.CodeDialog
import io.legado.app.utils.GSON
import io.legado.app.ui.widget.code.KeywordTokenizer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.equalTo
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class CodeSelectionUiTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val cacheKey = "code-selection-${UUID.randomUUID()}"
    private val source = "const before = 1;\nfunction example() {\n  const message = \"你好 🌍\";\n  return message;\n}\nconst after = 2;"
    private var scenario: ActivityScenario<CodeEditActivity>? = null
    private val selectedText = source.substring(source.indexOf("function"), source.indexOf("\nconst after"))

    @After fun cleanUp() {
        instrumentation.runOnMainSync {
            // Read lifecycle and reset the draft in one main-thread turn: a finished result can
            // arrive before onDestroy, racing a separate scenario.state / onActivity pair.
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                .flatMap(monitor::getActivitiesInStage).filterIsInstance<CodeEditActivity>()
                .filterNot { it.isFinishing }.forEach { activity ->
                    // A failed edit assertion must not leave a discard dialog blocking later tests.
                    activity.findViewById<CodeEditor>(R.id.editText).takeIf { it.isShown }
                        ?.setText(ViewModelProvider(activity)[CodeEditViewModel::class.java].initialText)
                }
        }
        scenario?.close()
        CacheManager.deleteMemory(cacheKey)
    }

    @Test fun longPressKeepsMultilineSelectionAndSharesExactlyThatText() {
        launchEditor()
        selectFunction()
        val expectedLeft = source.indexOf("function")
        val expectedRight = source.indexOf("\nconst after")
        for ((line, column) in listOf(2 to 11, 3 to 5)) {
            dismissNativeMenu()
            // Separate independent long presses from the platform's double-tap gesture window.
            SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
            press(Tap.LONG, line, column)
            try {
                awaitEditor {
                    it.cursor.left == expectedLeft && it.cursor.right == expectedRight &&
                        !actions(it).isEnabled && !actions(it).isShowing
                }
            } catch (failure: AssertionError) {
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    File(context.getExternalFilesDir("ui-regression"), "code-selection-failed-$line-$column.png")
                        .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                } finally { bitmap.recycle() }
                withEditor {
                    throw AssertionError("Long press at $line:$column: selection=${it.cursor.left}..${it.cursor.right}, " +
                        "expected=$expectedLeft..$expectedRight, panel=${actions(it).isShowing}", failure)
                }
            }
            withEditor { assertEquals(source, it.text.toString()) }
            assertNativeMenu()
        }
        screenshot("code-selection-preserved-share")
        shareAndAssert(selectedText)
        withEditor {
            assertEquals(expectedLeft, it.cursor.left)
            assertEquals(expectedRight, it.cursor.right)
            assertEquals(source, it.text.toString())
        }
    }

    @Test fun longPressOutsideSelectionSelectsAndSharesTheNewWord() {
        assertOutsideSelectionReselects(readOnly = false)
    }

    @Test fun readOnlyLongPressOutsideSelectionSelectsAndSharesTheNewWord() {
        assertOutsideSelectionReselects(readOnly = true)
    }

    private fun assertOutsideSelectionReselects(readOnly: Boolean) {
        launchEditor(readOnly)
        for ((line, column, word) in listOf(Triple(0, 8, "before"), Triple(5, 8, "after"))) {
            selectFunction()
            dismissNativeMenu()
            press(Tap.LONG, line, column)
            awaitEditor {
                selection(it) == word && !actions(it).isEnabled && !actions(it).isShowing
            }
            withEditor {
                assertEquals(source.indexOf(word), it.cursor.left)
                assertEquals(source.indexOf(word) + word.length, it.cursor.right)
                assertEquals(source, it.text.toString())
            }
            assertNativeMenu()
            screenshot("code-selection-outside-$word-${if (readOnly) "readonly" else "editable"}")
            shareAndAssert(word)
        }
    }

    @Test fun firstLongPressStillSelectsWordAndTapClearsSelection() {
        launchEditor()
        withEditor {
            it.setSelection(0, 0)
            actions(it).dismiss()
        }
        press(Tap.LONG, 2, 11)
        awaitEditor {
            it.cursor.isSelected && selection(it) == "message" && !actions(it).isShowing
        }
        assertNativeMenu()
        screenshot("code-selection-first-long-press")
        dismissNativeMenu()
        // A normal tap still clears the selection.
        press(Tap.SINGLE, 0, 2)
        awaitEditor { !it.cursor.isSelected && actions(it).isEnabled }
        withEditor { assertEquals(source, it.text.toString()) }
    }

    @Test fun readOnlyCodeCanShareSelectionWithoutExposingCutOrPaste() {
        launchEditor(readOnly = true)
        selectFunction()
        withEditor {
            assertFalse(it.isEditable)
            assertTrue(actions(it).isShowing)
            assertFalse(actions(it).view.findViewById<View>(io.github.rosemoe.sora.R.id.panel_btn_cut).isVisible)
            assertFalse(actions(it).view.findViewById<View>(io.github.rosemoe.sora.R.id.panel_btn_paste).isVisible)
        }
        screenshot("code-selection-read-only-share")
        shareAndAssert(selectedText)
        press(Tap.LONG, 2, 11)
        assertNativeMenu()
        onView(withText(android.R.string.cut)).inRoot(isPlatformPopup()).check(doesNotExist())
        onView(withText(android.R.string.paste)).inRoot(isPlatformPopup()).check(doesNotExist())
        screenshot("code-selection-read-only-native")
        shareAndAssert(selectedText)
        withEditor { assertEquals(source, it.text.toString()) }
    }

    @Test fun searchResultLongPressThenOutsideReselects() {
        launchEditor()
        scenario!!.onActivity { activity ->
            val search = CodeEditActivity::class.java.getDeclaredMethod("search")
            search.isAccessible = true
            search.invoke(activity)
            val searchTxt = CodeEditActivity::class.java.getDeclaredMethod("searchTxt", String::class.java)
            searchTxt.isAccessible = true
            searchTxt.invoke(activity, "function")
        }
        closeSoftKeyboard()
        awaitEditor { it.searcher.hasQuery() && it.searcher.matchedPositionCount > 0 }
        withEditor { assertTrue(it.searcher.gotoNext()) }
        awaitEditor { selection(it) == "function" }

        press(Tap.LONG, 1, 3)
        awaitEditor { selection(it) == "function" && !actions(it).isShowing }
        assertNativeMenu()
        dismissNativeMenu()
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 50)

        press(Tap.LONG, 0, 8)
        awaitEditor { selection(it) == "before" && !actions(it).isShowing }
        assertNativeMenu()
    }

    @Test fun nativeCopyCutPasteAndSelectAllUseTheCurrentSelection() {
        launchEditor()
        lateinit var clipboard: ClipboardManager
        withEditor {
            clipboard = it.context.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("before copy", "clipboard sentinel"))
        }
        awaitEditor { it.hasWindowFocus() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "clipboard sentinel" }
        selectFunction(native = true)
        clickNativeAction(android.R.string.copy)
        awaitEditor { !it.cursor.isSelected && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == selectedText }
        withEditor {
            assertEquals(selectedText, clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertEquals(source, it.text.toString())
            assertFalse(it.cursor.isSelected)
        }
        selectFunction(native = true)
        clickNativeAction(android.R.string.cut)
        val withoutFunction = source.replace(selectedText, "")
        awaitEditor { it.text.toString() == withoutFunction && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == selectedText }
        withEditor {
            assertEquals(selectedText, clipboard.primaryClip!!.getItemAt(0).text.toString())
            it.setText(source)
            clipboard.setPrimaryClip(ClipData.newPlainText("native paste", "replacement 中文"))
        }
        selectFunction(native = true)
        clickNativeAction(android.R.string.paste)
        awaitEditor { it.text.toString() == source.replace(selectedText, "replacement 中文") }
        withEditor { it.setText(source) }
        selectFunction(native = true)
        clickNativeAction(android.R.string.selectAll)
        awaitEditor { selection(it) == source }
        screenshot("code-selection-native-select-all")
    }

    @Test fun nativeSearchSharesOnlySelectedTextAndBackKeepsTheEditorOpen() {
        launchEditor()
        selectFunction(native = true)
        val search = AtomicReference<Intent?>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_WEB_SEARCH) return null
                search.set(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            clickNativeAction(R.string.search)
            await { search.get() != null }
            assertEquals(selectedText, search.get()!!.getStringExtra(SearchManager.QUERY))
            withEditor { assertEquals(source, it.text.toString()) }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        press(Tap.LONG, 2, 11)
        assertNativeMenu()
        pressBack()
        withEditor {
            assertEquals(source, it.text.toString())
            assertEquals(selectedText, selection(it))
        }
        onView(withText(android.R.string.copy)).check(doesNotExist())
    }

    @Test fun longPressDragExtendsTheSelectionAndReturnsToTheEditorToolbar() {
        launchEditor()
        val from = editorPoint(2, 11)
        val to = editorPoint(3, 15)
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, point: FloatArray) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point[0], point[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN, from)
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 100)
        awaitEditor { selection(it) == "message" }
        touch(MotionEvent.ACTION_MOVE, to)
        touch(MotionEvent.ACTION_UP, to)
        awaitEditor {
            it.cursor.left == source.indexOf("message") &&
                selection(it).contains("\n  return") && it.text.toString() == source
        }
        assertEditorToolbar()
        screenshot("code-selection-editor-drag")
    }

    @Test fun nativeMenuStaysClearOfKeyboardAndSearchToolsNearTheBottomAfterScrolling() {
        launchEditor()
        val code = (0..80).joinToString("\n") { "const line$it = $it;" }
        scenario!!.onActivity { activity ->
            activity.findViewById<CodeEditor>(R.id.editText).apply {
                setText(code)
                // The hosted emulator reports a hardware keyboard; allow the phone's IME path.
                setDisableSoftKbdIfHardKbdAvailable(false)
            }
            CodeEditActivity::class.java.getDeclaredMethod("search").apply { isAccessible = true }.invoke(activity)
        }
        onView(withId(R.id.editText)).perform(click())
        withEditor { it.showSoftInput() }
        awaitEditor { ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
        var selected = ""
        var offset = 0
        var selectedLine = 0
        withEditor {
            val end = it.lastVisibleLine - 1
            assertTrue("The fixture must leave room for a multiline selection", end >= it.firstVisibleLine + 2)
            it.setSelectionRegion(end - 2, 0, end, 10, false)
            selected = selection(it)
            offset = it.offsetY
            selectedLine = end - 1
        }
        assertEditorToolbar()
        dismissEditorToolbar()
        press(Tap.LONG, selectedLine, 3)
        assertNativeMenu()
        assertNativeMenuClearOfTools()
        screenshot("code-selection-native-ime-search-bottom")
        val nativeMenu = Rect()
        onView(withText(android.R.string.copy)).inRoot(isPlatformPopup()).check { view, failure ->
            if (failure != null) throw failure
            // Android's popup window also reserves transparent space for its closed overflow panel.
            visibleScreenBounds(view!!.parent.parent as View, nativeMenu)
        }
        fun scrollPoint(view: View, rowsFromBottom: Float): FloatArray {
            val editor = view as CodeEditor
            val position = IntArray(2)
            view.getLocationOnScreen(position)
            val point = floatArrayOf(position[0] + view.width * 0.9f,
                position[1] + view.height - editor.rowHeight * rowsFromBottom)
            assertFalse("The scroll gesture must avoid the visible native menu $nativeMenu",
                nativeMenu.contains(point[0].toInt(), point[1].toInt()))
            return point
        }
        var from = floatArrayOf()
        var to = floatArrayOf()
        withEditor {
            from = scrollPoint(it, 0.25f)
            to = scrollPoint(it, 2.25f)
        }
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, point: FloatArray) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point[0], point[1], 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
        // Move before a long press can select text, then stop before lifting to avoid a fling.
        touch(MotionEvent.ACTION_DOWN, from)
        touch(MotionEvent.ACTION_MOVE, to)
        SystemClock.sleep(150)
        touch(MotionEvent.ACTION_MOVE, to)
        touch(MotionEvent.ACTION_UP, to)
        var scrollState = ""
        await(message = { scrollState }) {
            var ready = false
            withEditor {
                scrollState = "Scroll ${it.offsetY} > $offset; selection=${selection(it)}; expected=$selected"
                ready = it.offsetY > offset && selection(it) == selected && it.text.toString() == code
            }
            ready
        }
        // FloatingActionMode deliberately hides a moving toolbar briefly before positioning it.
        SystemClock.sleep(500)
        assertNativeMenu()
        assertNativeMenuClearOfTools()
        screenshot("code-selection-native-ime-search-scrolled")
    }

    @Test fun draggingEitherSelectionHandleAfterLongPressRestoresEditorActions() {
        launchEditor()
        var heldType = -1
        withEditor {
            it.subscribeEvent(HandleStateChangeEvent::class.java) { event, _ ->
                if (event.isHeld) heldType = event.handleType
            }
        }
        for (rightHandle in listOf(true, false)) {
            withEditor {
                heldType = -1
                it.setSelection(0, 0)
            }
            dismissEditorToolbar()
            press(Tap.LONG, 2, 11)
            awaitEditor { selection(it) == "message" }
            assertNativeMenu()
            var from = floatArrayOf()
            var fixedEnd = -1
            var handleHeight = 0f
            withEditor {
                val handle = if (rightHandle) it.rightHandleDescriptor else it.leftHandleDescriptor
                val location = IntArray(2)
                it.getLocationOnScreen(location)
                assertFalse(handle.position.isEmpty)
                from = floatArrayOf(location[0] + handle.position.centerX(),
                    location[1] + handle.position.centerY())
                handleHeight = handle.position.height()
                fixedEnd = if (rightHandle) it.cursor.left else it.cursor.right
            }
            val to = if (rightHandle) editorPoint(3, 15) else editorPoint(1, 9)
            // Sora places the caret one handle-height above the dragging finger.
            to[1] += handleHeight
            onView(withId(R.id.editText)).perform(GeneralSwipeAction(Swipe.SLOW, { from }, { to }, Press.FINGER))
            awaitEditor {
                !it.eventHandler.hasAnyHeldHandle() && selection(it).contains('\n') &&
                    actions(it).isEnabled && actions(it).isShowing
            }
            var draggedSelection = ""
            withEditor {
                assertEquals(if (rightHandle) HandleStateChangeEvent.HANDLE_TYPE_RIGHT
                    else HandleStateChangeEvent.HANDLE_TYPE_LEFT, heldType)
                assertEquals(fixedEnd, if (rightHandle) it.cursor.left else it.cursor.right)
                assertEquals(source, it.text.toString())
                draggedSelection = selection(it)
            }
            assertEditorToolbar()
            screenshot("code-selection-${if (rightHandle) "right" else "left"}-handle-editor-toolbar")
            shareAndAssert(draggedSelection)
        }
    }

    @Test fun ordinarySelectionKeepsEditorActionsUntilLongPressAndReturnsAfterTap() {
        launchEditor()
        selectFunction()
        screenshot("code-selection-ordinary-editor-toolbar")
        dismissEditorToolbar()
        press(Tap.LONG, 2, 11)
        assertNativeMenu()
        withEditor { assertEquals(selectedText, selection(it)) }
        screenshot("code-selection-long-press-native-toolbar")
        dismissNativeMenu()
        press(Tap.SINGLE, 0, 2)
        awaitEditor { !it.cursor.isSelected && actions(it).isEnabled }
        selectFunction()
        assertEditorToolbar()
        shareAndAssert(selectedText)
    }

    @Test fun longPressAtAnEmptyCaretShowsNativePasteAndInsertsClipboardText() {
        launchEditor()
        val clipboardText = "native caret paste 中文"
        withEditor {
            it.setText("")
            it.context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("caret paste", clipboardText))
        }
        press(Tap.LONG, 0, 0)
        awaitEditor { !it.cursor.isSelected && !actions(it).isEnabled && !actions(it).isShowing }
        onView(withText(android.R.string.paste)).inRoot(isPlatformPopup()).check(matches(isCompletelyDisplayed()))
        onView(withText(android.R.string.copy)).inRoot(isPlatformPopup()).check(doesNotExist())
        screenshot("code-selection-empty-native-paste")
        clickNativeAction(android.R.string.paste)
        awaitEditor { it.text.toString() == clipboardText && actions(it).isEnabled }
    }

    @Test fun savedDraftUsesTheCallersRequestedTransport() {
        val large = "中文 draft 🌍\n".repeat(2_000)
        for ((fileMode, expected) in listOf(true to large, false to large, true to "短文本")) {
            var returnedFile: String? = null
            try {
                launchEditor(forResult = true, fileMode = fileMode)
                withEditor { it.setText(expected) }
                awaitEditor { it.text.toString() == expected }
                onView(withId(R.id.menu_save)).perform(click())
                val result = scenario!!.result
                assertEquals(Activity.RESULT_OK, result.resultCode)
                val data = checkNotNull(result.resultData)
                returnedFile = data.getStringExtra("textFile")
                if (fileMode && expected == large) {
                    assertFalse("Large drafts must stay out of the result Bundle", data.hasExtra("text"))
                    assertNotNull(returnedFile)
                    assertEquals(expected, CodeTextTransfer.read(context, returnedFile!!))
                } else {
                    assertNull(returnedFile)
                    assertEquals(expected, data.getStringExtra("text"))
                }
            } finally {
                CodeTextTransfer.delete(context, returnedFile)
                scenario?.close()
                scenario = null
            }
        }
    }

    @Test fun saveAfterTargetRulesChangeWithSameNameAndTime() = checkEditedSource("sameLabel")
    @Test fun overwriteCancelThenConfirm() = checkEditedSource("accept")
    @Test fun saveAtUnoccupiedBookAddressKeepsFeedData() = checkEditedSource("feed")
    @Test fun saveWithRejectedInsertPreservesBothSources() = checkEditedSource("rollback")
    @Test fun saveAfterTargetChangesDoesNotDestroyUnconfirmedSource() = checkEditedSource("stale")

    @Test fun bookOriginalReplacedWhileConfirming() = checkEditedSource("original")
    private fun checkEditedSource(mode: String) {
        val id = UUID.randomUUID().toString()
        val from = "https://first-$id.invalid"
        val to = "https://second-$id.invalid"
        val key = "sourceVariable_$to"
        val keyA = "sourceVariable_$from"
        val dao = appDb.bookSourceDao
        val cache = appDb.cacheDao
        val sql = appDb.openHelper.writableDatabase
        val trigger = "deny_" + id.replace("-", "")
        val savedHelpVersion = if (LocalConfig.contains("ruleHelpVersion")) LocalConfig.getInt("ruleHelpVersion", 0) else null
        var host: ActivityScenario<BookSourceEditActivity>? = null
        val a = BookSource(bookSourceUrl = from, bookSourceName = "Source A")
        val b = BookSource(bookSourceUrl = to, bookSourceName = "Source B")
        try {
            LocalConfig.ruleHelpVersionIsLast
            dao.insert(a)
            if (mode == "feed") appDb.rssSourceDao.insert(RssSource(sourceUrl = to, sourceName = "Existing feed"))
            else dao.insert(b)
            cache.insert(io.legado.app.data.entities.Cache(key = key, value = "B-data"),
                io.legado.app.data.entities.Cache(key = keyA, value = "A-data"))
            val scenario = ActivityScenario.launchActivityForResult<BookSourceEditActivity>(
                Intent(context, BookSourceEditActivity::class.java).putExtra("sourceUrl", from)
            ).also { host = it }
            await {
                var ready = false
                scenario.onActivity { activity ->
                    val list = activity.findViewById<RecyclerView>(R.id.recycler_view)
                    val adapter = list.adapter as? BookSourceEditAdapter ?: return@onActivity
                    val pos = adapter.editEntities.indexOfFirst { it.key == "bookSourceUrl" }
                    if (pos < 0 || !activity.window.decorView.hasWindowFocus()) return@onActivity
                    val holder = list.findViewHolderForAdapterPosition(pos) as? BookSourceEditAdapter.MyViewHolder
                    if (holder == null) {
                        list.scrollToPosition(pos)
                    } else if (adapter.editEntities[pos].value == from) {
                        holder.binding.editText.setText(to)
                        ready = adapter.editEntities[pos].value == to
                    }
                }
                ready
            }
            fun save() {
                onView(withId(R.id.menu_save)).perform(click())
                if (mode != "feed") {
                    onView(withText(R.string.overwrite_book_source_confirm)).inRoot(isDialog()).check(matches(isDisplayed()))
                }
            }
            save()
            if (mode == "accept") {
                SystemClock.sleep(350)
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    File(context.getExternalFilesDir("ui-regression"), "source-confirm.png").outputStream().use {
                        assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
                onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
                instrumentation.waitForIdleSync()
                assertEquals("Source A", dao.getBookSource(from)?.bookSourceName)
                assertEquals("Source B", dao.getBookSource(to)?.bookSourceName)
                assertEquals("A-data", cache.get(keyA)?.value)
                assertEquals("B-data", cache.get(key)?.value)
                save()
            }
            if (mode == "original") dao.insert(a.copy(searchUrl = "changed-during-confirmation"))
            if (mode == "rollback") {
                sql.execSQL("CREATE TRIGGER $trigger BEFORE INSERT ON book_sources WHEN NEW.bookSourceUrl = '$to' BEGIN SELECT RAISE(ABORT, 'intentional-write-rejection'); END")
            }
            if (mode == "stale") {
                dao.insert(b.copy(bookSourceName = "Replacement C", lastUpdateTime = b.lastUpdateTime + 10100))
            }
            if (mode == "sameLabel") {
                dao.insert(b.copy(searchUrl = "https://changed.invalid/"))
            }
            if (mode != "feed") {
                onView(withText(R.string.overwrite_book_source_confirm)).inRoot(isDialog()).perform(click())
            }
            if (mode == "original" || mode == "rollback" || mode == "stale" || mode == "sameLabel") {
                SystemClock.sleep(1500)
                instrumentation.waitForIdleSync()
                if (mode == "original") assertEquals("changed-during-confirmation", dao.getBookSource(from)?.searchUrl)
                val actual = listOf(dao.getBookSource(from)?.bookSourceName, dao.getBookSource(to)?.bookSourceName,
                    cache.get(keyA)?.value, cache.get(key)?.value)
                assertEquals(mode, listOf("Source A", if (mode == "stale") "Replacement C" else "Source B", "A-data", "B-data"), actual)
                if (mode == "stale" || mode == "sameLabel") {
                    val expectedName = if (mode == "stale") "Replacement C" else "Source B"
                    onView(withText(context.getString(R.string.overwrite_book_source_message, "Source A", expectedName)))
                        .inRoot(isDialog()).check(matches(isDisplayed()))
                    onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
                    assertEquals(expectedName, dao.getBookSource(to)?.bookSourceName)
                }
            } else {
                await { dao.getBookSource(to)?.bookSourceName == "Source A" }
                assertNull(dao.getBookSource(from))
                assertNull(cache.get(keyA))
                if (mode == "feed") assertEquals("B-data", cache.get(key)?.value)
                else assertEquals("B-data", cache.get(key)?.value)
                await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
                assertEquals(android.app.Activity.RESULT_OK, scenario.result.resultCode)
                assertEquals(to, scenario.result.resultData?.getStringExtra("origin"))
            }
        } finally {
            sql.execSQL("DROP TRIGGER IF EXISTS $trigger")
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<BookSourceEditActivity>().filter { it.intent.getStringExtra("sourceUrl") == from }
                    .forEach { activity ->
                        val adapter = activity.findViewById<RecyclerView>(R.id.recycler_view).adapter as? BookSourceEditAdapter
                        adapter?.editEntities?.find { it.key == "bookSourceUrl" }?.value = from
                    }
            }
            host?.close()
            dao.delete(from)
            dao.delete(to)
            appDb.rssSourceDao.delete(to)
            cache.delete(key)
            cache.delete(keyA)
            LocalConfig.edit().apply {
                if (savedHelpVersion == null) remove("ruleHelpVersion") else putInt("ruleHelpVersion", savedHelpVersion)
            }.commit()
        }
    }

    @Test fun rssSaveAfterTargetRulesChangeWithSameNameAndTime() = checkEditedRssSource("sameLabel")
    @Test fun rssOverwriteCancelThenConfirm() = checkEditedRssSource("accept")
    @Test fun rssSaveAtUnoccupiedBookAddressKeepsFeedData() = checkEditedRssSource("feed")
    @Test fun rssSaveWithRejectedInsertPreservesBothSources() = checkEditedRssSource("rollback")
    @Test fun rssSaveAfterTargetChangesDoesNotDestroyUnconfirmedSource() = checkEditedRssSource("stale")

    @Test fun rssOriginalReplacedWhileConfirming() = checkEditedRssSource("original")
    private fun checkEditedRssSource(mode: String) {
        val id = UUID.randomUUID().toString()
        val from = "https://first-$id.invalid"
        val to = "https://second-$id.invalid"
        val key = "sourceVariable_$to"
        val keyA = "sourceVariable_$from"
        val dao = appDb.rssSourceDao
        val cache = appDb.cacheDao
        val sql = appDb.openHelper.writableDatabase
        val trigger = "deny_" + id.replace("-", "")
        val savedHelpVersion = if (LocalConfig.contains("ruleHelpVersion")) LocalConfig.getInt("ruleHelpVersion", 0) else null
        var host: ActivityScenario<io.legado.app.ui.rss.source.edit.RssSourceEditActivity>? = null
        val a = RssSource(sourceUrl = from, sourceName = "Source A")
        val b = RssSource(sourceUrl = to, sourceName = "Source B")
        try {
            LocalConfig.ruleHelpVersionIsLast
            dao.insert(a)
            if (mode == "feed") appDb.bookSourceDao.insert(BookSource(bookSourceUrl = to, bookSourceName = "Existing book source"))
            else dao.insert(b)
            cache.insert(io.legado.app.data.entities.Cache(key = key, value = "B-data"),
                io.legado.app.data.entities.Cache(key = keyA, value = "A-data"))
            val scenario = ActivityScenario.launchActivityForResult<io.legado.app.ui.rss.source.edit.RssSourceEditActivity>(
                Intent(context, io.legado.app.ui.rss.source.edit.RssSourceEditActivity::class.java).putExtra("sourceUrl", from)
            ).also { host = it }
            await {
                var ready = false
                scenario.onActivity { activity ->
                    val list = activity.findViewById<RecyclerView>(R.id.recycler_view)
                    val adapter = list.adapter as? io.legado.app.ui.rss.source.edit.RssSourceEditAdapter ?: return@onActivity
                    val pos = adapter.editEntities.indexOfFirst { it.key == "sourceUrl" }
                    if (pos < 0 || !activity.window.decorView.hasWindowFocus()) return@onActivity
                    val holder = list.findViewHolderForAdapterPosition(pos) as? io.legado.app.ui.rss.source.edit.RssSourceEditAdapter.EditTextViewHolder
                    if (holder == null) {
                        list.scrollToPosition(pos)
                    } else if (adapter.editEntities[pos].value == from) {
                        holder.binding.editText.setText(to)
                        ready = adapter.editEntities[pos].value == to
                    }
                }
                ready
            }
            fun save() {
                onView(withId(R.id.menu_save)).perform(click())
                if (mode != "feed") {
                    onView(withText(R.string.overwrite_book_source_confirm)).inRoot(isDialog()).check(matches(isDisplayed()))
                }
            }
            save()
            if (mode == "accept") {
                SystemClock.sleep(350)
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    File(context.getExternalFilesDir("ui-regression"), "rss-confirm.png").outputStream().use {
                        assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { bitmap.recycle() }
                onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
                instrumentation.waitForIdleSync()
                assertEquals("Source A", dao.getByKey(from)?.sourceName)
                assertEquals("Source B", dao.getByKey(to)?.sourceName)
                assertEquals("A-data", cache.get(keyA)?.value)
                assertEquals("B-data", cache.get(key)?.value)
                save()
            }
            if (mode == "original") dao.insert(a.copy(ruleArticles = "changed-during-confirmation"))
            if (mode == "rollback") {
                sql.execSQL("CREATE TRIGGER $trigger BEFORE INSERT ON rssSources WHEN NEW.sourceUrl = '$to' BEGIN SELECT RAISE(ABORT, 'intentional-write-rejection'); END")
            }
            if (mode == "stale") {
                dao.insert(b.copy(sourceName = "Replacement C", lastUpdateTime = b.lastUpdateTime + 10100))
            }
            if (mode == "sameLabel") {
                dao.insert(b.copy(ruleArticles = "tag.article"))
            }
            if (mode != "feed") {
                onView(withText(R.string.overwrite_book_source_confirm)).inRoot(isDialog()).perform(click())
            }
            if (mode == "original" || mode == "rollback" || mode == "stale" || mode == "sameLabel") {
                SystemClock.sleep(1500)
                instrumentation.waitForIdleSync()
                if (mode == "original") assertEquals("changed-during-confirmation", dao.getByKey(from)?.ruleArticles)
                val actual = listOf(dao.getByKey(from)?.sourceName, dao.getByKey(to)?.sourceName,
                    cache.get(keyA)?.value, cache.get(key)?.value)
                assertEquals(mode, listOf("Source A", if (mode == "stale") "Replacement C" else "Source B", "A-data", "B-data"), actual)
                if (mode == "stale" || mode == "sameLabel") {
                    val expectedName = if (mode == "stale") "Replacement C" else "Source B"
                    onView(withText(context.getString(R.string.overwrite_book_source_message, "Source A", expectedName)))
                        .inRoot(isDialog()).check(matches(isDisplayed()))
                    onView(withText(R.string.cancel)).inRoot(isDialog()).perform(click())
                    assertEquals(expectedName, dao.getByKey(to)?.sourceName)
                }
            } else {
                await { dao.getByKey(to)?.sourceName == "Source A" }
                assertNull(dao.getByKey(from))
                assertNull(cache.get(keyA))
                if (mode == "feed") assertEquals("B-data", cache.get(key)?.value)
                else assertEquals("B-data", cache.get(key)?.value)
                await { scenario.state == androidx.lifecycle.Lifecycle.State.DESTROYED }
                assertEquals(android.app.Activity.RESULT_OK, scenario.result.resultCode)
            }
        } finally {
            sql.execSQL("DROP TRIGGER IF EXISTS $trigger")
            instrumentation.runOnMainSync {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<io.legado.app.ui.rss.source.edit.RssSourceEditActivity>().filter { it.intent.getStringExtra("sourceUrl") == from }
                    .forEach { activity ->
                        val adapter = activity.findViewById<RecyclerView>(R.id.recycler_view).adapter as? io.legado.app.ui.rss.source.edit.RssSourceEditAdapter
                        adapter?.editEntities?.find { it.key == "sourceUrl" }?.value = from
                    }
            }
            host?.close()
            dao.delete(from)
            dao.delete(to)
            appDb.bookSourceDao.delete(to)
            cache.delete(key)
            cache.delete(keyA)
            LocalConfig.edit().apply {
                if (savedHelpVersion == null) remove("ruleHelpVersion") else putInt("ruleHelpVersion", savedHelpVersion)
            }.commit()
        }
    }

    @Test fun oversizedJsLibOpensFromItsSourceFieldAndSavesWithoutLosingText() {
        val url = "https://large-jslib-${UUID.randomUUID()}.invalid"
        // SQLite's UTF-16 binding consumes a leading BOM before the editor ever sees it.
        val prefix = "// \uFEFF\nconst message = '中文 🌍';\n/*\n"
        val suffix = "\n*/\n"
        val line = "jsLib 中文 🌍 payload\n"
        val script = (prefix + line.repeat((272_508 - prefix.length - suffix.length) / line.length))
            .padEnd(272_508 - suffix.length, 'x') + suffix
        val insertion = script.indexOf("payload")
        val marker = "已修改 🌍 "
        val edited = script.substring(0, insertion) + marker + script.substring(insertion)
        val savedHelpVersion = if (LocalConfig.contains("ruleHelpVersion")) LocalConfig.getInt("ruleHelpVersion", 0) else null
        var host: ActivityScenario<BookSourceEditActivity>? = null
        var editorActivity: CodeEditActivity? = null
        var inputPath: String? = null
        try {
            assertEquals(272_508, script.length)
            LocalConfig.ruleHelpVersionIsLast
            appDb.bookSourceDao.insert(BookSource(bookSourceUrl = url, bookSourceName = "Large jsLib", jsLib = script))
            assertEquals(script, appDb.bookSourceDao.getBookSource(url)?.jsLib)
            val sourceScenario = ActivityScenario.launch<BookSourceEditActivity>(
                Intent(context, BookSourceEditActivity::class.java).putExtra("sourceUrl", url)
            ).also { host = it }
            var fieldPosition = -1
            await {
                var ready = false
                sourceScenario.onActivity { activity ->
                    val adapter = activity.findViewById<RecyclerView>(R.id.recycler_view).adapter as BookSourceEditAdapter
                    fieldPosition = adapter.editEntities.indexOfFirst { it.key == "jsLib" }
                    ready = fieldPosition >= 0 && activity.window.decorView.hasWindowFocus()
                }
                ready
            }
            sourceScenario.onActivity { it.findViewById<RecyclerView>(R.id.recycler_view).scrollToPosition(fieldPosition) }
            await {
                var ready = false
                sourceScenario.onActivity {
                    ready = it.findViewById<RecyclerView>(R.id.recycler_view)
                        .findViewHolderForAdapterPosition(fieldPosition)?.itemView?.isShown == true
                }
                ready
            }
            onView(allOf(withId(R.id.editText), withTagKey(R.id.tag, equalTo("jsLib")))).perform(click())
            var webView: WebView? = null
            var editorState = "Editor activity has not resumed"
            await(message = { editorState }) {
                var ready = false
                instrumentation.runOnMainSync {
                    editorActivity = ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<CodeEditActivity>().firstOrNull()
                    editorActivity?.let { activity ->
                        inputPath = activity.intent.getStringExtra("textFile")
                        webView = activity.findViewById<ViewGroup>(R.id.editorContainer).children.filterIsInstance<WebView>().singleOrNull()
                        val model = ViewModelProvider(activity)[CodeEditViewModel::class.java]
                        val save = activity.findViewById<View>(R.id.menu_save)
                        editorState = "WebView shown=${webView?.isShown}, size=${webView?.width}x${webView?.height}, " +
                            "save enabled=${save?.isEnabled}, writable=${model.writable}, " +
                            "initial=${model.initialText.length}/${model.initialText == script}, " +
                            "draft=${model.editorDraft?.text?.length}/${model.editorDraft?.text == script}"
                        ready = webView?.isShown == true && webView!!.width > 0 && webView!!.height > 0 &&
                            save?.isEnabled == true && model.editorDraft?.text == script
                    }
                }
                ready
            }
            instrumentation.runOnMainSync {
                assertFalse(editorActivity!!.intent.hasExtra("text"))
                assertTrue(editorActivity!!.intent.getBooleanExtra("useTextFile", false))
                assertFalse(editorActivity!!.findViewById<CodeEditor>(R.id.editText).isShown)
            }
            assertNotNull("Large jsLib must enter the editor through a transfer file", inputPath)
            assertEquals(script, CodeTextTransfer.read(context, inputPath!!))
            val displayed = AtomicReference<String>()
            instrumentation.runOnMainSync {
                webView!!.evaluateJavascript(
                    "JSON.stringify({text:editor.value,foreground:getComputedStyle(editor).color," +
                        "background:getComputedStyle(editor).backgroundColor})", displayed::set,
                )
            }
            await { displayed.get() != null }
            val page = GSON.fromJson(GSON.fromJson(displayed.get(), String::class.java), JsonObject::class.java)
            assertEquals(script, page["text"].asString)
            val colors = listOf("foreground", "background").map { key ->
                val css = page[key].asString
                assertTrue("Expected an opaque editor color: $css", css.startsWith("rgb("))
                val rgb = Regex("\\d+").findAll(css).map { it.value.toInt() }.toList()
                Color.rgb(rgb[0], rgb[1], rgb[2])
            }
            assertTrue("Editor colors lack contrast: ${page["foreground"]} on ${page["background"]}",
                ColorUtils.calculateContrast(colors[0], colors[1]) >= 4.5)
            instrumentation.runOnMainSync {
                webView!!.evaluateJavascript(
                    "editor.setRangeText(${GSON.toJson(marker)}, $insertion, $insertion, 'end');" +
                        "editor.dispatchEvent(new Event('input'));", null,
                )
            }
            await {
                var ready = false
                instrumentation.runOnMainSync {
                    ready = ViewModelProvider(editorActivity!!)[CodeEditViewModel::class.java].editorDraft?.let {
                        it.text == edited && it.cursorPosition == insertion + marker.length && it.dirty
                    } == true
                }
                ready
            }
            onView(withId(R.id.menu_save)).perform(click())
            await {
                var ready = false
                sourceScenario.onActivity { activity ->
                    val adapter = activity.findViewById<RecyclerView>(R.id.recycler_view).adapter as BookSourceEditAdapter
                    ready = activity.window.decorView.hasWindowFocus() &&
                        adapter.editEntities.single { it.key == "jsLib" }.value == edited
                }
                ready
            }
            assertFalse("The source editor must delete the consumed input file", File(inputPath!!).exists())
            onView(withId(R.id.menu_save)).perform(click())
            await { appDb.bookSourceDao.getBookSource(url)?.jsLib == edited }
            assertEquals(edited, appDb.bookSourceDao.getBookSource(url)?.jsLib)
        } catch (failure: Throwable) {
            runCatching {
                instrumentation.uiAutomation.takeScreenshot()?.let { bitmap ->
                    try {
                        File(context.getExternalFilesDir("ui-regression"), "oversized-jslib-failure.png")
                            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    } finally { bitmap.recycle() }
                }
            }.onFailure(failure::addSuppressed)
            throw failure
        } finally {
            instrumentation.runOnMainSync {
                editorActivity?.takeUnless { it.isFinishing || it.isDestroyed }?.let {
                    ViewModelProvider(it)[CodeEditViewModel::class.java].writable = false
                    it.finish()
                }
                val monitor = ActivityLifecycleMonitorRegistry.getInstance()
                listOf(Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED)
                    .flatMap(monitor::getActivitiesInStage).filterIsInstance<BookSourceEditActivity>()
                    .filter { it.intent.getStringExtra("sourceUrl") == url && !it.isFinishing && !it.isDestroyed }
                    .forEach { activity ->
                        val adapter = activity.findViewById<RecyclerView>(R.id.recycler_view).adapter as? BookSourceEditAdapter
                        adapter?.editEntities?.find { it.key == "jsLib" }?.let {
                            ViewModelProvider(activity)[BookSourceEditViewModel::class.java].bookSource?.jsLib = it.value
                        }
                    }
            }
            host?.close()
            CodeTextTransfer.delete(context, inputPath)
            appDb.bookSourceDao.delete(url)
            LocalConfig.edit().apply {
                if (savedHelpVersion == null) remove("ruleHelpVersion") else putInt("ruleHelpVersion", savedHelpVersion)
            }.commit()
        }
    }

    @Test fun sourcePreviewEditsReturnToTheSameBookAndRssCandidateWithoutLosingLongCode() {
        val id = UUID.randomUUID().toString()
        val script = "// 中文 🌍 original draft\n".repeat(2_000)
        val savedReplacement = AppConfig.importReplaceSource
        val rule = ReplaceRule(name = "Preview editor $id", pattern = "#edited",
            replacement = "#edited-once", isRegex = false, scopeSource = true, scopeContent = false)
        appDb.replaceRuleDao.insert(rule)
        try {
            for ((rss, replacements) in listOf(false to false, true to false, false to true, true to true)) {
                AppConfig.importReplaceSource = replacements
                val urls = listOf("https://preview-$id.invalid/first", "https://preview-$id.invalid/second")
                val sources = if (rss) urls.mapIndexed { index, url ->
                    RssSource(sourceUrl = url, sourceName = "Preview $index", jsLib = script, ruleArticles = "article")
                } else urls.mapIndexed { index, url ->
                    BookSource(bookSourceUrl = url, bookSourceName = "Preview $index", jsLib = script,
                        searchUrl = "/search", ruleSearch = SearchRule(bookList = "article", name = "text"))
                }
                val file = File(context.cacheDir, "preview-editor-$id-$rss.json").apply {
                    writeText(GSON.toJson(sources))
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileProvider", file)
                val intent = Intent(context, FileAssociationActivity::class.java).apply {
                    action = Intent.ACTION_SEND
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(file.name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                var editorActivity: CodeEditActivity? = null
                try {
                    ActivityScenario.launch<FileAssociationActivity>(intent).use { host ->
                        var parent: DialogFragment? = null
                        await {
                            host.onActivity { activity ->
                                parent = activity.supportFragmentManager.fragments.filterIsInstance<DialogFragment>()
                                    .find { if (rss) it is ImportRssSourceDialog else it is ImportBookSourceDialog }
                            }
                            var ready = false
                            instrumentation.runOnMainSync {
                                ready = parent?.view?.findViewById<RecyclerView>(R.id.recycler_view)
                                    ?.adapter?.itemCount == 2 && parent?.dialog?.window?.decorView?.hasWindowFocus() == true
                            }
                            ready
                        }
                        instrumentation.runOnMainSync {
                            val list = parent!!.requireView().findViewById<RecyclerView>(R.id.recycler_view)
                            checkNotNull(list.findViewHolderForAdapterPosition(1)).itemView
                                .findViewById<View>(R.id.tv_open).performClick()
                        }
                        var preview: CodeDialog? = null
                        await {
                            var ready = false
                            instrumentation.runOnMainSync {
                                preview = parent!!.childFragmentManager.fragments.filterIsInstance<CodeDialog>().firstOrNull()
                                ready = preview?.dialog?.window?.decorView?.hasWindowFocus() == true
                            }
                            ready
                        }
                        var original = ""
                        instrumentation.runOnMainSync {
                            assertEquals("1", preview!!.requestId)
                            original = preview!!.currentOriginalCode()
                            preview!!.setReplaceRuleRefreshPending(true)
                            assertFalse(preview!!.binding.toolBar.menu.findItem(R.id.menu_fullscreen_edit).isEnabled)
                            preview!!.setReplaceRuleRefreshPending(false)
                            assertEquals(replacements, preview!!.binding.cbSourceReplacementPreview.isChecked)
                            assertTrue(preview!!.binding.toolBar.menu.findItem(R.id.menu_save).isVisible)
                        }
                        onView(withId(R.id.menu_fullscreen_edit)).inRoot(isDialog()).perform(click())
                        var inputPath: String? = null
                        await {
                            var ready = false
                            instrumentation.runOnMainSync {
                                editorActivity = ActivityLifecycleMonitorRegistry.getInstance()
                                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<CodeEditActivity>().firstOrNull()
                                val editor = editorActivity?.findViewById<CodeEditor>(R.id.editText)
                                ready = editor != null && editor.text.toString() == original && editor.isShown && editor.isEditable
                                if (ready) {
                                    inputPath = editorActivity!!.intent.getStringExtra("textFile")
                                    assertFalse(editorActivity!!.intent.hasExtra("text"))
                                    assertFalse(editorActivity!!.intent.getBooleanExtra("readOnly", false))
                                }
                            }
                            ready
                        }
                        assertNotNull("Long previews must use the actual transfer file", inputPath)
                        assertEquals(original, CodeTextTransfer.read(context, inputPath!!))
                        val insertion = original.indexOf(urls[1]) + urls[1].length
                        assertTrue(insertion > urls[1].length)
                        val edited = original.substring(0, insertion) + "#edited" + original.substring(insertion)
                        instrumentation.runOnMainSync {
                            val editor = editorActivity!!.findViewById<CodeEditor>(R.id.editText)
                            editor.text.replace(insertion, insertion, "#edited")
                            val position = editor.cursor.indexer.getCharPosition(insertion + "#edited".length)
                            editor.setSelection(position.line, position.column)
                            assertEquals(edited, editor.text.toString())
                            assertEquals(insertion + "#edited".length, editor.cursor.left)
                        }
                        val beforeRecreation = editorActivity
                        instrumentation.runOnMainSync { editorActivity!!.recreate() }
                        var recreationState = "No resumed editor"
                        await(message = { "Editor draft restoration: $recreationState" }) {
                            var ready = false
                            instrumentation.runOnMainSync {
                                editorActivity = ActivityLifecycleMonitorRegistry.getInstance()
                                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<CodeEditActivity>().firstOrNull()
                                val editor = editorActivity?.findViewById<CodeEditor>(R.id.editText)
                                recreationState = "newActivity=${editorActivity !== beforeRecreation}, " +
                                    "editable=${editor?.isEditable}, textMatches=${editor?.text?.toString() == edited}, " +
                                    "length=${editor?.text?.length}/${edited.length}, " +
                                    "cursor=${editor?.cursor?.left}/${insertion + "#edited".length}"
                                ready = editorActivity !== beforeRecreation && editor != null && editor.isEditable &&
                                    editor.text.toString() == edited && editor.cursor.left == insertion + "#edited".length
                            }
                            ready
                        }
                        onView(withId(R.id.menu_save)).perform(click())
                        await {
                            var ready = false
                            instrumentation.runOnMainSync {
                                val expected = if (replacements) edited.replace("#edited", "#edited-once") else edited
                                ready = preview!!.currentOriginalCode() == edited &&
                                    preview!!.binding.codeView.text.toString() == expected &&
                                    preview!!.dialog?.window?.decorView?.hasWindowFocus() == true &&
                                    preview!!.binding.toolBar.menu.findItem(R.id.menu_fullscreen_edit).isEnabled
                                if (ready) {
                                    assertEquals(replacements, preview!!.binding.cbSourceReplacementPreview.isChecked)
                                    assertTrue(preview!!.binding.toolBar.menu.findItem(R.id.menu_save).isVisible)
                                }
                            }
                            ready
                        }
                        assertFalse("The input transfer file must be removed after return", File(inputPath!!).exists())
                        instrumentation.waitForIdleSync()
                        checkNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
                            try {
                                File(context.getExternalFilesDir("ui-regression"), "source-preview-editor-return-$rss-$replacements.png")
                                    .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                            } finally { bitmap.recycle() }
                        }
                        // Discard a second edit: only the cursor may return, never the discarded draft.
                        onView(withId(R.id.menu_fullscreen_edit)).inRoot(isDialog()).perform(click())
                        await {
                            var ready = false
                            instrumentation.runOnMainSync {
                                editorActivity = ActivityLifecycleMonitorRegistry.getInstance()
                                    .getActivitiesInStage(Stage.RESUMED).filterIsInstance<CodeEditActivity>().firstOrNull()
                                val editor = editorActivity?.findViewById<CodeEditor>(R.id.editText)
                                ready = editor?.text?.toString() == edited && editor.isEditable
                            }
                            ready
                        }
                        instrumentation.runOnMainSync {
                            editorActivity!!.findViewById<CodeEditor>(R.id.editText).text.replace(insertion, insertion, "discarded")
                            editorActivity!!.finish()
                        }
                        onView(withText(R.string.no)).inRoot(isDialog()).perform(click())
                        await {
                            var ready = false
                            instrumentation.runOnMainSync {
                                ready = preview!!.dialog?.window?.decorView?.hasWindowFocus() == true &&
                                    preview!!.binding.toolBar.menu.findItem(R.id.menu_fullscreen_edit).isEnabled
                                if (ready) assertEquals(edited, preview!!.currentOriginalCode())
                            }
                            ready
                        }
                        if (replacements) {
                            // A malformed draft stays editable; it must not overwrite the valid candidate.
                            val invalid = "] invalid source draft"
                            for (draft in listOf(invalid, edited)) {
                                onView(withId(R.id.menu_fullscreen_edit)).inRoot(isDialog()).perform(click())
                                await {
                                    var ready = false
                                    instrumentation.runOnMainSync {
                                        editorActivity = ActivityLifecycleMonitorRegistry.getInstance()
                                            .getActivitiesInStage(Stage.RESUMED).filterIsInstance<CodeEditActivity>().firstOrNull()
                                        val editor = editorActivity?.findViewById<CodeEditor>(R.id.editText)
                                        ready = editor != null && editor.isEditable && editor.hasWindowFocus()
                                    }
                                    ready
                                }
                                instrumentation.runOnMainSync {
                                    val editor = editorActivity!!.findViewById<CodeEditor>(R.id.editText)
                                    editor.text.replace(0, editor.text.length, draft)
                                }
                                onView(withId(R.id.menu_save)).perform(click())
                                await {
                                    var ready = false
                                    instrumentation.runOnMainSync {
                                        ready = preview!!.currentOriginalCode() == draft &&
                                            preview!!.dialog?.window?.decorView?.hasWindowFocus() == true &&
                                            preview!!.binding.toolBar.menu.findItem(R.id.menu_fullscreen_edit).isEnabled
                                        if (ready) {
                                            val expected = if (draft == invalid) draft else edited.replace("#edited", "#edited-once")
                                            assertEquals(expected, preview!!.binding.codeView.text.toString())
                                            val raw = if (rss) ViewModelProvider(parent!!)[ImportRssSourceViewModel::class.java].originalSourceJson(1)
                                                else ViewModelProvider(parent!!)[ImportBookSourceViewModel::class.java].originalSourceJson(1)
                                            assertEquals(edited, raw)
                                        }
                                    }
                                    ready
                                }
                            }
                        }
                        onView(withId(R.id.menu_save)).inRoot(isDialog()).perform(click())
                        val expectedUrl = urls[1] + if (replacements) "#edited-once" else "#edited"
                        await {
                            var ready = false
                            instrumentation.runOnMainSync {
                                if (rss) {
                                    val actual = ViewModelProvider(parent!!)[ImportRssSourceViewModel::class.java].allSources
                                    ready = actual.size == 2 && actual[1].sourceUrl == expectedUrl
                                    if (ready) { assertEquals(urls[0], actual[0].sourceUrl); assertEquals(script, actual[1].jsLib) }
                                } else {
                                    val actual = ViewModelProvider(parent!!)[ImportBookSourceViewModel::class.java].allSources
                                    ready = actual.size == 2 && actual[1].bookSourceUrl == expectedUrl
                                    if (ready) { assertEquals(urls[0], actual[0].bookSourceUrl); assertEquals(script, actual[1].jsLib) }
                                }
                            }
                            ready
                        }
                        if (rss && !replacements) {
                            val derived = edited.replace("#edited", "#replacement-only")
                            val readOnlyPreview = CodeDialog(edited, false, "1", derived, showAlternate = true)
                            instrumentation.runOnMainSync {
                                readOnlyPreview.show(parent!!.childFragmentManager, "readonly-editor-entry")
                            }
                            await {
                                var ready = false
                                instrumentation.runOnMainSync {
                                    ready = readOnlyPreview.dialog?.window?.decorView?.hasWindowFocus() == true
                                }
                                ready
                            }
                            instrumentation.runOnMainSync {
                                assertTrue(readOnlyPreview.binding.cbSourceReplacementPreview.isChecked)
                                assertFalse(readOnlyPreview.binding.toolBar.menu.findItem(R.id.menu_save).isVisible)
                            }
                            onView(withId(R.id.menu_fullscreen_edit)).inRoot(isDialog()).perform(click())
                            await {
                                var ready = false
                                instrumentation.runOnMainSync {
                                    editorActivity = ActivityLifecycleMonitorRegistry.getInstance()
                                        .getActivitiesInStage(Stage.RESUMED).filterIsInstance<CodeEditActivity>().firstOrNull()
                                    val editor = editorActivity?.findViewById<CodeEditor>(R.id.editText)
                                    ready = editor != null && editor.text.toString() == derived && !editor.isEditable
                                }
                                ready
                            }
                            instrumentation.runOnMainSync { editorActivity!!.finish() }
                            await {
                                var ready = false
                                instrumentation.runOnMainSync {
                                    ready = readOnlyPreview.dialog?.window?.decorView?.hasWindowFocus() == true
                                    if (ready) assertEquals(edited, readOnlyPreview.currentOriginalCode())
                                }
                                ready
                            }
                            instrumentation.runOnMainSync { readOnlyPreview.dismiss() }
                        }
                    }
                } finally {
                    instrumentation.runOnMainSync { editorActivity?.takeUnless { it.isFinishing }?.finish() }
                    file.delete()
                }
            }
        } finally {
            AppConfig.importReplaceSource = savedReplacement
            appDb.replaceRuleDao.delete(rule)
        }
    }

    @Test fun fileBackedReplacementPreviewIsReadOnlyInTheFullEditor() {
        val code = "// replacement preview 中文 🌍\n".repeat(1_000)
        val path = CodeTextTransfer.write(context, code)
        try {
            scenario = ActivityScenario.launchActivityForResult(Intent(context, CodeEditActivity::class.java).apply {
                putExtra("textFile", path)
                putExtra("useTextFile", true)
                putExtra("readOnly", true)
            })
            awaitEditor { it.isShown && it.text.toString() == code }
            withEditor { assertFalse(it.isEditable) }
            scenario!!.onActivity { it.finish() }
            assertEquals(Activity.RESULT_CANCELED, scenario!!.result.resultCode)
            assertEquals(code, CodeTextTransfer.read(context, path))
        } finally {
            CodeTextTransfer.delete(context, path)
        }
    }

    @Test fun safeEditorRetainsItsEditedDraftAndCursorAcrossRecreation() {
        val code = "\uFEFF// 中文 🌍\r\n" + "a" + "\u0301".repeat(12) + "\r\noriginal"
        val edited = code.replace("\r\n", "\n") + " 已修改"
        val cursor = edited.length - 2
        scenario = ActivityScenario.launchActivityForResult(Intent(context, CodeEditActivity::class.java).apply {
            putExtra("text", code)
            putExtra("useTextFile", true)
        })
        await {
            var ready = false
            scenario!!.onActivity { ready = ViewModelProvider(it)[CodeEditViewModel::class.java].editorDraft?.text == code }
            ready
        }
        scenario!!.onActivity { activity ->
            activity.findViewById<ViewGroup>(R.id.editorContainer).children.filterIsInstance<WebView>().single().evaluateJavascript(
                "editor.value = ${GSON.toJson(edited)}; editor.setSelectionRange($cursor, $cursor);" +
                    "editor.dispatchEvent(new Event('input'));", null,
            )
        }
        await {
            var ready = false
            scenario!!.onActivity {
                ready = ViewModelProvider(it)[CodeEditViewModel::class.java].editorDraft?.let { draft -> draft.text == edited && draft.cursorPosition == cursor } == true
            }
            ready
        }
        scenario!!.recreate()
        await {
            var ready = false
            scenario!!.onActivity {
                ready = ViewModelProvider(it)[CodeEditViewModel::class.java].editorDraft?.text == edited &&
                    it.findViewById<ViewGroup>(R.id.editorContainer).children.filterIsInstance<WebView>().any { web -> web.isShown }
            }
            ready
        }
        val restored = AtomicReference<String>()
        await {
            scenario!!.onActivity {
                it.findViewById<ViewGroup>(R.id.editorContainer).children.filterIsInstance<WebView>().single().evaluateJavascript(
                    "window.__getEditorState && window.__getEditorState();", restored::set,
                )
            }
            SafeEditorResultCodec.decode(restored.get())?.let { it.text == edited && it.cursorPosition == cursor && it.dirty } == true
        }
        onView(withId(R.id.menu_save)).perform(click())
        assertEquals(Activity.RESULT_OK, scenario!!.result.resultCode)
        assertEquals(edited, scenario!!.result.resultData.getStringExtra("text"))
        assertEquals(cursor, scenario!!.result.resultData.getIntExtra("cursorPosition", -1))
    }

    @Test fun nativePreviewTypesLongCodeWithoutRunningUnusedCompletion() {
        launchEditor()
        val code = "{\"jsLib\":\"" + "var value = '中文'; ".repeat(12_000) + "\"}"
        val dialog = CodeDialog(code, disableEdit = false)
        val timings = linkedMapOf<String, Long>()
        var tokenCalls = 0
        scenario!!.onActivity { dialog.show(it.supportFragmentManager, "native-input-cost") }
        try {
            await {
                var ready = false
                instrumentation.runOnMainSync { ready = dialog.dialog?.window?.decorView?.hasWindowFocus() == true }
                ready
            }
            instrumentation.runOnMainSync {
                dialog.binding.codeView.setTokenizer(object : MultiAutoCompleteTextView.Tokenizer {
                    override fun findTokenStart(text: CharSequence, cursor: Int): Int {
                        tokenCalls++
                        return KeywordTokenizer().findTokenStart(text, cursor)
                    }
                    override fun findTokenEnd(text: CharSequence, cursor: Int) = text.length
                    override fun terminateToken(text: CharSequence) = text
                })
                assertNull(dialog.binding.codeView.adapter)
                assertFalse("Code preview must not invoke prose spell checking", dialog.binding.codeView.isSuggestionsEnabled)
                assertFalse("Code preview must not run EmojiCompat over the whole document", dialog.binding.codeView.isEmojiCompatEnabled)
            }
            val focusStart = SystemClock.uptimeMillis()
            onView(withId(R.id.code_view)).inRoot(isDialog()).perform(click())
            await {
                var visible = false
                instrumentation.runOnMainSync {
                    visible = ViewCompat.getRootWindowInsets(dialog.binding.codeView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                visible
            }
            timings["focusAndImeMs"] = SystemClock.uptimeMillis() - focusStart
            val offset = code.length - 2
            val frame = CountDownLatch(1)
            val inputStart = SystemClock.uptimeMillis()
            instrumentation.runOnMainSync {
                val view = dialog.binding.codeView
                val selectionStart = SystemClock.uptimeMillis()
                view.setSelection(offset)
                timings["selectionMs"] = SystemClock.uptimeMillis() - selectionStart
                assertTrue(view.isHardwareAccelerated)
                view.viewTreeObserver.registerFrameCommitCallback { frame.countDown() }
                assertTrue(checkNotNull(view.onCreateInputConnection(EditorInfo())).commitText("中", 1))
                view.postInvalidateOnAnimation()
            }
            assertTrue("The typed character never reached a committed frame", frame.await(10, TimeUnit.SECONDS))
            timings["inputAndFrameMs"] = SystemClock.uptimeMillis() - inputStart
            instrumentation.runOnMainSync {
                assertEquals(code.substring(0, offset) + "中" + code.substring(offset), dialog.currentOriginalCode())
                assertEquals(0, tokenCalls)
            }
            val artifacts = checkNotNull(context.getExternalFilesDir("ui-regression"))
            File(artifacts, "native-preview-input.txt").writeText("characters=${code.length}\ntokenCalls=$tokenCalls\n$timings\n")
            checkNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
                try { File(artifacts, "native-preview-input.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                finally { bitmap.recycle() }
            }
            assertTrue("Typing still stalls the native preview: $timings", timings.getValue("inputAndFrameMs") < 1_000)
            instrumentation.runOnMainSync {
                val view = dialog.binding.codeView
                view.setAdapter(ArrayAdapter(context, android.R.layout.simple_list_item_1, listOf("target")))
                view.setText("prefix target")
                view.setSelection(view.length())
                assertTrue(view.enoughToFilter())
                assertFalse("Code completion must not enable prose spell checking", view.isSuggestionsEnabled)
                assertTrue("An installed completion adapter must still tokenize", tokenCalls > 0)
                view.dismissDropDown()
            }
        } finally {
            instrumentation.runOnMainSync { dialog.dismissAllowingStateLoss() }
        }
    }

    @Test fun nativePreviewReportsActualAccessibilityPayloadDuringRepeatedDeletion() {
        launchEditor()
        var expected = "{\"jsLib\":\"" + "var value = '中文'; ".repeat(4_500) + "\"}"
        val dialog = CodeDialog(expected, disableEdit = false)
        val report = StringBuilder("characters=${expected.length}\n")
        val artifacts = checkNotNull(context.getExternalFilesDir("ui-regression"))
        scenario!!.onActivity { dialog.show(it.supportFragmentManager, "native-accessibility-cost") }
        try {
            await {
                var ready = false
                instrumentation.runOnMainSync { ready = dialog.dialog?.window?.decorView?.hasWindowFocus() == true }
                ready
            }
            onView(withId(R.id.code_view)).inRoot(isDialog()).perform(click())
            await {
                var visible = false
                instrumentation.runOnMainSync {
                    visible = ViewCompat.getRootWindowInsets(dialog.binding.codeView)
                        ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                }
                visible
            }
            assertTrue(context.getSystemService(AccessibilityManager::class.java).isEnabled)
            repeat(4) { iteration ->
                val before = expected
                val cursor = before.length - 2
                val frame = CountDownLatch(1)
                var editMs = 0L
                var committedAt = 0L
                instrumentation.runOnMainSync { dialog.binding.codeView.setSelection(cursor) }
                val started = SystemClock.uptimeMillis()
                val event = instrumentation.uiAutomation.executeAndWaitForEvent({
                    instrumentation.runOnMainSync {
                        val view = dialog.binding.codeView
                        assertTrue(view.isHardwareAccelerated)
                        view.viewTreeObserver.registerFrameCommitCallback {
                            committedAt = SystemClock.uptimeMillis()
                            frame.countDown()
                        }
                        val editStarted = SystemClock.uptimeMillis()
                        assertTrue(checkNotNull(view.onCreateInputConnection(EditorInfo())).deleteSurroundingText(1, 0))
                        editMs = SystemClock.uptimeMillis() - editStarted
                        view.postInvalidateOnAnimation()
                    }
                }, { received ->
                    received.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED &&
                        received.packageName?.toString() == context.packageName &&
                        received.fromIndex == cursor - 1 && received.removedCount == 1 && received.addedCount == 0
                }, 10_000)
                try {
                    assertTrue("Deleted text never reached a committed frame", frame.await(10, TimeUnit.SECONDS))
                    expected = before.removeRange(cursor - 1, cursor)
                    val parcel = Parcel.obtain()
                    val bytes = try { event.writeToParcel(parcel, 0); parcel.dataSize() } finally { parcel.recycle() }
                    report.append("delete=$iteration; parcelBytes=$bytes; beforeChars=${event.beforeText?.length}; " +
                        "textChars=${event.text.firstOrNull()?.length}; editMs=$editMs; frameMs=${committedAt - started}\n")
                    File(artifacts, "native-preview-accessibility.txt").writeText(report.toString())
                    assertEquals("Accessibility must retain the pre-edit text", before, event.beforeText?.toString())
                    assertEquals("Accessibility must expose the edited text", expected, event.text.single().toString())
                    instrumentation.runOnMainSync {
                        assertEquals(expected, dialog.currentOriginalCode())
                        assertEquals(cursor - 1, dialog.binding.codeView.selectionStart)
                        assertEquals(cursor - 1, dialog.binding.codeView.selectionEnd)
                    }
                } finally { event.recycle() }
            }
        } finally {
            File(artifacts, "native-preview-accessibility.txt").writeText(report.toString())
            instrumentation.runOnMainSync { dialog.dismissAllowingStateLoss() }
        }
    }


    @Test fun reportedRssPreviewMeasuresOpeningImeAndEditsWithItsActualIcon() {
        // Pin the reporter's public sample without executing any source JavaScript.
        val connection = java.net.URL("https://github.com/user-attachments/files/32066159/shareRssSource.json")
            .openConnection().apply { connectTimeout = 15_000; readTimeout = 15_000 }
        val bytes = connection.getInputStream().use { it.readBytes() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("0893a7bf2af946735d331d1e37acdf3aa3bf05f3b5beb45181f736e15509f9a9", digest)
        val rss = GSON.fromJson(bytes.toString(Charsets.UTF_8), Array<RssSource>::class.java).single()
        val actual = GSON.toJson(rss)
        val withoutIcon = GSON.toJson(rss.copy(sourceIcon = ""))
        launchEditor()
        val artifacts = checkNotNull(context.getExternalFilesDir("ui-regression"))
        val report = StringBuilder("sampleSha256=$digest\n")
        try {
            for ((label, code) in listOf("actual" to actual, "without-icon" to withoutIcon,
                "actual-unwrapped" to actual, "actual-monospace" to actual)) {
                val dialog = CodeDialog(code, disableEdit = false)
                var expected = code
                val opened = SystemClock.uptimeMillis()
                scenario!!.onActivity {
                    dialog.showNow(it.supportFragmentManager, "reported-rss-$label")
                    if (label == "actual-unwrapped") dialog.binding.codeView.setHorizontallyScrolling(true)
                    if (label == "actual-monospace") dialog.binding.codeView.typeface = android.graphics.Typeface.MONOSPACE
                }
                try {
                    await {
                        var ready = false
                        instrumentation.runOnMainSync {
                            ready = dialog.dialog?.window?.decorView?.hasWindowFocus() == true &&
                                dialog.binding.codeView.layout != null
                        }
                        ready
                    }
                    report.append("$label; characters=${code.length}; openMs=${SystemClock.uptimeMillis() - opened}\n")
                    instrumentation.runOnMainSync {
                        val view = dialog.binding.codeView
                        report.append("$label; breakStrategy=${view.breakStrategy}; hyphenation=${view.hyphenationFrequency}; lines=${view.lineCount}\n")
                    }
                    val focusStarted = SystemClock.uptimeMillis()
                    onView(withId(R.id.code_view)).inRoot(isDialog()).perform(click())
                    await {
                        var visible = false
                        instrumentation.runOnMainSync {
                            visible = ViewCompat.getRootWindowInsets(dialog.binding.codeView)
                                ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                        }
                        visible
                    }
                    report.append("$label; focusImeMs=${SystemClock.uptimeMillis() - focusStarted}\n")
                    for (offset in listOf(15, code.length / 2, code.length - 3)) {
                        val frame = CountDownLatch(1)
                        val started = SystemClock.uptimeMillis()
                        var editMs = 0L
                        var selectionMs = 0L
                        val sampling = java.util.concurrent.atomic.AtomicBoolean(label == "actual" && offset == 15)
                        val stacks = HashMap<String, Int>()
                        val sampler = if (sampling.get()) kotlin.concurrent.thread(name = "preview-edit-sampler", isDaemon = true) {
                            while (sampling.get()) {
                                val stack = android.os.Looper.getMainLooper().thread.stackTrace.joinToString("\n")
                                stacks[stack] = (stacks[stack] ?: 0) + 1
                                Thread.sleep(5)
                            }
                        } else null
                        try {
                            instrumentation.runOnMainSync {
                                val view = dialog.binding.codeView
                                val selectStarted = SystemClock.uptimeMillis()
                                view.setSelection(offset)
                                selectionMs = SystemClock.uptimeMillis() - selectStarted
                                view.viewTreeObserver.registerFrameCommitCallback { frame.countDown() }
                                val input = checkNotNull(view.onCreateInputConnection(EditorInfo()))
                                val editStarted = SystemClock.uptimeMillis()
                                assertTrue(input.commitText("x", 1))
                                editMs = SystemClock.uptimeMillis() - editStarted
                                view.postInvalidateOnAnimation()
                            }
                        } finally {
                            sampling.set(false)
                            sampler?.join(5_000)
                            if (sampler != null) {
                                assertFalse("Main-thread sampler stopped", sampler.isAlive)
                                File(artifacts, "reported-rss-edit-stacks.txt").writeText(
                                    stacks.entries.sortedByDescending { it.value }
                                        .joinToString("\n\n") { "samples=${it.value}\n${it.key}" })
                            }
                        }
                        assertTrue("$label input did not commit a frame", frame.await(15, TimeUnit.SECONDS))
                        expected = expected.substring(0, offset) + "x" + expected.substring(offset)
                        instrumentation.runOnMainSync {
                            assertEquals(expected, dialog.currentOriginalCode())
                            assertEquals(offset + 1, dialog.binding.codeView.selectionEnd)
                        }
                        report.append("$label; offset=$offset; selectMs=$selectionMs; editMs=$editMs; frameMs=${SystemClock.uptimeMillis() - started}\n")
                        val deleteStarted = SystemClock.uptimeMillis()
                        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DEL)
                        expected = expected.removeRange(offset, offset + 1)
                        await {
                            var matches = false
                            instrumentation.runOnMainSync { matches = dialog.currentOriginalCode() == expected }
                            matches
                        }
                        report.append("$label; offset=$offset; keyDeleteMs=${SystemClock.uptimeMillis() - deleteStarted}\n")
                    }
                    checkNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
                        try { File(artifacts, "reported-rss-$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
                        finally { bitmap.recycle() }
                    }
                } finally {
                    closeSoftKeyboard()
                    instrumentation.runOnMainSync { dialog.dismissAllowingStateLoss() }
                    instrumentation.waitForIdleSync()
                }
            }
        } finally { File(artifacts, "reported-rss-preview.txt").writeText(report.toString()) }
    }

    private fun launchEditor(readOnly: Boolean = false, forResult: Boolean = false, fileMode: Boolean = false) {
        val intent = Intent(context, CodeEditActivity::class.java).putExtra("title", "Code selection regression")
            .putExtra("useTextFile", fileMode)
        if (readOnly) {
            CacheManager.putMemory(cacheKey, source)
            intent.putExtra("cacheKey", cacheKey)
        } else {
            intent.putExtra("text", source)
        }
        scenario = if (forResult) ActivityScenario.launchActivityForResult(intent) else ActivityScenario.launch(intent)
        awaitEditor { it.isShown && it.width > 0 && it.text.toString() == source && it.hasFocus() }
        closeSoftKeyboard()
    }

    private fun selectFunction(native: Boolean = false) {
        withEditor { it.setSelectionRegion(1, 0, 4, 1, false) }
        awaitEditor { selection(it) == selectedText && actions(it).isEnabled && actions(it).isShowing }
        assertEditorToolbar()
        if (native) {
            dismissEditorToolbar()
            press(Tap.LONG, 2, 11)
            assertNativeMenu()
        }
    }

    private fun press(tap: Tap, line: Int, column: Int) {
        onView(withId(R.id.editText)).perform(GeneralClickAction(tap, { view ->
            val editor = view as CodeEditor
            val location = IntArray(2)
            editor.getLocationOnScreen(location)
            val point = floatArrayOf(location[0] + editor.getCharOffsetX(line, column) + editor.dpUnit,
                location[1] + editor.getCharOffsetY(line, column) - editor.rowHeight / 2f)
            val visible = Rect()
            assertTrue(editor.getGlobalVisibleRect(visible))
            assertTrue("Gesture must hit the visible editor at line $line, column $column",
                visible.contains(point[0].toInt(), point[1].toInt()))
            point
        }, Press.FINGER))
    }

    private fun editorPoint(line: Int, column: Int): FloatArray {
        var point = floatArrayOf()
        withEditor {
            val location = IntArray(2)
            it.getLocationOnScreen(location)
            point = floatArrayOf(location[0] + it.getCharOffsetX(line, column) + it.dpUnit,
                location[1] + it.getCharOffsetY(line, column) - it.rowHeight / 2f)
        }
        return point
    }

    @Suppress("DEPRECATION")
    private fun shareAndAssert(expected: String) {
        val chooser = AtomicReference<Intent?>()
        var shareButton: View? = null
        var touchTrace = ""
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                chooser.set(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            var native = false
            withEditor { native = !actions(it).isEnabled }
            if (native) {
                clickNativeAction(R.string.share)
            } else {
                // A visible PopupWindow view can precede its committed surface/input window.
                // Wait on the popup itself after switching back from Android's floating toolbar.
                val committed = CountDownLatch(1)
                withEditor { editor ->
                    val root = actions(editor).view.rootView
                    assertTrue(root.isHardwareAccelerated)
                    root.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
                    root.postInvalidateOnAnimation()
                }
                assertTrue("Share popup frame was not committed", committed.await(5, TimeUnit.SECONDS))
                instrumentation.uiAutomation.waitForIdle(500, 5_000)
                withEditor { editor ->
                    assertEquals(expected, selection(editor))
                    shareButton = actions(editor).view.findViewById(R.id.code_share_selection)
                    shareButton!!.setOnTouchListener { view, event ->
                        val location = IntArray(2)
                        view.getLocationOnScreen(location)
                        touchTrace += "${MotionEvent.actionToString(event.action)} " +
                            "screen=${event.rawX},${event.rawY} button=${location.toList()} " +
                            "size=${view.width}x${view.height} selected=${selection(editor)}; "
                        false
                    }
                }
                onView(withId(R.id.code_share_selection)).inRoot(isPlatformPopup()).perform(click())
            }
            await(message = {
                var state = ""
                withEditor { state = "selected=${selection(it)} showing=${actions(it).isShowing} " +
                    "enabled=${actions(it).isEnabled}; touches=$touchTrace" }
                runCatching { screenshot("code-selection-share-timeout") }
                "Share did not launch a chooser: $state"
            }) { chooser.get() != null }
            val send = chooser.get()!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals(expected, send.getStringExtra(Intent.EXTRA_TEXT))
            assertNotEquals(source, send.getStringExtra(Intent.EXTRA_TEXT))
        } finally {
            instrumentation.runOnMainSync { shareButton?.setOnTouchListener(null) }
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun actions(editor: CodeEditor) = editor.getComponent(EditorTextActionWindow::class.java)

    private fun dismissEditorToolbar() {
        lateinit var popup: View
        withEditor {
            popup = actions(it).view.rootView
            actions(it).dismiss()
        }
        await { !popup.isAttachedToWindow }
        // Popup removal reaches InputDispatcher asynchronously; do not inject into its stale window.
        // Accessibility idle alone does not synchronize the removed input window.
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
        instrumentation.uiAutomation.waitForIdle(500, 5_000)
    }

    private fun assertNativeMenu() {
        // Sora's image-button popup has no text labels. This checks the actual platform popup.
        onView(withText(android.R.string.copy)).inRoot(isPlatformPopup())
            .check(matches(isCompletelyDisplayed()))
        withEditor {
            assertFalse("The editor toolbar must not overlap Android's menu", actions(it).isShowing)
            assertFalse(actions(it).isEnabled)
        }
    }

    private fun assertEditorToolbar() {
        onView(withId(R.id.code_share_selection)).inRoot(isPlatformPopup())
            .check(matches(isCompletelyDisplayed()))
        withEditor {
            assertTrue(actions(it).isEnabled)
            assertTrue(actions(it).isShowing)
        }
        onView(withText(android.R.string.copy)).check(doesNotExist())
    }

    private fun assertNativeMenuClearOfTools() {
        val menuBounds = Rect()
        onView(withText(android.R.string.copy)).inRoot(isPlatformPopup()).check { view, failure ->
            if (failure != null) throw failure
            val nativeTextId = context.resources.getIdentifier("floating_toolbar_menu_item_text", "id", "android")
            assertEquals("The selection action must be rendered by Android", nativeTextId, view!!.id)
            val panel = view.parent.parent as View
            visibleScreenBounds(panel, menuBounds)
        }
        val toolBounds = Rect()
        onView(withId(R.id.recycler_view))
            .inRoot(withDecorView(hasDescendant(withId(R.id.recycler_view))))
            .check { view, failure ->
                if (failure != null) throw failure
                visibleScreenBounds(view!!, toolBounds)
            }
        assertFalse("Native menu $menuBounds overlaps keyboard tools $toolBounds", Rect.intersects(menuBounds, toolBounds))
        val keyboardBounds = Rect(toolBounds)
        scenario!!.onActivity { activity ->
            visibleScreenBounds(activity.findViewById(R.id.search_group), toolBounds)
            assertFalse("Native menu $menuBounds overlaps search tools $toolBounds", Rect.intersects(menuBounds, toolBounds))
        }
        File(context.getExternalFilesDir("ui-regression"), "code-selection-native-menu-bounds.txt")
            .appendText("menu=$menuBounds; keyboard=$keyboardBounds; search=$toolBounds\n")
    }

    private fun visibleScreenBounds(view: View, bounds: Rect) {
        // getGlobalVisibleRect is relative to this window's root, even for a PopupWindow.
        assertTrue(view.getGlobalVisibleRect(bounds))
        val origin = IntArray(2)
        view.rootView.getLocationOnScreen(origin)
        bounds.offset(origin[0], origin[1])
    }

    private fun dismissNativeMenu() {
        var native = false
        withEditor { native = !actions(it).isEnabled }
        // Exercise the real Back callback for native mode; Sora's nonmodal toolbar has no Back action.
        if (native) pressBack() else withEditor { actions(it).dismiss() }
        withEditor { assertTrue(it.isShown) }
    }

    private fun clickNativeAction(label: Int) {
        // Android keeps the overflow panel in the view tree while it is invisible.
        val visibleAction = allOf(withText(label), isDisplayed())
        try {
            onView(visibleAction).inRoot(isPlatformPopup()).check(matches(isCompletelyDisplayed()))
        } catch (_: NoMatchingViewException) {
            val overflow = context.resources.getIdentifier(
                "floating_toolbar_open_overflow_description", "string", "android"
            )
            assertNotEquals("Android's overflow accessibility label must exist", 0, overflow)
            onView(withContentDescription(context.getString(overflow))).inRoot(isPlatformPopup()).perform(click())
        }
        onView(visibleAction).inRoot(isPlatformPopup()).check(matches(isCompletelyDisplayed())).perform(click())
    }

    private fun selection(editor: CodeEditor) = editor.text.subSequence(editor.cursor.left, editor.cursor.right).toString()

    private fun withEditor(action: (CodeEditor) -> Unit) {
        scenario!!.onActivity { action(it.findViewById(R.id.editText)) }
    }

    private fun awaitEditor(condition: (CodeEditor) -> Boolean) = await {
        var ready = false
        withEditor { ready = condition(it) }
        ready
    }

    private fun await(
        message: () -> String = { "Code editor did not reach the expected state" },
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        val ready = condition()
        assertTrue(message(), ready)
    }

    private fun screenshot(name: String) {
        instrumentation.waitForIdleSync()
        // FloatingActionMode briefly hides the toolbar while the selection geometry moves.
        instrumentation.uiAutomation.waitForIdle(500, 5_000)
        val committed = CountDownLatch(1)
        scenario!!.onActivity { activity ->
            val root = activity.window.decorView
            assertTrue(root.isHardwareAccelerated)
            root.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
            root.postInvalidateOnAnimation()
        }
        assertTrue("Editor frame was not committed", committed.await(5, TimeUnit.SECONDS))
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(context.getExternalFilesDir("ui-regression"), "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }
}
