package io.legado.app.ui.main.my

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceGroup
import androidx.preference.Preference
import io.legado.app.R
import io.legado.app.base.BaseFragment
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.databinding.FragmentMyConfigBinding
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.config.ThemeConfig
import io.legado.app.lib.dialogs.selector
import io.legado.app.lib.prefs.NameListPreference
import io.legado.app.lib.prefs.SwitchPreference
import io.legado.app.lib.prefs.fragment.PreferenceFragment
import io.legado.app.lib.theme.primaryColor
import io.legado.app.service.McpService
import io.legado.app.service.AutoTaskScheduler
import io.legado.app.service.WebService
import io.legado.app.ui.about.AboutActivity
import io.legado.app.ui.about.ReadRecordActivity
import io.legado.app.ui.autoTask.AutoTaskActivity
import io.legado.app.ui.book.bookmark.AllBookmarkActivity
import io.legado.app.ui.book.source.manage.BookSourceActivity
import io.legado.app.ui.book.toc.rule.TxtTocRuleActivity
import io.legado.app.ui.config.ConfigActivity
import io.legado.app.ui.config.ConfigTag
import io.legado.app.ui.dict.rule.DictRuleActivity
import io.legado.app.ui.file.FileManageActivity
import io.legado.app.ui.main.MainFragmentInterface
import io.legado.app.ui.replace.ReplaceRuleActivity
import io.legado.app.utils.LogUtils
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.observeEventSticky
import io.legado.app.utils.openUrl
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.sendToClip
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.showHelp
import io.legado.app.utils.startActivity
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.legado.app.web.WebAddress

private const val RESULT_EXIT_MAIN = Activity.RESULT_FIRST_USER
private val retiredUpdateItems = setOf("check_update", "check_beta_update")

class MyFragment() : BaseFragment(R.layout.fragment_my_config), MainFragmentInterface {

    constructor(position: Int) : this() {
        val bundle = Bundle()
        bundle.putInt("position", position)
        arguments = bundle
    }

    override val position: Int? get() = arguments?.getInt("position")

    private val binding by viewBinding(FragmentMyConfigBinding::bind)

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        setSupportToolbar(binding.titleBar.toolbar)
        val fragmentTag = "prefFragment"
        var preferenceFragment = childFragmentManager.findFragmentByTag(fragmentTag)
        if (preferenceFragment == null) preferenceFragment = MyPreferenceFragment()
        childFragmentManager.beginTransaction()
            .replace(R.id.pre_fragment, preferenceFragment, fragmentTag).commit()
    }

    override fun onCompatCreateOptionsMenu(menu: Menu) {
        menuInflater.inflate(R.menu.main_my, menu)
    }

    override fun onCompatOptionsItemSelected(item: MenuItem) {
        when (item.itemId) {
            R.id.menu_help -> showHelp("appHelp")
            R.id.menu_customize_my -> (childFragmentManager.findFragmentByTag("prefFragment")
                as? MyPreferenceFragment)?.showCustomization()
        }
    }

    /**
     * 配置
     */
    class MyPreferenceFragment : PreferenceFragment(),
        SharedPreferences.OnSharedPreferenceChangeListener {

        private val isMore: Boolean
            get() = activity?.intent?.getStringExtra("configTag") == ConfigTag.MY_MORE
        private val openMore = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_EXIT_MAIN) activity?.finish()
        }
        private lateinit var customization: MultiSelectListPreference

        fun showCustomization() = onDisplayPreferenceDialog(customization)

        private fun webAddressLabel(address: WebAddress): String =
            if (address.primary) getString(R.string.web_primary_address, address.url) else address.url

        private fun showWebAddressActions(context: Context, address: WebAddress) {
            context.selector(arrayListOf("复制地址", "浏览器打开")) { _, i ->
                when (i) {
                    0 -> context.sendToClip(address.url)
                    1 -> context.openUrl(address.url)
                }
            }
        }

        private fun refreshCustomization(preferences: SharedPreferences?) {
            val stored = preferences?.getStringSet(PreferKey.myMoreItems, emptySet()).orEmpty()
            val selected = stored - retiredUpdateItems
            if (selected != stored || selected != customization.values) {
                customization.values = selected
            }
            applyVisibility()
        }

        private fun applyVisibility(group: PreferenceGroup = preferenceScreen) {
            val moreItems = customization.values
            repeat(group.preferenceCount) { index ->
                val preference = group.getPreference(index)
                if (preference is PreferenceGroup) {
                    applyVisibility(preference)
                    preference.isVisible = (0 until preference.preferenceCount)
                        .any { preference.getPreference(it).isVisible }
                } else {
                    preference.isVisible = when (preference.key) {
                        PreferKey.myMoreItems -> false
                        "myMore" -> !isMore && customization.entryValues.any { it.toString() in moreItems }
                        else -> (preference.key in moreItems) == isMore
                    }
                }
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            putPrefBoolean(PreferKey.webService, WebService.isRun)
            putPrefBoolean(PreferKey.mcpService, McpService.isRun)
            addPreferencesFromResource(R.xml.pref_main)
            if (isMore) activity?.setTitle(R.string.reader_menu_more)
            val available = mutableListOf<Preference>()
            fun collect(group: PreferenceGroup) {
                repeat(group.preferenceCount) { index ->
                    val preference = group.getPreference(index)
                    if (preference is PreferenceGroup) collect(preference)
                    else if (preference.key != "myMore") available.add(preference)
                }
            }
            collect(preferenceScreen)
            customization = MultiSelectListPreference(requireContext()).apply {
                key = PreferKey.myMoreItems
                title = getString(R.string.customize_my)
                dialogTitle = getString(R.string.my_more_items)
                entries = available.map { it.title }.toTypedArray()
                entryValues = available.map { it.key }.toTypedArray()
                setDefaultValue(emptySet<String>())
                isVisible = false
            }
            preferenceScreen.addPreference(customization)
            refreshCustomization(preferenceManager.sharedPreferences)
            // 仅用户操作发送指令，服务状态回写不能触发第二次启动。
            findPreference<SwitchPreference>(PreferKey.webService)?.let { web ->
                web.setOnPreferenceChangeListener { _, enabled ->
                    val context = requireContext()
                    if (enabled == true) WebService.start(context) else WebService.stop(context)
                    true
                }
                web.onLongClick {
                    if (!WebService.isRun) return@onLongClick false
                    val ctx = context ?: return@onLongClick false
                    val addresses = WebService.addressList
                    if (addresses.isEmpty()) return@onLongClick false
                    if (addresses.size == 1) {
                        showWebAddressActions(ctx, addresses.first())
                    } else {
                        ctx.selector(addresses.map { webAddressLabel(it) }) { _, index ->
                            addresses.getOrNull(index)?.let { showWebAddressActions(ctx, it) }
                        }
                    }
                    true
                }
            }
            observeEventSticky<String>(EventBus.WEB_SERVICE) {
                findPreference<SwitchPreference>(PreferKey.webService)?.let {
                    it.isChecked = WebService.isRun
                    it.summary = if (WebService.isRun) {
                        val addresses = WebService.addressList
                        if (addresses.isEmpty()) {
                            WebService.hostAddress
                        } else {
                            addresses.joinToString("\n") { address -> webAddressLabel(address) }
                        }
                    } else {
                        getString(R.string.web_service_desc)
                    }
                }
            }
            findPreference<SwitchPreference>(PreferKey.mcpService)?.let {
                it.setOnPreferenceChangeListener { _, enabled ->
                    val context = requireContext()
                    if (enabled == true) McpService.start(context) else McpService.stop(context)
                    true
                }
                it.isChecked = McpService.isRun
                it.summary = if (McpService.isRun) {
                    McpService.hostAddress
                } else {
                    getString(R.string.mcp_service_desc)
                }
                it.onLongClick {
                    if (!McpService.isRun) return@onLongClick false
                    context?.sendToClip(it.summary.toString())
                    true
                }
            }
            observeEventSticky<String>(EventBus.MCP_SERVICE) {
                findPreference<SwitchPreference>(PreferKey.mcpService)?.let {
                    it.isChecked = McpService.isRun
                    it.summary = if (McpService.isRun) {
                        McpService.hostAddress
                    } else {
                        getString(R.string.mcp_service_desc)
                    }
                }
            }
            findPreference<NameListPreference>(PreferKey.themeMode)?.let {
                it.setOnPreferenceChangeListener { _, _ ->
                    view?.post { ThemeConfig.applyDayNight(requireContext()) }
                    true
                }
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            listView.setEdgeEffectColor(primaryColor)
        }

        override fun onResume() {
            super.onResume()
            preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
            refreshCustomization(preferenceManager.sharedPreferences)
        }

        override fun onPause() {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
            super.onPause()
        }

        override fun onSharedPreferenceChanged(
            sharedPreferences: SharedPreferences?,
            key: String?
        ) {
            when (key) {
                PreferKey.myMoreItems -> refreshCustomization(sharedPreferences)
                PreferKey.autoTaskService -> {
                    val appContext = requireContext().applicationContext
                    if (appContext.getPrefBoolean(PreferKey.autoTaskService)) {
                        Coroutine.async { AutoTaskScheduler.refresh(appContext) }
                    } else {
                        AutoTaskScheduler.cancelAll(appContext)
                    }
                }

                "recordLog" -> LogUtils.upLevel()
            }
        }

        override fun onPreferenceTreeClick(preference: Preference): Boolean {
            when (preference.key) {
                "myMore" -> openMore.launch(
                    Intent(requireContext(), ConfigActivity::class.java).putExtra("configTag", ConfigTag.MY_MORE)
                )
                "bookSourceManage" -> startActivity<BookSourceActivity>()
                "autoTaskManage" -> startActivity<AutoTaskActivity>()
                "replaceManage" -> startActivity<ReplaceRuleActivity>()
                "dictRuleManage" -> startActivity<DictRuleActivity>()
                "txtTocRuleManage" -> startActivity<TxtTocRuleActivity>()
                "bookmark" -> startActivity<AllBookmarkActivity>()
                "setting" -> startActivity<ConfigActivity> {
                    putExtra("configTag", ConfigTag.OTHER_CONFIG)
                }

                "web_dav_setting" -> startActivity<ConfigActivity> {
                    putExtra("configTag", ConfigTag.BACKUP_CONFIG)
                }

                "theme_setting" -> startActivity<ConfigActivity> {
                    putExtra("configTag", ConfigTag.THEME_CONFIG)
                }

                "fileManage" -> startActivity<FileManageActivity>()
                "readRecord" -> startActivity<ReadRecordActivity>()
                "about" -> startActivity<AboutActivity>()
                "exit" -> requireActivity().run {
                    if (isMore) setResult(RESULT_EXIT_MAIN)
                    finish()
                }
            }
            return super.onPreferenceTreeClick(preference)
        }


    }
}
