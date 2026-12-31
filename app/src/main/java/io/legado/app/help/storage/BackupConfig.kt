package io.legado.app.help.storage

import io.legado.app.R
import io.legado.app.constant.PreferKey
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonObject
import splitties.init.appCtx

/**
 * AI 校对的本机密钥、供应商选择与发送授权状态仅限本机生效，在备份与恢复两侧统一排除。
 */
internal val aiProofreadDeviceLocalPrefKeys = setOf(
    PreferKey.aiProofread,
    PreferKey.aiProofreadApiUrl,
    PreferKey.aiProofreadApiKey,
    PreferKey.aiProofreadModel,
    PreferKey.aiProofreadTimeout,
    PreferKey.aiProofreadDisableThinking,
    PreferKey.aiProofreadProviders,
    PreferKey.aiProofreadActiveProviderId,
    PreferKey.aiProofreadConsentVersion,
    PreferKey.aiProofreadAutoBackground,
    PreferKey.aiProofreadAutoApply,
    PreferKey.aiProofreadIncludeContext,
    PreferKey.aiProofreadAutoExtractContext,
    PreferKey.aiProofreadIncludeBookMemo,
    PreferKey.aiProofreadPrevChapters,
    PreferKey.aiProofreadMaxContextChars,
    PreferKey.aiProofreadCustomPrompt,
    PreferKey.aiProofreadMaxChunkChars,
    PreferKey.aiProofreadExperimentalPatchMode,
)

/**
 * 备份配置
 */
@Suppress("ConstPropertyName")
object BackupConfig {

    private val ignoreConfigPath = FileUtils.getPath(appCtx.filesDir, "restoreIgnore.json")
    val ignoreConfig: HashMap<String, Boolean> by lazy {
        val file = FileUtils.createFileIfNotExist(ignoreConfigPath)
        val json = file.readText()
        GSON.fromJsonObject<HashMap<String, Boolean>>(json).getOrNull() ?: hashMapOf()
    }

    private const val readConfigKey = "readConfig"
    private const val themeConfigKey = "themeConfig"
    private const val coverConfigKey = "coverConfig"
    private const val localBookKey = "localBook"
    private const val cookieIgnoreKey = "ignoreCookies"
    private const val runtimeSourceCacheIgnoreKey = "ignoreSourceVariables"

    internal const val bookshelfContentKey = "backupBookshelf"
    internal const val localBookContentKey = "backupLocalBooks"
    internal const val annotationContentKey = "backupAnnotations"
    internal const val sourceContentKey = "backupSources"
    internal const val ruleContentKey = "backupRules"
    internal const val historyContentKey = "backupHistory"
    internal const val readRecordCoverContentKey = "backupReadRecordCovers"
    internal const val settingContentKey = "backupSettings"
    internal const val persistedCoverContentKey = "backupPersistedCovers"
    internal const val otherCoverContentKey = "backupOtherCovers"
    internal const val backgroundContentKey = "backupBackgrounds"
    internal const val readingFontContentKey = "backupReadingFonts"
    internal const val cookieContentKey = "backupCookies"
    internal const val cookieFileName = "cookies.json"
    internal const val runtimeSourceCacheContentKey = "backupSourceVariables"
    internal const val runtimeSourceCacheFileName = "runtimeSourceCache.json"
    /** 随备份一起保存的「备份-忽略内容」勾选状态 */
    internal const val ignoreConfigBackupKey = "backupIgnoreConfig"

    val contentKeys = arrayOf(
        bookshelfContentKey,
        localBookContentKey,
        annotationContentKey,
        sourceContentKey,
        ruleContentKey,
        historyContentKey,
        readRecordCoverContentKey,
        settingContentKey,
        persistedCoverContentKey,
        otherCoverContentKey,
        backgroundContentKey,
        readingFontContentKey,
        cookieContentKey,
        runtimeSourceCacheContentKey,
    )

    // Local files, cookies and source variables can only be enabled on this device.
    private const val selectionPrefix = "${PreferKey.backupContent}."
    internal const val lanReadConfigFilteredKey = "${selectionPrefix}lanReadConfigFiltered"
    internal const val lanCoverConfigFilteredKey = "${selectionPrefix}lanCoverConfigFiltered"
    internal val contentSelectionPrefKeys = contentKeys
        .filterNot { it == cookieContentKey || it == runtimeSourceCacheContentKey ||
            it == readingFontContentKey || it == localBookContentKey }
        .associateWith { "$selectionPrefix$it" }

    val contentTitles = arrayOf(
        appCtx.getString(R.string.backup_content_bookshelf),
        appCtx.getString(R.string.backup_content_local_books),
        appCtx.getString(R.string.backup_content_annotations),
        appCtx.getString(R.string.backup_content_sources),
        appCtx.getString(R.string.backup_content_rules),
        appCtx.getString(R.string.backup_content_history),
        appCtx.getString(R.string.backup_content_read_record_covers),
        appCtx.getString(R.string.backup_content_settings),
        appCtx.getString(R.string.backup_content_persisted_covers),
        appCtx.getString(R.string.backup_content_other_covers),
        appCtx.getString(R.string.backup_content_backgrounds),
        appCtx.getString(R.string.backup_content_reading_fonts),
        appCtx.getString(R.string.backup_content_cookies),
        appCtx.getString(R.string.backup_content_source_variables),
    )

    //配置忽略key
    val ignoreKeys = arrayOf(
        readConfigKey,
        PreferKey.themeMode,
        themeConfigKey,
        coverConfigKey,
        PreferKey.bookshelfLayout,
        PreferKey.showRss,
        PreferKey.threadCount,
        localBookKey,
        cookieIgnoreKey,
        runtimeSourceCacheIgnoreKey,
    )

    //配置忽略标题
    val ignoreTitle = arrayOf(
        appCtx.getString(R.string.read_config),
        appCtx.getString(R.string.theme_mode),
        appCtx.getString(R.string.theme_config),
        appCtx.getString(R.string.cover_config),
        appCtx.getString(R.string.bookshelf_layout),
        appCtx.getString(R.string.show_rss),
        appCtx.getString(R.string.thread_count),
        appCtx.getString(R.string.local_book),
        appCtx.getString(R.string.backup_content_cookies),
        appCtx.getString(R.string.backup_content_source_variables),
    )

    //自动忽略keys
    private val ignorePrefKeys = arrayOf(
        PreferKey.defaultCover,
        PreferKey.defaultCoverDark,
        PreferKey.backupPath,
        ignoreConfigBackupKey,
        PreferKey.defaultBookTreeUri,
        PreferKey.webDavDeviceName,
        PreferKey.webDavBookAutoRestore,
        // Only the user on this device can change Web service access and token export.
        PreferKey.jsSourceApiToken,
        PreferKey.jsSourceApiTokenManual,
        PreferKey.jsSourceApiTokenRequired,
        PreferKey.webDangerousOps,
        PreferKey.webLanAccess,
        PreferKey.webAuthEnabled,
        PreferKey.webSessionMinutes,
        PreferKey.webTokenMirror,
        PreferKey.launcherIcon,
        PreferKey.bitmapCacheSize,
        PreferKey.webService,
        PreferKey.mcpService,
        PreferKey.webServiceAutoStart,
        PreferKey.mcpServiceAutoStart,
        PreferKey.webServiceWakeLock,
        PreferKey.readAloudWakeLock,
        PreferKey.audioPlayWakeLock,
    ) + aiProofreadDeviceLocalPrefKeys

    //阅读配置
    private val readPrefKeys = arrayOf(
        PreferKey.readStyleSelect,
        PreferKey.comicStyleSelect,
        PreferKey.mangaRightToLeft,
        PreferKey.disableMangaPageAnim,
        PreferKey.mangaPageAnim,
        PreferKey.showBookMemo,
        PreferKey.shareLayout,
        PreferKey.hideStatusBar,
        PreferKey.hideNavigationBar,
        PreferKey.autoReadSpeed,
        PreferKey.iReaderPageTurnEffect,
        PreferKey.iReaderPageTurnSpeed,
        PreferKey.iReaderPageTurnRefreshInterval,
        PreferKey.iReaderPageTurnReverse,
        PreferKey.iReaderPageTurnReverseLandscape,
        PreferKey.readerMenuConfig,
        PreferKey.showReadTitleChapterNameOnly,
        PreferKey.readPaddingLargeControls,
        PreferKey.clickActionTL,
        PreferKey.clickActionTC,
        PreferKey.clickActionTR,
        PreferKey.clickActionML,
        PreferKey.clickActionMC,
        PreferKey.clickActionMR,
        PreferKey.clickActionBL,
        PreferKey.clickActionBC,
        PreferKey.clickActionBR
    )

    private val themePrefKeys = arrayOf(
        PreferKey.cPrimary,
        PreferKey.cAccent,
        PreferKey.cBackground,
        PreferKey.cBBackground,
        PreferKey.bgImage,
        PreferKey.bgImageBlurring,
        PreferKey.tNavBar,
        PreferKey.cNPrimary,
        PreferKey.cNAccent,
        PreferKey.cNBackground,
        PreferKey.cNBBackground,
        PreferKey.bgImageN,
        PreferKey.bgImageNBlurring,
        PreferKey.tNavBarN
    )

    private val coverPrefKeys = arrayOf(
        PreferKey.readRecordCover,
        PreferKey.readRecordCoverDark,
        PreferKey.useDefaultCover,
        PreferKey.loadCoverOnlyWifi,
        PreferKey.coverShowName,
        PreferKey.coverShowAuthor,
        PreferKey.coverShowNameN,
        PreferKey.coverShowAuthorN,
        PreferKey.coverHorizontal,
        PreferKey.coverTitleAdaptive,
        PreferKey.coverKeepPunctuation,
        PreferKey.coverFont,
        PreferKey.coverCustomFontSize,
        PreferKey.coverTitleLargeSize,
        PreferKey.coverTitleSmallSize,
        PreferKey.coverAuthorLargeSize,
        PreferKey.coverAuthorSmallSize
    )

    fun keyIsNotIgnore(key: String): Boolean {
        return when {
            key.startsWith(selectionPrefix) -> false
            ignorePrefKeys.contains(key) -> false
            ignoreReadConfig && (key in readPrefKeys || key.startsWith(PreferKey.mangaIReaderPrefix)) -> false
            ignoreThemeConfig && themePrefKeys.contains(key) -> false
            ignoreCoverConfig && coverPrefKeys.contains(key) -> false
            PreferKey.themeMode == key && ignoreThemeMode -> false
            PreferKey.bookshelfLayout == key && ignoreBookshelfLayout -> false
            PreferKey.showRss == key && ignoreShowRss -> false
            PreferKey.threadCount == key && ignoreThreadCount -> false
            else -> true
        }
    }

    val ignoreReadConfig: Boolean
        get() = ignoreConfig[readConfigKey] == true
    private val ignoreThemeMode: Boolean
        get() = ignoreConfig[PreferKey.themeMode] == true
    private val ignoreThemeConfig: Boolean
        get() = ignoreConfig[themeConfigKey] == true
    internal val ignoreCoverConfig: Boolean
        get() = ignoreConfig[coverConfigKey] == true
    private val ignoreBookshelfLayout: Boolean
        get() = ignoreConfig[PreferKey.bookshelfLayout] == true
    private val ignoreShowRss: Boolean
        get() = ignoreConfig[PreferKey.showRss] == true
    private val ignoreThreadCount: Boolean
        get() = ignoreConfig[PreferKey.threadCount] == true
    val ignoreLocalBook: Boolean
        get() = ignoreConfig[localBookKey] == true
    val ignoreCookies: Boolean
        get() = ignoreConfig[cookieIgnoreKey] == true

    val ignoreSourceVariables: Boolean
        get() = ignoreConfig[runtimeSourceCacheIgnoreKey] == true

    internal fun contentIsEnabled(key: String): Boolean {
        if (key == cookieContentKey) {
            return ignoreConfig[key] == false
        }
        if (key == runtimeSourceCacheContentKey) {
            return ignoreConfig[key] == false
        }
        if (key == readRecordCoverContentKey || key == readingFontContentKey || key == localBookContentKey) {
            return ignoreConfig[key] == false
        }
        return ignoreConfig[key] != true
    }

    internal fun restoreContentSelection(preferences: Map<String, *>) {
        var changed = false
        for ((key, prefKey) in contentSelectionPrefKeys) {
            val enabled = preferences[prefKey] as? Boolean ?: continue
            if (enabled == contentIsEnabled(key)) continue
            ignoreConfig[key] = !enabled
            changed = true
        }
        if (changed) saveIgnoreConfig()
    }

    fun saveIgnoreConfig() {
        val json = GSON.toJson(ignoreConfig)
        FileUtils.createFileIfNotExist(ignoreConfigPath).writeText(json)
    }

    // ignoreConfig also stores backup opt-ins. Never import these or the local data guards.
    private val portableIgnoreKeys = ignoreKeys.filterNot {
        it == localBookKey || it == cookieIgnoreKey || it == runtimeSourceCacheIgnoreKey
    }

    internal fun ignoreSelectionJson(): String =
        GSON.toJson(ignoreConfig.filterKeys { it in portableIgnoreKeys })

    internal fun parseIgnoreSelection(json: String?): Map<String, Any?> {
        if (json.isNullOrBlank()) return emptyMap()
        return GSON.fromJsonObject<Map<String, Any?>>(json).getOrNull().orEmpty()
    }

    // 备份端主动过滤的缺失项不能当成旧版默认值，也不能覆盖本机的忽略选择。
    internal fun shouldRestoreReadDefaults(source: Map<String, *>) =
        !ignoreReadConfig && source[readConfigKey] != true

    internal fun shouldRestoreCoverDefaults(source: Map<String, *>) =
        !ignoreCoverConfig && source[coverConfigKey] != true

    internal fun restoreIgnoreConfig(parsed: Map<String, *>) {
        var changed = false
        for (key in portableIgnoreKeys) {
            // A backup may initialize a new device, but must not change an explicit local choice.
            if (key in ignoreConfig) continue
            ignoreConfig[key] = parsed[key] as? Boolean ?: continue
            changed = true
        }
        if (changed) saveIgnoreConfig()
    }

}
