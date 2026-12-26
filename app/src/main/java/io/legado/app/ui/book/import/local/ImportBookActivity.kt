package io.legado.app.ui.book.import.local

import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.widget.CheckBox
import android.widget.LinearLayout
import androidx.activity.addCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import io.legado.app.R
import io.legado.app.constant.AppPattern
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.help.book.cacheLocalUri
import io.legado.app.help.book.removeLocalUriCache
import io.legado.app.help.config.AppConfig
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.dialogs.selector
import io.legado.app.lib.permission.Permissions
import io.legado.app.lib.permission.PermissionsCompat
import io.legado.app.lib.theme.backgroundColor
import io.legado.app.model.localBook.LocalBook
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.model.localBook.RestoredLocalBooks
import io.legado.app.ui.book.import.BaseImportBookActivity
import io.legado.app.ui.book.import.showBookSaveFolderDialog
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.widget.SelectActionBar
import io.legado.app.utils.ArchiveUtils
import io.legado.app.utils.FileDoc
import io.legado.app.utils.dpToPx
import io.legado.app.utils.gone
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.isUri
import io.legado.app.utils.launch
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.visible
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.Dispatchers.Main
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 导入本地书籍界面
 */
class ImportBookActivity : BaseImportBookActivity<ImportBookViewModel>(),
    PopupMenu.OnMenuItemClickListener,
    ImportBookAdapter.CallBack,
    SelectActionBar.CallBack {

    override val viewModel by viewModels<ImportBookViewModel>()
    private val adapter by lazy { ImportBookAdapter(this, this) }
    private var scanDocJob: Job? = null
    private var startReadJob: Job? = null
    private var isRecursiveScan = false

    private val selectFolder = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { uri ->
            AppConfig.importBookPath = uri.toString()
            initRootDoc(true)
        }
        // 取消选择：保持原空白，不兜底进入应用默认目录
    }

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        searchView.queryHint = getString(R.string.screen) + " • " + getString(R.string.local_book)
        onBackPressedDispatcher.addCallback(this) {
            if (!goBackDir()) {
                finish()
            }
        }
        lifecycleScope.launch {
            initView()
            initEvent()
            // 手动选过应用默认目录且其中仍有书、且已有可用保存位置：跳过保存目录设置
            val savedApp = AppConfig.importBookPath == LocalBookStorage.APP_FOLDER
            val hasBooks = appDirHasBooks()
            if (savedApp && !hasBooks) {
                // 目录被删或为空：自愈标记，回到原有保存/浏览流程
                AppConfig.importBookPath = null
            }
            val skipStorage = savedApp && hasBooks &&
                !AppConfig.defaultBookTreeUri.isNullOrBlank()
            if (!skipStorage) {
                if (setBookStorage() && AppConfig.importBookPath.isNullOrBlank()) {
                    AppConfig.importBookPath = AppConfig.defaultBookTreeUri
                }
            }
            initData()
        }
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.import_book, menu)
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onMenuOpened(featureId: Int, menu: Menu): Boolean {
        menu.findItem(R.id.menu_sort_name)?.isChecked = viewModel.sort == 0
        menu.findItem(R.id.menu_sort_size)?.isChecked = viewModel.sort == 1
        menu.findItem(R.id.menu_sort_time)?.isChecked = viewModel.sort == 2
        return super.onMenuOpened(featureId, menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.menu_select_folder -> launchFolderSelector()
            R.id.menu_scan_folder -> scanFolder()
            R.id.menu_import_file_name -> alertImportFileName()
            R.id.menu_local_book_save_path -> showBookSaveFolderDialog(R.string.local_book_save_path) {
                localBookTreeSelect.launch(it)
            }
            R.id.menu_sort_name -> upSort(0)
            R.id.menu_sort_size -> upSort(1)
            R.id.menu_sort_time -> upSort(2)
        }
        return super.onCompatOptionsItemSelected(item)
    }

    override fun onMenuItemClick(item: MenuItem?): Boolean {
        when (item?.itemId) {
            R.id.menu_del_selection -> viewModel.deleteDoc(adapter.selected) {
                adapter.removeSelection()
            }
        }
        return false
    }

    override fun selectAll(selectAll: Boolean) {
        adapter.selectAll(selectAll)
    }

    override fun revertSelection() {
        adapter.revertSelection()
    }

    override fun onClickSelectBarMainAction() {
        val selected = HashSet(adapter.selected)
        val groupName = (viewModel.subDocs.lastOrNull() ?: viewModel.rootDoc)?.name
        if (selected.size < 2 || isRecursiveScan || groupName.isNullOrBlank()) {
            addToBookshelf(selected)
            return
        }
        lifecycleScope.launch(IO) {
            val canAddGroup = appDb.bookGroupDao.canAddGroup
            withContext(Main) {
                alertDirectoryGroup(selected, groupName, canAddGroup)
            }
        }
    }

    private fun addToBookshelf(selected: HashSet<ImportBook>, groupName: String? = null) {
        viewModel.addToBookshelf(selected, groupName) { importedUris ->
            selected.filter { it.file.uri in importedUris }.forEach {
                it.isOnBookShelf = true
            }
            adapter.selectAll(false)
        }
    }

    private fun alertDirectoryGroup(
        selected: HashSet<ImportBook>,
        groupName: String,
        canAddGroup: Boolean,
    ) {
        val checkBox = CheckBox(this).apply {
            setText(R.string.import_directory_group)
            isEnabled = canAddGroup
        }
        val view = LinearLayout(this).apply {
            setPadding(16.dpToPx(), 0, 16.dpToPx(), 0)
            addView(checkBox)
        }
        val dialog = alert(
            titleResource = R.string.import_directory_group_title,
            messageResource = if (canAddGroup) null else R.string.book_group_limit,
        ) {
            setCancelable(false)
            customView { view }
            okButton {
                addToBookshelf(selected, groupName.takeIf { checkBox.isChecked })
            }
            cancelButton {
                addToBookshelf(selected)
            }
        }
        if (!canAddGroup) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        }
    }

    private fun initView() {
        binding.layTop.setBackgroundColor(backgroundColor)
        binding.tvEmptyMsg.setText(R.string.empty_msg_import_book)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        binding.recyclerView.recycledViewPool.setMaxRecycledViews(0, 15)
        binding.selectActionBar.setMainActionText(R.string.add_to_bookshelf)
        binding.selectActionBar.inflateMenu(R.menu.import_book_sel)
        binding.selectActionBar.setOnMenuItemClickListener(this)
        binding.selectActionBar.setCallBack(this)
    }

    private fun initEvent() {
        binding.tvGoBack.setOnClickListener {
            goBackDir()
        }
    }

    private fun initData() {
        viewModel.dataFlowStart = {
            initRootDoc()
        }
        lifecycleScope.launch {
            viewModel.dataFlow.conflate().collect { docs ->
                adapter.setItems(docs)
            }
        }
    }

    private fun initRootDoc(changedFolder: Boolean = false) {
        if (viewModel.rootDoc != null && !changedFolder) {
            upPath()
        } else {
            val lastPath = AppConfig.importBookPath
            when {
                lastPath == LocalBookStorage.APP_FOLDER -> {
                    if (appDirHasBooks()) {
                        openAppDir(persist = false)
                    } else {
                        // 目录被删或为空：清标记并回空白，不兜底进入
                        AppConfig.importBookPath = null
                        binding.tvEmptyMsg.visible()
                    }
                }
                lastPath.isNullOrBlank() -> {
                    binding.tvEmptyMsg.visible()
                    selectFolder.launch()
                }
                else -> {
                    val rootUri = if (lastPath.isUri()) {
                        lastPath.toUri()
                    } else {
                        Uri.fromFile(File(lastPath))
                    }
                    when {
                        rootUri.isContentScheme() -> initRootPath(rootUri)
                        else -> initRootPath(rootUri.path!!)
                    }
                }
            }
        }
    }

    private fun appDir(): File? = LocalBookStorage.externalDir

    private fun appDirHasBooks(): Boolean {
        val dir = appDir() ?: return false
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) return false
        return dir.listFiles()?.any { file ->
            file.isFile && (file.name.matches(AppPattern.bookFileRegex)
                || file.name.matches(AppPattern.archiveFileRegex))
        } == true
    }

    /**
     * 浏览应用默认目录。[persist] 为 true 表示用户手动选择，持久化该目录；
     * 兜底落点不持久化，下次进入仍走原有弹窗流程。
     */
    private fun openAppDir(persist: Boolean) {
        val dir = appDir() ?: return
        if (!dir.exists() || !dir.isDirectory) {
            binding.tvEmptyMsg.visible()
            return
        }
        if (persist) AppConfig.importBookPath = LocalBookStorage.APP_FOLDER
        viewModel.subDocs.clear()
        viewModel.rootDoc = FileDoc.fromFile(dir)
        upPath()
    }

    /**
     * 右上角文件夹入口：外部目录存在且有书时提供「应用默认路径」，
     * 否则保持原有系统/自带/手动输入选择流程。
     */
    private fun launchFolderSelector() {
        if (!appDirHasBooks()) {
            selectFolder.launch()
            return
        }
        selector(
            R.string.select_folder,
            listOf(
                getString(R.string.select_folder),
                getString(R.string.shared_local_books_private)
            )
        ) { _, index ->
            when (index) {
                0 -> selectFolder.launch()
                1 -> openAppDir(persist = true)
            }
        }
    }

    private fun initRootPath(rootUri: Uri) {
        kotlin.runCatching {
            val doc = DocumentFile.fromTreeUri(this, rootUri)
            if (doc == null || doc.name.isNullOrEmpty() || !doc.isDirectory) {
                binding.tvEmptyMsg.visible()
                selectFolder.launch()
            } else {
                viewModel.subDocs.clear()
                viewModel.rootDoc = FileDoc.fromDocumentFile(doc)
                upPath()
            }
        }.onFailure {
            binding.tvEmptyMsg.visible()
            selectFolder.launch()
        }
    }

    private fun initRootPath(path: String) {
        binding.tvEmptyMsg.visible()
        PermissionsCompat.Builder()
            .addPermissions(*Permissions.Group.STORAGE)
            .rationale(R.string.tip_perm_request_storage)
            .onGranted {
                kotlin.runCatching {
                    val file = File(path)
                    if (!file.isDirectory) {
                        binding.tvEmptyMsg.visible()
                        selectFolder.launch()
                    } else {
                        viewModel.subDocs.clear()
                        viewModel.rootDoc = FileDoc.fromFile(file)
                        upPath()
                    }
                }.onFailure {
                    binding.tvEmptyMsg.visible()
                    selectFolder.launch()
                }
            }
            .request()
    }

    private fun upSort(sort: Int) {
        viewModel.sort = sort
        putPrefInt(PreferKey.localBookImportSort, sort)
        if (scanDocJob?.isActive != true) {
            viewModel.dataCallback?.upAdapter()
        }
    }

    @Synchronized
    private fun upPath() {
        binding.tvGoBack.isEnabled = viewModel.subDocs.isNotEmpty()
        viewModel.rootDoc?.let {
            scanDocJob?.cancel()
            upDocs(it)
        }
    }

    private fun upDocs(rootDoc: FileDoc) {
        isRecursiveScan = false
        binding.tvEmptyMsg.gone()
        var path = rootDoc.name + File.separator
        var lastDoc = rootDoc
        for (doc in viewModel.subDocs) {
            lastDoc = doc
            path = path + doc.name + File.separator
        }
        binding.tvPath.text = path
        adapter.selected.clear()
        adapter.clearItems()
        viewModel.loadDoc(lastDoc)
    }

    /**
     * 扫描当前文件夹及所有子文件夹
     */
    private fun scanFolder() {
        viewModel.rootDoc?.let { doc ->
            isRecursiveScan = true
            adapter.clearItems()
            val lastDoc = viewModel.subDocs.lastOrNull() ?: doc
            binding.refreshProgressBar.isAutoLoading = true
            scanDocJob?.cancel()
            scanDocJob = lifecycleScope.launch(IO) {
                viewModel.scanDoc(lastDoc)
                withContext(Main) {
                    binding.refreshProgressBar.isAutoLoading = false
                }
            }
        }
    }

    private fun alertImportFileName() {
        alert(R.string.import_file_name) {
            setMessage("""使用js处理文件名变量src，将书名作者分别赋值到变量name author""")
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater).apply {
                editView.hint = "js"
                editView.setText(AppConfig.bookImportFileName)
            }
            customView { alertBinding.root }
            okButton {
                AppConfig.bookImportFileName = alertBinding.editView.text?.toString()
            }
            cancelButton()
        }
    }

    @Synchronized
    override fun nextDoc(fileDoc: FileDoc) {
        viewModel.subDocs.add(fileDoc)
        upPath()
    }

    @Synchronized
    private fun goBackDir(): Boolean {
        return if (viewModel.subDocs.isNotEmpty()) {
            viewModel.subDocs.removeAt(viewModel.subDocs.lastIndex)
            upPath()
            true
        } else {
            false
        }
    }

    override fun onSearchTextChange(newText: String?) {
        viewModel.updateCallBackFlow(newText)
    }

    override fun upCountView() {
        binding.selectActionBar.upCountView(adapter.selected.size, adapter.checkableCount)
    }

    override fun startRead(fileDoc: FileDoc) {
        if (!ArchiveUtils.isArchive(fileDoc.name)) {
            if (startReadJob?.isActive == true) return
            startReadJob = lifecycleScope.launch(IO) {
                val filePath = fileDoc.toString()
                val book = appDb.bookDao.getBook(filePath)
                    ?: LocalBookStorage.movedBookAt(filePath)
                    ?: appDb.bookDao.getBookByFileName(fileDoc.name)
                        ?.takeUnless { LocalBookStorage.legacyFile(it) != null || RestoredLocalBooks.hasMapping(it) }
                    ?: return@launch
                if (!RestoredLocalBooks.hasMapping(book)) {
                    LocalBook.withParserCacheInvalidated(
                        book.bookUrl,
                        book.originName,
                    ) {
                        book.removeLocalUriCache()
                        book.cacheLocalUri(fileDoc.uri)
                    }
                }
                withContext(Main) {
                    if (!isFinishing && !isDestroyed) {
                        startReadBook(book)
                    }
                }
            }
        } else {
            onArchiveFileClick(fileDoc)
        }
    }

}
