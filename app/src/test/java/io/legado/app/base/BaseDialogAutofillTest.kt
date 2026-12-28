package io.legado.app.base

import io.legado.app.ProjectSources
import org.junit.Assert.assertTrue
import org.junit.Test

class BaseDialogAutofillTest {

    @Test
    fun `dialog windows disable autofill like activity windows`() {
        val source = ProjectSources.app("src/main/java/io/legado/app/base/BaseDialogFragment.kt")

        assertTrue(source.contains("dialog?.window?.decorView?.disableAutoFill()"))
    }
}
