package io.legado.app.ui.file

import android.graphics.Bitmap
import android.os.SystemClock
import android.widget.TextView
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class FileManageDeletionTest {
    @Test
    fun nestedFilesSurviveCancelAndAreRemovedOnlyAfterConfirmation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val root = checkNotNull(context.getExternalFilesDir(null)?.parentFile)
        val folder = File(root, "!test-" + UUID.randomUUID().toString().take(8))
        assertTrue(folder.mkdir())
        try {
            val nested = File(folder, "nested")
            assertTrue(nested.mkdir())
            val first = File(folder, "first.txt").apply { writeText("one") }
            val second = File(nested, "second.txt").apply { writeText("two") }
            ActivityScenario.launch(FileManageActivity::class.java).use { scenario ->
                await {
                    var found = false
                    scenario.onActivity { activity ->
                        val list = activity.findViewById<RecyclerView>(R.id.recycler_view)
                        found = list.children.any {
                            it.findViewById<TextView>(R.id.text_view)?.text?.toString() == folder.name
                        }
                    }
                    found
                }
                fun requestDeletion() {
                    onView(withText(folder.name)).perform(longClick())
                    onView(withText(R.string.delete)).inRoot(isPlatformPopup()).perform(click())
                    val message = context.getString(R.string.delete_folder_with_files, 2, folder.name)
                    onView(withText(message)).inRoot(isDialog()).check(matches(isDisplayed()))
                }
                requestDeletion()
                onView(withId(android.R.id.button2)).inRoot(isDialog()).perform(click())
                requestDeletion()
                assertEquals("one", first.readText())
                assertEquals("two", second.readText())
                val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                try {
                    File(context.getExternalFilesDir("ui-regression"), "folder-confirmation.png")
                        .outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    bitmap.recycle()
                }
                onView(withId(android.R.id.button1)).inRoot(isDialog()).perform(click())
                await { !folder.exists() }
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun await(ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!ready()) {
            assertTrue("File manager did not finish updating", SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(50)
        }
    }
}
