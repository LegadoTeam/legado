package io.legado.app.ui.book.source.blacklist

import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.activity.viewModels
import androidx.appcompat.widget.SearchView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseActivity
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookSourceBlacklist
import io.legado.app.databinding.ActivityBookSourceBlacklistBinding
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.primaryTextColor
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.ui.book.source.filter.label
import io.legado.app.ui.widget.recycler.VerticalDivider
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.applyTint
import io.legado.app.utils.gone
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.utils.visible
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

class BookSourceBlacklistViewModel : ViewModel() {
    var searchQuery: String = ""
    val selectedKeys = HashSet<String>()
}

/**
 * 书源黑名单管理页：查看、搜索、单条/批量移除或清空黑名单。
 */
class BookSourceBlacklistActivity : BaseActivity<ActivityBookSourceBlacklistBinding>(),
    SearchView.OnQueryTextListener,
    BookSourceBlacklistAdapter.Callback {

    override val binding by viewBinding(ActivityBookSourceBlacklistBinding::inflate)
    private val viewModel by viewModels<BookSourceBlacklistViewModel>()
    private val adapter by lazy { BookSourceBlacklistAdapter(this, this) }
    private val searchView: SearchView by lazy {
        binding.titleBar.findViewById(R.id.search_view)
    }
    private var allEntries: List<BookSourceBlacklist> = emptyList()

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        binding.llBottomBar.applyNavigationBarPadding(withInitialPadding = true)
        binding.recyclerView.addItemDecoration(VerticalDivider(this))
        binding.recyclerView.adapter = adapter
        if (viewModel.selectedKeys.isNotEmpty()) {
            adapter.restoreSelectedKeys(viewModel.selectedKeys)
        }
        searchView.applyTint(primaryTextColor)
        searchView.queryHint = getString(R.string.blacklist_search_hint)
        if (viewModel.searchQuery.isNotEmpty()) {
            searchView.setQuery(viewModel.searchQuery, false)
        }
        searchView.setOnQueryTextListener(this)

        binding.cbSelectAll.setOnClickListener {
            adapter.selectAllVisible(binding.cbSelectAll.isChecked)
        }
        binding.btnRemoveSelected.setOnClickListener {
            val keys = adapter.getSelectedVisibleKeys()
            if (keys.isEmpty()) return@setOnClickListener
            lifecycleScope.launch(IO) {
                appDb.bookSourceBlacklistDao.deleteByNormalizedUrls(keys)
                toastOnUi("已从黑名单移出 ${keys.size} 个书源")
            }
        }
        updateBottomBar()

        lifecycleScope.launch {
            appDb.bookSourceBlacklistDao.flowAll()
                .flowOn(IO)
                .flowWithLifecycle(lifecycle)
                .collect { entries ->
                    allEntries = entries
                    updateSearchHint()
                    adapter.pruneSelection(entries.mapTo(HashSet()) { it.normalizedUrl })
                    syncSelectedKeysToViewModel()
                    applyFilter()
                }
        }
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.book_source_blacklist, menu)
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.menu_clear_blacklist) {
            if (allEntries.isEmpty()) return true
            alert(
                titleResource = R.string.blacklist_clear_all,
                messageResource = R.string.blacklist_clear_confirm,
            ) {
                yesButton {
                    lifecycleScope.launch(IO) {
                        appDb.bookSourceBlacklistDao.deleteAll()
                        toastOnUi("已清空书源黑名单")
                    }
                }
                noButton()
            }
            return true
        }
        return super.onCompatOptionsItemSelected(item)
    }

    override fun onQueryTextSubmit(query: String?): Boolean = true

    override fun onQueryTextChange(newText: String?): Boolean {
        viewModel.searchQuery = newText.orEmpty().trim()
        applyFilter()
        return true
    }

    private fun updateSearchHint() {
        searchView.queryHint = if (allEntries.isEmpty()) {
            getString(R.string.blacklist_search_hint)
        } else {
            getString(R.string.blacklist_search_hint_count, allEntries.size)
        }
    }

    private fun applyFilter() {
        val query = viewModel.searchQuery
        val filtered = if (query.isEmpty()) {
            allEntries
        } else {
            val q = query.lowercase()
            val statusLabelMap = SimilarityFilterStatus.entries.associate {
                it.name to it.label(this).lowercase()
            }
            allEntries.filter {
                it.bookSourceName.lowercase().contains(q) ||
                    it.bookSourceUrl.lowercase().contains(q) ||
                    it.detail.lowercase().contains(q) ||
                    it.reason.lowercase().contains(q) ||
                    (statusLabelMap[it.reason]?.contains(q) == true)
            }
        }
        adapter.setItems(filtered)
        if (filtered.isEmpty()) {
            binding.tvEmpty.visible()
        } else {
            binding.tvEmpty.gone()
        }
        updateBottomBar()
    }

    override fun onSelectionChanged() {
        syncSelectedKeysToViewModel()
        updateBottomBar()
    }

    override fun onRemoveSingle(item: BookSourceBlacklist) {
        lifecycleScope.launch(IO) {
            appDb.bookSourceBlacklistDao.delete(item.normalizedUrl)
            toastOnUi("已从黑名单移出「${item.bookSourceName.ifBlank { item.bookSourceUrl }}」")
        }
    }

    private fun syncSelectedKeysToViewModel() {
        viewModel.selectedKeys.clear()
        viewModel.selectedKeys.addAll(adapter.getSelectedKeys())
    }

    private fun updateBottomBar() {
        val count = adapter.getSelectedVisibleKeys().size
        val enabled = count > 0
        binding.btnRemoveSelected.text = getString(R.string.blacklist_remove_selected, count)
        binding.btnRemoveSelected.isEnabled = enabled
        binding.btnRemoveSelected.alpha = if (enabled) 1f else 0.45f
        binding.cbSelectAll.isChecked = adapter.isAllVisibleSelected()
    }
}
