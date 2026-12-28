package io.legado.app.ui.book.info.edit

import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.activity.viewModels
import androidx.core.view.WindowInsetsCompat
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.constant.BookType
import io.legado.app.data.entities.Book
import io.legado.app.databinding.ActivityBookInfoEditBinding
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.help.book.addType
import io.legado.app.help.book.hasEditedNetworkCover
import io.legado.app.help.book.isAudio
import io.legado.app.help.book.isImage
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isVideo
import io.legado.app.help.book.removeType
import io.legado.app.ui.book.changecover.ChangeCoverDialog
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.utils.FileUtils
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.externalFiles
import io.legado.app.utils.inputStream
import io.legado.app.utils.readUri
import io.legado.app.utils.setOnApplyWindowInsetsListenerCompat
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import splitties.init.appCtx
import splitties.views.bottomPadding
import java.io.FileOutputStream

class BookInfoEditActivity :
    VMBaseActivity<ActivityBookInfoEditBinding, BookInfoEditViewModel>(),
    ChangeCoverDialog.CallBack {

    private val selectCover = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            coverChangeTo(uri)
        }
    }

    override val binding by viewBinding(ActivityBookInfoEditBinding::inflate)
    override val viewModel by viewModels<BookInfoEditViewModel>()

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        viewModel.bookData.observe(this) { upView(it) }
        viewModel.saved.observe(this) { saved ->
            if (saved) {
                setResult(RESULT_OK)
                super.finish()
            }
        }
        if (viewModel.bookData.value == null) {
            intent.getStringExtra("bookUrl")?.let {
                viewModel.loadBook(it)
            }
        }
        initView()
        initEvent()
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.book_info_edit, menu)
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_save -> saveData()
        }
        return super.onCompatOptionsItemSelected(item)
    }

    private fun initView() {
        binding.root.setOnApplyWindowInsetsListenerCompat { view, windowInsets ->
            val typeMask = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            val insets = windowInsets.getInsets(typeMask)
            view.bottomPadding = insets.bottom
            windowInsets
        }
    }

    private fun initEvent() = binding.run {
        tvChangeCover.setOnClickListener {
            viewModel.bookData.value?.let {
                showDialogFragment(
                    ChangeCoverDialog(it.name, it.author)
                )
            }
        }
        tvSelectCover.setOnClickListener {
            selectCover.launch {
                mode = HandleFileContract.IMAGE
            }
        }
        tvRefreshCover.setOnClickListener {
            upCover(tieCoverUrl.text?.toString().orEmpty())
        }
    }

    private fun upView(book: Book) = binding.run {
        tieBookName.setText(book.name)
        tieBookAuthor.setText(book.author)
        spType.setSelection(
            when {
                book.isVideo -> 4
                book.isImage -> 2
                book.isAudio -> 1
                else -> 0
            }
        )
        tieCoverUrl.setText(book.customCoverUrl?.takeIf { it.isNotEmpty() } ?: book.coverUrl)
        tieBookIntro.setText(book.getDisplayIntro())
        upCover()
    }

    private fun upCover(previewCoverUrl: String? = null) {
        val base = viewModel.book ?: return
        val preview = if (previewCoverUrl != null) {
            base.copy(
                customCoverUrl = previewCoverUrl.takeIf { it.isNotEmpty() },
                persistedCoverUrl = null,
            )
        } else {
            base
        }
        binding.ivCover.load(preview, false)
    }

    private fun hasUnsavedChanges(): Boolean {
        val oldBook = viewModel.book ?: return false
        val name = binding.tieBookName.text?.toString() ?: ""
        val author = binding.tieBookAuthor.text?.toString() ?: ""
        val oldTypePosition = when {
            oldBook.isVideo -> 4
            oldBook.isImage -> 2
            oldBook.isAudio -> 1
            else -> 0
        }
        val oldCover = oldBook.customCoverUrl?.takeIf { it.isNotEmpty() } ?: oldBook.coverUrl.orEmpty()
        val curCover = binding.tieCoverUrl.text?.toString().orEmpty()
        val oldIntro = oldBook.getDisplayIntro().orEmpty()
        val curIntro = binding.tieBookIntro.text?.toString().orEmpty()
        return name != oldBook.name ||
            author != oldBook.author ||
            binding.spType.selectedItemPosition != oldTypePosition ||
            curCover != oldCover ||
            curIntro != oldIntro
    }

    override fun finish() {
        if (hasUnsavedChanges()) {
            alert(R.string.exit) {
                setMessage(R.string.exit_no_save)
                positiveButton(R.string.yes)
                negativeButton(R.string.no) {
                    super.finish()
                }
            }
        } else {
            super.finish()
        }
    }

    private fun saveData() = binding.run {
        val oldBook = viewModel.book ?: return@run
        val book = oldBook.copy()
        book.name = tieBookName.text?.toString() ?: ""
        if (book.name.isBlank()) {
            tieBookName.error = getString(R.string.no_book_name)
            return@run
        }
        book.author = tieBookAuthor.text?.toString() ?: ""
        val local = if (book.isLocal) BookType.local else 0
        val bookType = when (spType.selectedItemPosition) {
            4 -> BookType.video or local
            2 -> BookType.image or local
            1 -> BookType.audio or local
            else -> BookType.text or local
        }
        book.removeType(BookType.video, BookType.local, BookType.image, BookType.audio, BookType.text)
        book.addType(bookType)
        val customCoverUrl = tieCoverUrl.text?.toString()?.takeIf { it.isNotEmpty() }
        if (hasEditedNetworkCover(customCoverUrl, book.customCoverUrl, book.coverUrl)) {
            book.persistedCoverUrl = null
        }
        book.customCoverUrl = if (customCoverUrl == book.coverUrl) null else customCoverUrl
        val customIntro = tieBookIntro.text?.toString()
        book.customIntro = if (customIntro == book.intro) null else customIntro
        val changed = oldBook.name != book.name || oldBook.author != book.author
        if (changed && AppConfig.bookMetadataSync == "ask") {
            alert(R.string.book_metadata_sync) {
                setMessage(R.string.book_metadata_sync_question)
                positiveButton(R.string.book_metadata_sync_always) { viewModel.saveBook(oldBook, book, true) }
                negativeButton(R.string.book_metadata_sync_never) { viewModel.saveBook(oldBook, book, false) }
                neutralButton(R.string.cancel)
            }
        } else {
            viewModel.saveBook(oldBook, book, AppConfig.bookMetadataSync == "always")
        }
    }

    override fun coverChangeTo(coverUrl: String) {
        binding.tieCoverUrl.setText(coverUrl)
        upCover(coverUrl)
    }

    private fun coverChangeTo(uri: Uri) {
        if (uri.scheme?.lowercase() in listOf("http", "https")) {
            coverChangeTo(uri.toString())
            return
        }
        readUri(uri) { fileDoc, inputStream ->
            runCatching {
                inputStream.use {
                    var file = this.externalFiles
                    val suffix = if (fileDoc.name.contains(".9.png", true)) {
                        ".9.png"
                    } else {
                        "." + fileDoc.name.substringAfterLast(".")
                    }
                    val fileName = uri.inputStream(this).getOrThrow().use {
                        MD5Utils.md5Encode(it) + suffix
                    }
                    file = FileUtils.createFileIfNotExist(file, "covers", fileName)
                    FileOutputStream(file).use { outputStream ->
                        inputStream.copyTo(outputStream)
                    }
                    coverChangeTo(file.absolutePath)
                }
            }.onFailure {
                appCtx.toastOnUi(it.localizedMessage)
            }
        }
    }

}
