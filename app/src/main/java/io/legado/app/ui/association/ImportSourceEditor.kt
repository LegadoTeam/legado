package io.legado.app.ui.association

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import io.legado.app.R
import io.legado.app.constant.SourceType
import io.legado.app.data.entities.BookSource
import io.legado.app.help.source.requireSourceUrl
import io.legado.app.ui.code.CodeEditActivity
import io.legado.app.ui.code.CodeTextTransfer
import io.legado.app.ui.widget.code.EditSafety
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.toastOnUi

/** Keeps a long-press edit attached to the original candidate, even after filtering or recreation. */
internal class ImportSourceEditor(
    private val fragment: Fragment,
    @SourceType.Type private val sourceType: Int,
    private val originalJson: (Int) -> String?,
    private val save: (String, String) -> Unit,
) : DefaultLifecycleObserver {
    private var pending = Bundle()
    private var sourcesReady = false
    private val launcher = fragment.registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val text = result.data?.getStringExtra("text")
        val path = result.data?.getStringExtra("textFile")
        pending.putString("outputPath", path)
        if (result.resultCode != Activity.RESULT_OK || (text == null && path == null)) {
            // Discarding changes can return just the cursor position.
            clear()
        } else {
            pending.putString("output", text)
            if (sourcesReady) applyResult()
        }
    }

    init {
        fragment.lifecycle.addObserver(this)
    }

    override fun onCreate(owner: LifecycleOwner) {
        val registry = fragment.savedStateRegistry
        pending = registry.consumeRestoredStateForKey(STATE_KEY) ?: Bundle()
        registry.registerSavedStateProvider(STATE_KEY) { Bundle(pending) }
    }

    fun open(index: Int) {
        if (pending.containsKey("index")) return
        val code = originalJson(index) ?: return
        val context = fragment.requireContext()
        try {
            pending.putInt("index", index)
            val intent = Intent(context, CodeEditActivity::class.java)
                .putExtra(EXTRA_SOURCE_TYPE, sourceType)
                .putExtra("useTextFile", true)
            if (EditSafety.isTooLongForInline(code)) {
                val path = CodeTextTransfer.write(context, code)
                pending.putString("inputPath", path)
                intent.putExtra("textFile", path)
            } else {
                pending.putString("input", code)
                intent.putExtra("text", code)
            }
            launcher.launch(intent)
        } catch (error: Exception) {
            clear()
            context.toastOnUi(error.localizedMessage ?: context.getString(R.string.code_editor_result_error))
        }
    }

    fun onSourcesReady() {
        sourcesReady = true
        if (pending.containsKey("output")) applyResult()
    }

    private fun applyResult() {
        val context = fragment.requireContext()
        val index = pending.getInt("index", -1)
        try {
            val original = pending.getString("input")
                ?: pending.getString("inputPath")?.let { CodeTextTransfer.read(context, it) }
            val edited = pending.getString("output")
                ?: pending.getString("outputPath")?.let { CodeTextTransfer.read(context, it) }
            if (original == null || edited == null || originalJson(index) != original) {
                context.toastOnUi(R.string.code_editor_result_error)
                return
            }
            save(edited, index.toString())
        } finally {
            clear()
        }
    }

    private fun clear() {
        val context = fragment.requireContext()
        CodeTextTransfer.delete(context, pending.getString("inputPath"))
        CodeTextTransfer.delete(context, pending.getString("outputPath"))
        pending.clear()
    }

    companion object {
        private const val STATE_KEY = "importSourceEditor"
        private const val EXTRA_SOURCE_TYPE = "importSourceType"

        fun isValidResult(intent: Intent, text: String): Boolean {
            if (!intent.hasExtra(EXTRA_SOURCE_TYPE)) return true
            return runCatching {
                when (intent.getIntExtra(EXTRA_SOURCE_TYPE, -1)) {
                    SourceType.book -> {
                        val source = GSON.fromJsonObject<BookSource>(text).getOrThrow()
                        require(!source.bookSourceUrl.isNullOrBlank())
                    }
                    SourceType.rss -> parseSingleRssSourceJson(text).requireSourceUrl()
                    else -> return false
                }
            }.isSuccess
        }
    }
}
