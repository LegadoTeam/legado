package io.legado.app.ui.config

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import androidx.core.app.NotificationManagerCompat
import androidx.appcompat.app.AlertDialog
import androidx.core.view.postDelayed
import androidx.fragment.app.activityViewModels
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import io.legado.app.lib.prefs.SwitchPreference
import com.jeremyliao.liveeventbus.LiveEventBus
import io.legado.app.R
import io.legado.app.constant.EventBus
import io.legado.app.constant.PreferKey
import io.legado.app.databinding.DialogEditCodeBinding
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.help.AppFreezeMonitor
import io.legado.app.help.DispatchersMonitor
import io.legado.app.help.config.AppConfig
import io.legado.app.help.http.Cronet
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.prefs.fragment.PreferenceFragment
import io.legado.app.lib.theme.primaryColor
import io.legado.app.model.CheckSource
import io.legado.app.model.ImageProvider
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.receiver.SharedReceiverActivity
import io.legado.app.service.McpService
import io.legado.app.service.ServiceAutoStart
import io.legado.app.service.WebService
import io.legado.app.ui.book.import.showBookSaveFolderDialog
import io.legado.app.ui.file.HandleFileContract
import io.legado.app.ui.video.config.SettingsDialog
import io.legado.app.ui.widget.code.addJsonPattern
import io.legado.app.ui.widget.number.NumberPickerDialog
import io.legado.app.ui.dict.ColorDictProtocol
import io.legado.app.utils.LogUtils
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefString
import io.legado.app.utils.observeEventSticky
import io.legado.app.utils.sendToClip
import io.legado.app.utils.isJsonObject
import io.legado.app.utils.postEvent
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.putPrefString
import io.legado.app.utils.removePref
import io.legado.app.utils.restart
import io.legado.app.utils.setEdgeEffectColor
import io.legado.app.utils.showDialogFragment
import io.legado.app.utils.supportsPromotedNotifications
import io.legado.app.utils.toastOnUi
import splitties.init.appCtx

/**
 * 其它设置
 */
class OtherConfigFragment : PreferenceFragment(),
    SharedPreferences.OnSharedPreferenceChangeListener {

    private val viewModel by activityViewModels<ConfigViewModel>()
    private val packageManager = appCtx.packageManager
    private val componentName = ComponentName(
        appCtx,
        SharedReceiverActivity::class.java.name
    )
    private val localBookTreeSelect = registerForActivityResult(HandleFileContract()) {
        it.uri?.let { treeUri ->
            AppConfig.defaultBookTreeUri = treeUri.toString()
        }
    }

    private var onlyUpdateReadPref: Preference? = null
    private val webAuthEnabled: Boolean
        get() = ServiceAutoStart.preferences(requireContext()).getBoolean(PreferKey.webAuthEnabled, false)

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        putPrefBoolean(PreferKey.processText, isProcessTextEnabled())
        addPreferencesFromResource(R.xml.pref_config_other)
        findPreference<Preference>(PreferKey.externalDictApp)?.apply {
            upExternalDictSummary(this)
            setOnPreferenceClickListener {
                showExternalDictChooser()
                true
            }
        }
        val startupPrefs = ServiceAutoStart.preferences(requireContext())
        val sessionMinutes = findPreference<Preference>(PreferKey.webSessionMinutes)
        sessionMinutes?.isVisible = webAuthEnabled
        val deviceKeys = listOf(
            PreferKey.webServiceAutoStart, PreferKey.mcpServiceAutoStart,
            PreferKey.webLanAccess, PreferKey.webAuthEnabled
        )
        for (key in deviceKeys) {
            findPreference<SwitchPreference>(key)?.apply {
                isChecked = startupPrefs.getBoolean(key, key == PreferKey.webLanAccess)
                setOnPreferenceChangeListener { _, enabled ->
                    startupPrefs.edit().putBoolean(key, enabled == true).apply()
                    if (key == PreferKey.webAuthEnabled) {
                        sessionMinutes?.isVisible = enabled == true
                    }
                    if ((key == PreferKey.webLanAccess || key == PreferKey.webAuthEnabled) &&
                        WebService.isRun
                    ) {
                        WebService.start(requireContext())
                    }
                    true
                }
            }
        }
        upPreferenceSummary(PreferKey.userAgent, AppConfig.userAgent)
        upPreferenceSummary(PreferKey.preDownloadNum, AppConfig.preDownloadNum.toString())
        upPreferenceSummary(PreferKey.threadCount, AppConfig.threadCount.toString())
        upPreferenceSummary(PreferKey.webPort, AppConfig.webPort.toString())
        upPreferenceSummary(PreferKey.webSessionMinutes, AppConfig.webSessionMinutes.toString())
        upPreferenceSummary(PreferKey.mcpPort, AppConfig.mcpPort.toString())
        findPreference<EditTextPreference>(PreferKey.jsSourceApiTokenManual)?.let { preference ->
            preference.isPersistent = false
            preference.text = AppConfig.manualJsSourceApiToken.orEmpty()
            upManualTokenSummary(preference)
            preference.setOnPreferenceChangeListener { _, newValue ->
                if (!AppConfig.setManualJsSourceApiToken(newValue?.toString())) {
                    toastOnUi(R.string.js_source_api_token_save_failed)
                    return@setOnPreferenceChangeListener false
                }
                if (WebService.isRun && webAuthEnabled) {
                    WebService.start(requireContext())
                }
                preference.text = AppConfig.manualJsSourceApiToken.orEmpty()
                upManualTokenSummary(preference)
                upCurrentTokenSummary()
                true
            }
            preference.setOnBindEditTextListener { editText ->
                editText.inputType =
                    InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_CLASS_TEXT
                editText.setSelection(editText.text.length)
            }
        }
        upCurrentTokenSummary()
        // 服务启动会轮换自动令牌，页面开着时也要刷新显示
        observeEventSticky<String>(EventBus.WEB_SERVICE) { upCurrentTokenSummary() }
        observeEventSticky<String>(EventBus.MCP_SERVICE) { upCurrentTokenSummary() }
        findPreference<Preference>(PreferKey.jsSourceApiTokenCopy)?.setOnPreferenceClickListener {
            val token = AppConfig.ensureJsSourceApiToken()
            if (token.isNullOrBlank()) {
                toastOnUi(R.string.js_source_api_token_save_failed)
            } else {
                upCurrentTokenSummary()
                requireContext().sendToClip(token)
                toastOnUi(R.string.js_source_api_token_copied)
            }
            true
        }
        findPreference<SwitchPreference>(PreferKey.webTokenMirror)?.setOnPreferenceChangeListener { _, newValue ->
            AppConfig.syncTokenMirror(newValue == true)
            true
        }
        AppConfig.defaultBookTreeUri?.let {
            upPreferenceSummary(PreferKey.defaultBookTreeUri, it)
        }
        findPreference<Preference>("moveLegacyBooks")?.apply {
            isVisible = LocalBookStorage.legacyDir.list()?.isNotEmpty() == true
            setOnPreferenceClickListener {
                val destination = LocalBookStorage.externalDir
                if (destination == null) {
                    toastOnUi(R.string.move_legacy_books_unavailable)
                } else {
                    alert(
                        getString(R.string.move_legacy_books),
                        getString(R.string.move_legacy_books_confirm, destination.path)
                    ) {
                        okButton { viewModel.moveLegacyBooks() }
                        cancelButton()
                    }
                }
                true
            }
        }
        upPreferenceSummary(PreferKey.checkSource, CheckSource.summary)
        upPreferenceSummary(PreferKey.bitmapCacheSize, AppConfig.bitmapCacheSize.toString())
        upPreferenceSummary(PreferKey.imageRetainNum, AppConfig.imageRetainNum.toString())
        upPreferenceSummary(PreferKey.sourceEditMaxLine, AppConfig.sourceEditMaxLine.toString())
        onlyUpdateReadPref = findPreference<Preference>(PreferKey.onlyUpdateRead)?.also {
            it.isVisible = AppConfig.autoRefreshBook
        }
        findPreference<Preference>(PreferKey.liveUpdateNotifications)?.isVisible =
            canConfigurePromotedNotifications()
    }


    private fun upExternalDictSummary(pref: Preference) {
        val key = getPrefString(PreferKey.externalDictApp).orEmpty()
        pref.summary = if (key.isEmpty()) {
            getString(R.string.external_dict_auto_default)
        } else {
            ColorDictProtocol.queryApps(requireContext(), loadIcons = false)
                .firstOrNull { it.componentKey == key }?.label
                ?: getString(R.string.external_dict_auto_default)
        }
    }

    private fun showExternalDictChooser() {
        val apps = ColorDictProtocol.queryApps(requireContext(), loadIcons = false)
        val labels = ArrayList<String>()
        val keys = ArrayList<String>()
        labels.add(getString(R.string.external_dict_auto_default))
        keys.add("")
        apps.forEach {
            labels.add(it.label)
            keys.add(it.componentKey)
        }
        val current = getPrefString(PreferKey.externalDictApp).orEmpty()
        val checked = keys.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.external_dict_default_app)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                putPrefString(PreferKey.externalDictApp, keys[which])
                findPreference<Preference>(PreferKey.externalDictApp)?.let { upExternalDictSummary(it) }
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        activity?.setTitle(R.string.other_setting)
        preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(this)
        listView.setEdgeEffectColor(primaryColor)
    }

    override fun onDestroy() {
        super.onDestroy()
        preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        when (preference.key) {
            PreferKey.userAgent -> showUserAgentDialog()
            PreferKey.customHosts -> showCustomHostsDialog()
            PreferKey.videoSetting -> showDialogFragment(SettingsDialog(requireActivity()))
            PreferKey.defaultBookTreeUri -> requireContext().showBookSaveFolderDialog(R.string.select_book_folder) {
                localBookTreeSelect.launch(it)
            }

            PreferKey.preDownloadNum -> NumberPickerDialog(requireContext())
                .setTitle(getString(R.string.pre_download))
                .setMaxValue(9999)
                .setMinValue(0)
                .setValue(AppConfig.preDownloadNum)
                .show {
                    AppConfig.preDownloadNum = it
                }

            PreferKey.threadCount -> NumberPickerDialog(requireContext())
                .setTitle(getString(R.string.threads_num_title))
                .setMaxValue(999)
                .setMinValue(1)
                .setValue(AppConfig.threadCount)
                .show {
                    AppConfig.threadCount = it
                }

            PreferKey.webSessionMinutes -> NumberPickerDialog(requireContext())
                .setTitle(getString(R.string.web_session_minutes))
                .setMaxValue(10080)
                .setMinValue(1)
                .setValue(AppConfig.webSessionMinutes)
                .show { AppConfig.webSessionMinutes = it }

            PreferKey.webPort -> NumberPickerDialog(requireContext())
                .setTitle(getString(R.string.web_port_title))
                .setMaxValue(60000)
                .setMinValue(1024)
                .setValue(AppConfig.webPort)
                .show {
                    AppConfig.webPort = it
                }

            PreferKey.mcpPort -> NumberPickerDialog(requireContext())
                .setTitle(getString(R.string.mcp_port_title))
                .setMaxValue(65530)
                .setMinValue(1024)
                .setValue(AppConfig.mcpPort)
                .show {
                    AppConfig.mcpPort = it
                }

            PreferKey.cleanCache -> clearCache()
            PreferKey.uploadRule -> showDialogFragment<DirectLinkUploadConfig>()
            PreferKey.checkSource -> showDialogFragment<CheckSourceConfig>()
            PreferKey.bitmapCacheSize -> {
                NumberPickerDialog(requireContext())
                    .setTitle(getString(R.string.bitmap_cache_size))
                    .setMaxValue(1024)
                    .setMinValue(1)
                    .setValue(AppConfig.bitmapCacheSize)
                    .show {
                        AppConfig.bitmapCacheSize = it
                        ImageProvider.bitmapLruCache.resize(ImageProvider.cacheSize)
                    }
            }
            PreferKey.imageRetainNum -> NumberPickerDialog(requireContext())
                .setTitle(getString(R.string.image_retain_number))
                .setMaxValue(999)
                .setMinValue(0)
                .setValue(AppConfig.imageRetainNum)
                .show {
                    AppConfig.imageRetainNum = it
                }

            PreferKey.sourceEditMaxLine -> {
                NumberPickerDialog(requireContext())
                    .setTitle(getString(R.string.source_edit_text_max_line))
                    .setMaxValue(Int.MAX_VALUE)
                    .setMinValue(10)
                    .setValue(AppConfig.sourceEditMaxLine)
                    .show {
                        AppConfig.sourceEditMaxLine = it
                    }
            }

            PreferKey.clearWebViewData -> clearWebViewData()
            PreferKey.shrinkDatabase -> shrinkDatabase()
        }
        return super.onPreferenceTreeClick(preference)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            PreferKey.preDownloadNum -> {
                upPreferenceSummary(key, AppConfig.preDownloadNum.toString())
            }

            PreferKey.threadCount -> {
                upPreferenceSummary(key, AppConfig.threadCount.toString())
                postEvent(PreferKey.threadCount, "")
            }

            PreferKey.webSessionMinutes -> {
                upPreferenceSummary(key, AppConfig.webSessionMinutes.toString())
                if (WebService.isRun && webAuthEnabled) {
                    WebService.start(requireContext())
                }
            }

            PreferKey.webPort -> {
                upPreferenceSummary(key, AppConfig.webPort.toString())
                if (WebService.isRun) WebService.start(requireContext())
            }

            PreferKey.mcpPort -> {
                upPreferenceSummary(key, AppConfig.mcpPort.toString())
                if (McpService.isRun) {
                    McpService.restart(requireContext())
                }
            }

            PreferKey.jsSourceApiTokenRequired -> {
                if (McpService.isRun) {
                    McpService.restart(requireContext())
                }
            }

            PreferKey.defaultBookTreeUri -> {
                upPreferenceSummary(key, AppConfig.defaultBookTreeUri)
            }

            PreferKey.recordLog -> {
                AppConfig.recordLog = appCtx.getPrefBoolean(PreferKey.recordLog)
                LogUtils.upLevel()
                LogUtils.logDeviceInfo()
                LiveEventBus.config().enableLogger(AppConfig.recordLog)
                AppFreezeMonitor.init(appCtx)
                DispatchersMonitor.init()
            }

            PreferKey.cronet -> if (appCtx.getPrefBoolean(PreferKey.cronet)) {
                Cronet.preDownload()
            }

            PreferKey.processText -> sharedPreferences?.let {
                setProcessTextEnable(it.getBoolean(key, true))
            }

            PreferKey.showDiscovery, PreferKey.showRss -> postEvent(EventBus.NOTIFY_MAIN, true)
            PreferKey.language -> listView.postDelayed(1000) {
                appCtx.restart()
            }

            PreferKey.userAgent -> listView.post {
                upPreferenceSummary(PreferKey.userAgent, AppConfig.userAgent)
            }

            PreferKey.checkSource -> listView.post {
                upPreferenceSummary(PreferKey.checkSource, CheckSource.summary)
            }

            PreferKey.bitmapCacheSize -> {
                upPreferenceSummary(key, AppConfig.bitmapCacheSize.toString())
            }

            PreferKey.imageRetainNum -> {
                upPreferenceSummary(key, AppConfig.imageRetainNum.toString())
            }

            PreferKey.sourceEditMaxLine -> {
                upPreferenceSummary(key, AppConfig.sourceEditMaxLine.toString())
            }

            PreferKey.autoRefresh -> {
                val isEnabled = sharedPreferences?.getBoolean(key, false) ?: false
                onlyUpdateReadPref?.isVisible = isEnabled
            }

            PreferKey.liveUpdateNotifications -> {
                if (
                    supportsPromotedNotifications() &&
                    sharedPreferences?.getBoolean(key, false) == true &&
                    !NotificationManagerCompat.from(requireContext())
                        .canPostPromotedNotifications()
                ) {
                    val intent = promotedNotificationSettingsIntent()
                    if (intent.resolveActivity(requireContext().packageManager) != null) {
                        startActivity(intent)
                    } else {
                        putPrefBoolean(PreferKey.liveUpdateNotifications, false)
                        toastOnUi(R.string.tip_cannot_jump_setting_page)
                    }
                }
            }
        }
    }

    private fun canConfigurePromotedNotifications(): Boolean {
        if (!supportsPromotedNotifications()) return false
        val context = requireContext()
        return NotificationManagerCompat.from(context).canPostPromotedNotifications() ||
            promotedNotificationSettingsIntent().resolveActivity(context.packageManager) != null
    }

    private fun promotedNotificationSettingsIntent() =
        Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().packageName)
        }

    override fun onResume() {
        super.onResume()
        upCurrentTokenSummary()
    }

    private fun upManualTokenSummary(preference: Preference) {
        preference.summary = if (AppConfig.hasManualJsSourceApiToken) {
            getString(R.string.js_source_api_token_configured)
        } else {
            getString(R.string.js_source_api_token_summary)
        }
    }

    private fun upCurrentTokenSummary() {
        val preference = findPreference<Preference>(PreferKey.jsSourceApiTokenCopy) ?: return
        val token = AppConfig.jsSourceApiToken
        preference.summary = if (token.isNullOrBlank()) {
            getString(R.string.js_source_api_token_copy_summary)
        } else {
            token
        }
    }

    private fun upPreferenceSummary(preferenceKey: String, value: String?) {
        val preference = findPreference<Preference>(preferenceKey) ?: return
        when (preferenceKey) {
            PreferKey.preDownloadNum -> preference.summary =
                getString(R.string.pre_download_s, value)

            PreferKey.threadCount -> preference.summary = getString(R.string.threads_num, value)
            PreferKey.webPort -> preference.summary = getString(R.string.web_port_summary, value)
            PreferKey.webSessionMinutes -> preference.summary = getString(R.string.web_session_summary, value)
            PreferKey.mcpPort -> preference.summary = getString(R.string.mcp_port_summary, value)
            PreferKey.bitmapCacheSize -> preference.summary =
                getString(R.string.bitmap_cache_size_summary, value)
            PreferKey.imageRetainNum -> preference.summary =
                getString(R.string.image_retain_number_summary, value)

            PreferKey.sourceEditMaxLine -> preference.summary =
                getString(R.string.source_edit_max_line_summary, value)

            else -> if (preference is ListPreference) {
                val index = preference.findIndexOfValue(value)
                // Set the summary to reflect the new value.
                preference.summary = if (index >= 0) preference.entries[index] else null
            } else {
                preference.summary = value
            }
        }
    }

    @SuppressLint("InflateParams")
    private fun showUserAgentDialog() {
        alert(getString(R.string.user_agent)) {
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater).apply {
                editView.hint = getString(R.string.user_agent)
                editView.setText(AppConfig.userAgent)
            }
            customView { alertBinding.root }
            okButton {
                val userAgent = alertBinding.editView.text?.toString()
                if (userAgent.isNullOrBlank()) {
                    removePref(PreferKey.userAgent)
                } else {
                    putPrefString(PreferKey.userAgent, userAgent)
                }
            }
            cancelButton()
        }
    }

    @SuppressLint("InflateParams")
    private fun showCustomHostsDialog() {
        alert(getString(R.string.custom_hosts)) {
            val alertBinding = DialogEditCodeBinding.inflate(layoutInflater).apply {
                editViewC.hint = getString(R.string.json_format)
                editView.addJsonPattern()
                editView.setText(AppConfig.customHosts)
            }
            customView { alertBinding.root }
            okButton {
                val customHosts = alertBinding.editView.text?.toString()
                if (customHosts.isJsonObject()) {
                    putPrefString(PreferKey.customHosts, customHosts!!)
                } else {
                    removePref(PreferKey.customHosts)
                }
            }
            cancelButton()
        }
    }

    private fun clearCache() {
        requireContext().alert(
            titleResource = R.string.clear_cache,
            messageResource = R.string.sure_del
        ) {
            okButton {
                viewModel.clearCache()
            }
            noButton()
        }
    }

    private fun shrinkDatabase() {
        alert(R.string.sure, R.string.shrink_database) {
            okButton {
                viewModel.shrinkDatabase()
            }
            noButton()
        }
    }

    private fun clearWebViewData() {
        alert(R.string.clear_webview_data, R.string.sure_del) {
            okButton {
                viewModel.clearWebViewData()
            }
            noButton()
        }
    }

    private fun isProcessTextEnabled(): Boolean {
        return packageManager.getComponentEnabledSetting(componentName) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }

    private fun setProcessTextEnable(enable: Boolean) {
        if (enable) {
            packageManager.setComponentEnabledSetting(
                componentName,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
            )
        } else {
            packageManager.setComponentEnabledSetting(
                componentName,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP
            )
        }
    }

}
