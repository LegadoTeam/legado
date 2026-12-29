package io.legado.app.ui.config

import android.os.Bundle
import android.view.Menu
import android.widget.ArrayAdapter
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.appcompat.widget.SearchView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import io.legado.app.R
import io.legado.app.base.VMBaseActivity
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.databinding.ActivityConfigBinding
import io.legado.app.help.adaptive.AdaptiveUiController
import io.legado.app.lib.dialogs.selector
import io.legado.app.ui.main.my.MyFragment.MyPreferenceFragment
import io.legado.app.utils.applyNavigationBarPadding
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.observeEvent
import io.legado.app.utils.observeSharedPreferences
import io.legado.app.utils.startActivity
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding

class ConfigActivity : VMBaseActivity<ActivityConfigBinding, ConfigViewModel>() {

    override val binding by viewBinding(ActivityConfigBinding::inflate)
    override val viewModel by viewModels<ConfigViewModel>()

    private class Page(val tag: String, @StringRes val title: Int, val create: () -> Fragment)

    private val pages = listOf(
        Page(ConfigTag.THEME_CONFIG, R.string.theme_setting, ::ThemeConfigFragment),
        Page(ConfigTag.BACKUP_CONFIG, R.string.backup_restore, ::BackupConfigFragment),
        Page(ConfigTag.COVER_CONFIG, R.string.cover_config, ::CoverConfigFragment),
        Page(ConfigTag.COVER_FONT_CONFIG, R.string.cover_font_config, ::CoverFontConfigFragment),
        Page(ConfigTag.WELCOME_CONFIG, R.string.welcome_style, ::WelcomeConfigFragment),
        Page(ConfigTag.OTHER_CONFIG, R.string.other_setting, ::OtherConfigFragment),
    )
    private var selectedTag: String? = null

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        // FragmentManager restores the active section and its scroll position after a resize.
        selectedTag = supportFragmentManager.findFragmentById(R.id.configFrameLayout)?.tag
        val tag = selectedTag ?: intent.getStringExtra("configTag")
        if (tag == ConfigTag.MY_MORE) {
            if (selectedTag == null) {
                supportFragmentManager.beginTransaction()
                    .replace(R.id.configFrameLayout, MyPreferenceFragment(), tag)
                    .commit()
            }
            return
        }
        val index = pages.indexOfFirst { it.tag == tag }
        if (index < 0) return finish()
        binding.configNavigation.apply {
            applyNavigationBarPadding()
            adapter = ArrayAdapter(
                this@ConfigActivity, R.layout.item_settings_section,
                pages.map { getString(it.title) }
            )
            setOnItemClickListener { _, _, position, _ -> selectPage(position) }
        }
        selectPage(index)
        binding.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateNavigation() }
        observeSharedPreferences { _, key ->
            if (key == PreferKey.settingsTwoPane || key == PreferKey.tabletFoldOptimization) {
                updateNavigation()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateNavigation()
    }

    private fun updateNavigation() {
        if (binding.configNavigation.adapter == null) return
        val density = resources.displayMetrics.density
        val visible = useSettingsPanes(
            getPrefBoolean(PreferKey.settingsTwoPane, false) || AdaptiveUiController.enabled(this),
            (binding.root.width / density).toInt(),
            (binding.root.height / density).toInt(),
        ) && !AdaptiveUiController.embedded(this)
        if (binding.configNavigation.isVisible != visible) {
            binding.configNavigation.isVisible = visible
            binding.configDivider.isVisible = visible
            if (visible) binding.configNavigation.requestApplyInsets()
        }
    }

    internal fun openInPane(tag: String): Boolean {
        if (!binding.configNavigation.isVisible) return false
        val index = pages.indexOfFirst { it.tag == tag }
        if (index < 0) return false
        selectPage(index)
        return true
    }

    private fun selectPage(index: Int) {
        if (supportFragmentManager.isStateSaved) return
        val page = pages[index]
        binding.configNavigation.setItemChecked(index, true)
        intent.putExtra("configTag", page.tag)
        if (selectedTag == page.tag) return
        selectedTag = page.tag
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.configFrameLayout, page.create(), page.tag)
            .commit()
    }

    override fun setTitle(resId: Int) {
        super.setTitle(resId)
        binding.titleBar.setTitle(resId)
    }

    override fun onCompatCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.search_view, menu)
        (menu.findItem(R.id.menu_search).actionView as SearchView).apply {
            queryHint = getString(R.string.search)
            setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(query: String?): Boolean {
                    showPreferenceSearchResults(query.orEmpty(), this@apply)
                    return true
                }

                override fun onQueryTextChange(newText: String?): Boolean = false
            })
        }
        return super.onCompatCreateOptionsMenu(menu)
    }

    override fun observeLiveBus() {
        super.observeLiveBus()
        observeEvent<String>(EventBus.RECREATE) {
            recreate()
        }
    }

    private fun showPreferenceSearchResults(query: String, searchView: SearchView) {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isEmpty()) return
        val fragment = supportFragmentManager.findFragmentById(R.id.configFrameLayout)
            as? PreferenceFragmentCompat ?: return
        val results = findPreferenceSearchResults(fragment.preferenceScreen, normalizedQuery)
        if (results.isEmpty()) {
            toastOnUi(R.string.config_search_empty)
            return
        }
        selector(R.string.search, results) { _, result, _ ->
            searchView.setQuery("", false)
            searchView.clearFocus()
            searchView.isIconified = true
            fragment.scrollToPreference(result.preference)
        }
    }

    private fun findPreferenceSearchResults(
        group: PreferenceGroup,
        query: String,
        categories: List<CharSequence> = emptyList(),
    ): List<PreferenceSearchResult> {
        val results = mutableListOf<PreferenceSearchResult>()
        repeat(group.preferenceCount) { index ->
            val preference = group.getPreference(index)
            if (!preference.isVisible) return@repeat
            if (preference is PreferenceGroup) {
                val childCategories = preference.title
                    ?.takeIf { it.isNotBlank() }
                    ?.let { categories + it }
                    ?: categories
                results += findPreferenceSearchResults(preference, query, childCategories)
                return@repeat
            }
            val matches = configPreferenceMatches(
                query,
                preference.title,
                preference.summary,
                categories,
            )
            if (!matches) {
                return@repeat
            }
            val title = preference.title?.takeIf { it.isNotBlank() }
                ?: preference.summary?.takeIf { it.isNotBlank() }
                ?: return@repeat
            results += PreferenceSearchResult(
                label = (categories + title).joinToString(" > "),
                preference = preference,
            )
        }
        return results
    }

    private data class PreferenceSearchResult(
        val label: String,
        val preference: Preference,
    ) {
        override fun toString(): String = label
    }

}

internal fun useSettingsPanes(enabled: Boolean, widthDp: Int, heightDp: Int): Boolean =
    enabled && widthDp >= 600 && heightDp >= 480

internal fun Fragment.openSettingsPage(tag: String) {
    if ((activity as? ConfigActivity)?.openInPane(tag) == true) return
    startActivity<ConfigActivity> { putExtra("configTag", tag) }
}

internal fun configPreferenceMatches(
    query: String,
    title: CharSequence?,
    summary: CharSequence?,
    categories: List<CharSequence>,
): Boolean {
    if (query.isBlank()) return false
    return title?.contains(query, ignoreCase = true) == true ||
            summary?.contains(query, ignoreCase = true) == true ||
            categories.any { it.contains(query, ignoreCase = true) }
}
