package io.legado.app.help.config

import android.content.Context.MODE_PRIVATE
import android.content.SharedPreferences
import android.os.Build
import io.legado.app.BuildConfig
import io.legado.app.R
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.help.book.ResourceThemeGeneration
import io.legado.app.model.localBook.LocalBookStorage
import io.legado.app.utils.GSON
import io.legado.app.utils.canvasrecorder.CanvasRecorderFactory
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.externalFiles
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getCompatColor
import io.legado.app.utils.getPrefBoolean
import io.legado.app.utils.getPrefInt
import io.legado.app.utils.getPrefLong
import io.legado.app.utils.getPrefString
import io.legado.app.utils.isNightMode
import io.legado.app.utils.parseIpsFromString
import io.legado.app.utils.putPrefBoolean
import io.legado.app.utils.putPrefInt
import io.legado.app.utils.putPrefLong
import io.legado.app.utils.putPrefString
import io.legado.app.utils.removePref
import io.legado.app.utils.sysConfiguration
import io.legado.app.utils.toastOnUi
import splitties.init.appCtx
import java.io.File
import java.net.InetAddress

@Suppress("MemberVisibilityCanBePrivate", "ConstPropertyName")
object AppConfig : SharedPreferences.OnSharedPreferenceChangeListener {
    val paragraphReadMode get() = appCtx.getPrefBoolean(PreferKey.paragraphReadMode, false)
    val paragraphReadControls get() = appCtx.getPrefBoolean(PreferKey.paragraphReadControls, true)
    val paragraphReadProgress get() = appCtx.getPrefBoolean(PreferKey.paragraphReadProgress, true)
    val paragraphReadChapterSwipe get() = appCtx.getPrefBoolean(PreferKey.paragraphReadChapterSwipe, false)
    private const val JS_SOURCE_API_PREFS = "js_source_api_credentials"
    private const val JS_SOURCE_API_TOKEN = "token"
    private const val JS_SOURCE_API_MANUAL_TOKEN = "manual_token"
    private const val TOKEN_MIRROR_FILE = "api_token.txt"

    private const val MANUAL_TOKEN_RETRY_DELAY_MS = 60_000L

    @Volatile
    private var cachedManualToken: String? = null

    @Volatile
    private var manualTokenLoaded = false

    @Volatile
    private var manualTokenRetryAt = 0L

    val isCronet: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.cronet)
    val rssVideoUseCronet: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.rssVideoUseCronet, true)
    var showSourceCheckStatus: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showSourceCheckStatus, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.showSourceCheckStatus, value)
    var showSourceBookshelfCount: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showSourceBookshelfCount, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.showSourceBookshelfCount, value)
    var blockSourceNavigation: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.blockSourceNavigation, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.blockSourceNavigation, value)
    var useAntiAlias = appCtx.getPrefBoolean(PreferKey.antiAlias)
    var userAgent: String = getPrefUserAgent()
    var customHosts = appCtx.getPrefString(PreferKey.customHosts)
    var editTheme = appCtx.getPrefInt(PreferKey.editTheme, 0)
    var editThemeDark = appCtx.getPrefInt(PreferKey.editThemeDark, 0)
    var editTemeAuto = appCtx.getPrefBoolean(PreferKey.editTemeAuto)
    var isEInkMode = appCtx.getPrefString(PreferKey.themeMode) == "3"
    var clickActionTL = appCtx.getPrefInt(PreferKey.clickActionTL, 2)
    var clickActionTC = appCtx.getPrefInt(PreferKey.clickActionTC, 2)
    var clickActionTR = appCtx.getPrefInt(PreferKey.clickActionTR, 1)
    var clickActionML = appCtx.getPrefInt(PreferKey.clickActionML, 2)
    var clickActionMC = appCtx.getPrefInt(PreferKey.clickActionMC, 0)
    var clickActionMR = appCtx.getPrefInt(PreferKey.clickActionMR, 1)
    var clickActionBL = appCtx.getPrefInt(PreferKey.clickActionBL, 2)
    var clickActionBC = appCtx.getPrefInt(PreferKey.clickActionBC, 1)
    var clickActionBR = appCtx.getPrefInt(PreferKey.clickActionBR, 1)
    var themeMode = appCtx.getPrefString(PreferKey.themeMode, "0")
    var useDefaultCover = appCtx.getPrefBoolean(PreferKey.useDefaultCover, false)
    var optimizeRender = CanvasRecorderFactory.isSupport
            && appCtx.getPrefBoolean(PreferKey.optimizeRender, false)
    var recordLog = appCtx.getPrefBoolean(PreferKey.recordLog)
    var recordHttpLog = appCtx.getPrefBoolean(PreferKey.recordHttpLog)
    var editFontScale = appCtx.getPrefInt(PreferKey.editFontScale, 16)
    var editNonPrintable = appCtx.getPrefInt(PreferKey.editNonPrintable, 0)
    var editAutoWrap = appCtx.getPrefBoolean(PreferKey.editAutoWrap, true)
    var editAutoComplete = appCtx.getPrefBoolean(PreferKey.editAutoComplete, true)
    var showBoardLine = appCtx.getPrefInt(PreferKey.showBoardLine, 1).coerceIn(1, 5)
    var adaptSpecialStyle = appCtx.getPrefBoolean(PreferKey.adaptSpecialStyle, true)
    var readPaddingLargeControls: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.readPaddingLargeControls, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.readPaddingLargeControls, value)

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            PreferKey.editFontScale -> editFontScale = appCtx.getPrefInt(PreferKey.editFontScale, 16)
            PreferKey.editNonPrintable -> editNonPrintable = appCtx.getPrefInt(PreferKey.editNonPrintable, 0)
            PreferKey.editAutoWrap -> editAutoWrap = appCtx.getPrefBoolean(PreferKey.editAutoWrap, true)
            PreferKey.editAutoComplete -> editAutoComplete = appCtx.getPrefBoolean(PreferKey.editAutoComplete, true)
            PreferKey.showBoardLine ->
                showBoardLine = appCtx.getPrefInt(PreferKey.showBoardLine, 1).coerceIn(1, 5)
            PreferKey.adaptSpecialStyle -> adaptSpecialStyle = appCtx.getPrefBoolean(PreferKey.adaptSpecialStyle, true)

            PreferKey.dThemeName, PreferKey.dNThemeName,
            PreferKey.cPrimary, PreferKey.cNPrimary, PreferKey.cAccent, PreferKey.cNAccent,
            PreferKey.cBackground, PreferKey.cNBackground, PreferKey.cBBackground, PreferKey.cNBBackground,
            PreferKey.bgImage, PreferKey.bgImageN -> ResourceThemeGeneration.changed()

            PreferKey.themeMode -> {
                // Each preference mutation invalidates resources, including A -> B -> A
                // before queued preference callbacks observe the final value.
                themeMode = appCtx.getPrefString(PreferKey.themeMode, "0")
                isEInkMode = themeMode == "3"
                ResourceThemeGeneration.changed()
            }

            PreferKey.clickActionTL -> clickActionTL =
                appCtx.getPrefInt(PreferKey.clickActionTL, 2)

            PreferKey.clickActionTC -> clickActionTC =
                appCtx.getPrefInt(PreferKey.clickActionTC, 2)

            PreferKey.clickActionTR -> clickActionTR =
                appCtx.getPrefInt(PreferKey.clickActionTR, 1)

            PreferKey.clickActionML -> clickActionML =
                appCtx.getPrefInt(PreferKey.clickActionML, 2)

            PreferKey.clickActionMC -> clickActionMC =
                appCtx.getPrefInt(PreferKey.clickActionMC, 0)

            PreferKey.clickActionMR -> clickActionMR =
                appCtx.getPrefInt(PreferKey.clickActionMR, 1)

            PreferKey.clickActionBL -> clickActionBL =
                appCtx.getPrefInt(PreferKey.clickActionBL, 2)

            PreferKey.clickActionBC -> clickActionBC =
                appCtx.getPrefInt(PreferKey.clickActionBC, 1)

            PreferKey.clickActionBR -> clickActionBR =
                appCtx.getPrefInt(PreferKey.clickActionBR, 1)

            PreferKey.readBodyToLh -> ReadBookConfig.readBodyToLh =
                appCtx.getPrefBoolean(PreferKey.readBodyToLh, true)

            PreferKey.useZhLayout -> ReadBookConfig.useZhLayout =
                appCtx.getPrefBoolean(PreferKey.useZhLayout)

            PreferKey.userAgent -> userAgent = getPrefUserAgent()

            PreferKey.customHosts -> {
                customHosts = appCtx.getPrefString(PreferKey.customHosts)
                _hostMap = null
                _addressCache = null
            }

            PreferKey.editTheme -> editTheme = appCtx.getPrefInt(PreferKey.editTheme, 0)

            PreferKey.editThemeDark -> editThemeDark = appCtx.getPrefInt(PreferKey.editThemeDark, 0)

            PreferKey.editTemeAuto -> editTemeAuto = appCtx.getPrefBoolean(PreferKey.editTemeAuto)

            PreferKey.antiAlias -> useAntiAlias = appCtx.getPrefBoolean(PreferKey.antiAlias)

            PreferKey.useDefaultCover -> useDefaultCover =
                appCtx.getPrefBoolean(PreferKey.useDefaultCover, false)

            PreferKey.optimizeRender -> optimizeRender = CanvasRecorderFactory.isSupport
                    && appCtx.getPrefBoolean(PreferKey.optimizeRender, false)

            PreferKey.recordLog -> recordLog = appCtx.getPrefBoolean(PreferKey.recordLog)
            PreferKey.recordHttpLog -> recordHttpLog =
                appCtx.getPrefBoolean(PreferKey.recordHttpLog)

        }
    }

    //dns配置
    private var _hostMap: Map<String, Any?>? = null
    val hostMap: Map<String, Any?>
        get() = _hostMap ?: run {
            val cache = GSON.fromJsonObject<Map<String, Any?>>(customHosts).getOrNull() ?: emptyMap()
            _hostMap = cache
            cache
        }
    private var _addressCache: Map<String, List<InetAddress>>? = null
    val addressCache: Map<String, List<InetAddress>>
        get() = _addressCache ?: run {
            val cache = hostMap.mapNotNull { (host, ipValue) ->
                val addresses = when (ipValue) {
                    is String -> ipValue.parseIpsFromString()
                    is List<*> -> ipValue.parseIpsFromList()
                    else -> null
                }
                addresses?.let { host to it }
            }.toMap()
            _addressCache = cache
            cache
        }
    private fun List<*>.parseIpsFromList(): List<InetAddress> =
        mapNotNull { element ->
            (element as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?.runCatching { InetAddress.getByName(this) }
                ?.getOrNull()
        }

    // 跟随系统时不固定日夜状态。
    val nightModeOverride: Boolean?
        get() = when (themeMode) {
            "1", "3" -> false
            "2" -> true
            else -> null
        }

    var isNightTheme: Boolean
        get() = nightModeOverride ?: sysConfiguration.isNightMode
        set(value) {
            if (isNightTheme != value) {
                if (value) {
                    appCtx.putPrefString(PreferKey.themeMode, "2")
                } else {
                    appCtx.putPrefString(PreferKey.themeMode, "1")
                }
            }
        }
    var showBookname: Int
        get() = appCtx.getPrefInt(PreferKey.showBooknameLayout, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.showBooknameLayout, value)
        }
    var bookshelfMargin: Int
        get() = appCtx.getPrefInt(PreferKey.bookshelfMargin, 12)
        set(value) {
            appCtx.putPrefInt(PreferKey.bookshelfMargin, value)
        }

    var showUnread: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showUnread, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showUnread, value)
        }

    var showLastUpdateTime: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showLastUpdateTime, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showLastUpdateTime, value)
        }

    var showSearchReadRecord: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showSearchReadRecord, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showSearchReadRecord, value)
        }

    /** 全文搜索范围: 0 全书 / 1 向下 / 2 向上, 记住上次选择 */
    var contentSearchScope: Int
        get() = appCtx.getPrefInt(PreferKey.contentSearchScope, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.contentSearchScope, value)
        }

    /** 全文搜索: 是否启用替换净化, 记住上次选择(默认关, 与原行为一致) */
    var contentSearchReplace: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.contentSearchReplace, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.contentSearchReplace, value)
        }

    /** 全文搜索: 是否启用正则模式, 记住上次选择(默认关, 与原行为一致) */
    var contentSearchRegex: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.contentSearchRegex, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.contentSearchRegex, value)
        }

    var bookshelfReadProgressMode: Int
        get() = BookshelfReadProgressMode.resolve(
            appCtx.defaultSharedPreferences.all[PreferKey.bookshelfReadProgressMode],
            appCtx.defaultSharedPreferences.all[PreferKey.showBookshelfReadProgress],
        )
        set(value) {
            val mode = BookshelfReadProgressMode.normalize(value)
            appCtx.putPrefInt(PreferKey.bookshelfReadProgressMode, mode)
            appCtx.putPrefBoolean(
                PreferKey.showBookshelfReadProgress,
                mode != BookshelfReadProgressMode.HIDDEN,
            )
        }

    var showBookshelfReadProgress: Boolean
        get() = bookshelfReadProgressMode != BookshelfReadProgressMode.HIDDEN
        set(value) {
            bookshelfReadProgressMode =
                if (value) BookshelfReadProgressMode.STANDARD else BookshelfReadProgressMode.HIDDEN
        }

    var showBookshelfRecentReading: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showBookshelfRecentReading, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showBookshelfRecentReading, value)
        }

    var showBookshelfStats: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showBookshelfStats, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showBookshelfStats, value)
        }

    var showWaitUpCount: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showWaitUpCount, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showWaitUpCount, value)
        }

    var readBrightness: Int
        get() = if (isNightTheme) {
            appCtx.getPrefInt(PreferKey.nightBrightness, 100)
        } else {
            appCtx.getPrefInt(PreferKey.brightness, 100)
        }
        set(value) {
            if (isNightTheme) {
                appCtx.putPrefInt(PreferKey.nightBrightness, value)
            } else {
                appCtx.putPrefInt(PreferKey.brightness, value)
            }
        }

    val textSelectAble: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.textSelectAble, true)

    val longPressSelectParagraph: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.longPressSelectParagraph, false)

    val twoFingerReplacePreview: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.twoFingerReplacePreview, false)

    val isTransparentStatusBar: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.transparentStatusBar, true)

    val immNavigationBar: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.immNavigationBar, true)

    val disablePredictiveBack: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.disablePredictiveBack, false)

    val screenOrientation: String?
        get() = appCtx.getPrefString(PreferKey.screenOrientation)

    var bookGroupStyle: Int
        get() = appCtx.getPrefInt(PreferKey.bookGroupStyle, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.bookGroupStyle, value)
        }

    var bookshelfLayout: Int
        get() = appCtx.getPrefInt(PreferKey.bookshelfLayout, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.bookshelfLayout, value)
        }

    var saveTabPosition: Int
        get() = appCtx.getPrefInt(PreferKey.saveTabPosition, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.saveTabPosition, value)
        }

    var bookExportFileName: String?
        get() = appCtx.getPrefString(PreferKey.bookExportFileName)
        set(value) {
            appCtx.putPrefString(PreferKey.bookExportFileName, value)
        }

    // 保存 自定义导出章节模式 文件名js表达式
    var episodeExportFileName: String?
        get() = appCtx.getPrefString(PreferKey.episodeExportFileName, "")
        set(value) {
            appCtx.putPrefString(PreferKey.episodeExportFileName, value)
        }

    var bookImportFileName: String?
        get() = appCtx.getPrefString(PreferKey.bookImportFileName)
        set(value) {
            appCtx.putPrefString(PreferKey.bookImportFileName, value)
        }

    var backupPath: String?
        get() = appCtx.getPrefString(PreferKey.backupPath)
        set(value) {
            if (value.isNullOrEmpty()) {
                appCtx.removePref(PreferKey.backupPath)
            } else {
                appCtx.putPrefString(PreferKey.backupPath, value)
            }
        }

    // 书籍保存位置
    var defaultBookTreeUri: String?
        get() = LocalBookStorage.resolveFolder(appCtx.getPrefString(PreferKey.defaultBookTreeUri))
        set(value) {
            if (value.isNullOrEmpty()) {
                appCtx.removePref(PreferKey.defaultBookTreeUri)
            } else {
                appCtx.putPrefString(PreferKey.defaultBookTreeUri, value)
            }
        }

    val showDiscovery: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showDiscovery, true)

    val showDiscoveryFastScroller: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showDiscoveryFastScroller, false)

    var showExploreCategories: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showExploreCategories, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.showExploreCategories, value)

    val showRSS: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showRss, true)

    val autoRefreshBook: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.autoRefresh)

    val onlyUpdateRead: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.onlyUpdateRead)

    var enableReview: Boolean
        get() = BuildConfig.DEBUG && appCtx.getPrefBoolean(PreferKey.enableReview, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.enableReview, value)
        }

    var threadCount: Int
        get() = appCtx.getPrefInt(PreferKey.threadCount, 32)
        set(value) {
            appCtx.putPrefInt(PreferKey.threadCount, value)
        }

    var remoteServerId: Long
        get() = appCtx.getPrefLong(PreferKey.remoteServerId)
        set(value) {
            appCtx.putPrefLong(PreferKey.remoteServerId, value)
        }

    // 添加本地选择的目录
    var importBookPath: String?
        get() = appCtx.getPrefString("importBookPath")
        set(value) {
            if (value == null) {
                appCtx.removePref("importBookPath")
            } else {
                appCtx.putPrefString("importBookPath", value)
            }
        }

    var ttsFlowSys: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.ttsFollowSys, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.ttsFollowSys, value)
        }

    val noAnimScrollPage: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.noAnimScrollPage, false)

    // ListPreference persists strings. Read both strings and numbers so imported
    // preferences cannot crash rendering or accidentally enable an unknown mode.
    var iReaderPageTurnEffect: Int
        get() = readIReaderPageTurnEffect(appCtx.defaultSharedPreferences)
        set(value) = appCtx.putPrefString(
            PreferKey.iReaderPageTurnEffect, (value.takeIf { it in 1..2 } ?: 1).toString(),
        )

    var iReaderPageTurnSpeed: Int
        get() = readIReaderPageTurnSpeed(appCtx.defaultSharedPreferences)
        set(value) = appCtx.putPrefString(PreferKey.iReaderPageTurnSpeed, value.coerceIn(0, 2).toString())

    /** -2 delegates cleaning to the system; positive values explicitly add local page cleaning. */
    var iReaderPageTurnRefreshInterval: Int
        get() = readIReaderPageTurnRefreshInterval(appCtx.defaultSharedPreferences)
        set(value) = appCtx.putPrefString(
            PreferKey.iReaderPageTurnRefreshInterval, normalizeIReaderRefreshInterval(value).toString(),
        )

    var iReaderPageTurnReverse: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.iReaderPageTurnReverse, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.iReaderPageTurnReverse, value)

    var iReaderPageTurnReverseLandscape: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.iReaderPageTurnReverseLandscape, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.iReaderPageTurnReverseLandscape, value)

    const val defaultSpeechRate = 5

    var ttsSpeechRate: Int
        get() = appCtx.getPrefInt(PreferKey.ttsSpeechRate, defaultSpeechRate)
        set(value) {
            appCtx.putPrefInt(PreferKey.ttsSpeechRate, value)
        }

    var ttsTimer: Int
        get() = appCtx.getPrefInt(PreferKey.ttsTimer, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.ttsTimer, value)
        }

    var sleepTimerPreferChapter: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.sleepTimerPreferChapter, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.sleepTimerPreferChapter, value)
        }

    val speechRatePlay: Int get() = if (ttsFlowSys) defaultSpeechRate else ttsSpeechRate

    var chineseConverterType: Int
        get() = appCtx.getPrefInt(PreferKey.chineseConverterType)
        set(value) {
            appCtx.putPrefInt(PreferKey.chineseConverterType, value)
        }

    var systemTypefaces: Int
        get() = appCtx.getPrefInt(PreferKey.systemTypefaces)
        set(value) {
            appCtx.putPrefInt(PreferKey.systemTypefaces, value)
        }

    var elevation: Int
        get() = if (isEInkMode) 0 else appCtx.getPrefInt(
            PreferKey.barElevation,
            AppConst.sysElevation
        )
        set(value) {
            appCtx.putPrefInt(PreferKey.barElevation, value)
        }

    var readUrlInBrowser: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.readUrlOpenInBrowser)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.readUrlOpenInBrowser, value)
        }

    var exportCharset: String
        get() {
            val c = appCtx.getPrefString(PreferKey.exportCharset)
            if (c.isNullOrBlank()) {
                return "UTF-8"
            }
            return c
        }
        set(value) {
            appCtx.putPrefString(PreferKey.exportCharset, value)
        }

    var exportUseReplace: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.exportUseReplace, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.exportUseReplace, value)
        }

    var exportToWebDav: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.exportToWebDav)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.exportToWebDav, value)
        }
    var exportNoChapterName: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.exportNoChapterName)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.exportNoChapterName, value)
        }

    // 是否启用自定义导出 default->false
    var enableCustomExport: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.enableCustomExport, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.enableCustomExport, value)
        }

    var exportType: Int
        get() = appCtx.getPrefInt(PreferKey.exportType)
        set(value) {
            appCtx.putPrefInt(PreferKey.exportType, value)
        }
    var exportPictureFile: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.exportPictureFile, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.exportPictureFile, value)
        }

    var parallelExportBook: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.parallelExportBook, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.parallelExportBook, value)
        }

    var changeSourceCheckAuthor: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.changeSourceCheckAuthor)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.changeSourceCheckAuthor, value)
        }

    var ttsEngine: String?
        get() = appCtx.getPrefString(PreferKey.ttsEngine)
        set(value) {
            appCtx.putPrefString(PreferKey.ttsEngine, value)
        }

    var webSessionMinutes: Int
        get() = appCtx.getPrefInt(PreferKey.webSessionMinutes, 1440).coerceIn(1, 10080)
        set(value) = appCtx.putPrefInt(PreferKey.webSessionMinutes, value)

    var webPort: Int
        get() = appCtx.getPrefInt(PreferKey.webPort, 1122)
        set(value) {
            appCtx.putPrefInt(PreferKey.webPort, value)
        }

    /** Web 接口的危险操作总开关：默认关闭，只读接口不受影响 */
    val webDangerousOps: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.webDangerousOps, false)

    var mcpPort: Int
        get() = appCtx.getPrefInt(PreferKey.mcpPort, 1236)
        set(value) {
            appCtx.putPrefInt(PreferKey.mcpPort, value)
        }

    val jsSourceApiTokenRequired: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.jsSourceApiTokenRequired, true)

    /** 当前生效的令牌：手动令牌优先，其次自动令牌 */
    val jsSourceApiToken: String?
        get() = ApiToken.effectiveToken(manualJsSourceApiToken, autoJsSourceApiToken)

    /** 手动设置的令牌（Keystore 加密保存）；为空表示使用自动令牌 */
    val manualJsSourceApiToken: String?
        get() {
            if (manualTokenLoaded) return cachedManualToken
            val now = System.currentTimeMillis()
            if (now < manualTokenRetryAt) return cachedManualToken
            val stored = apiTokenPrefs().getString(JS_SOURCE_API_MANUAL_TOKEN, null)
            if (stored == null) {
                cachedManualToken = null
                manualTokenLoaded = true
                return null
            }
            val token = runCatching { ApiTokenCipher.decrypt(stored, ApiTokenKeyStore.key()) }
                .onFailure { AppLog.put("读取手动访问令牌失败", it) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            if (token != null) {
                cachedManualToken = token
                manualTokenLoaded = true
                manualTokenRetryAt = 0L
            } else {
                // 解密失败不永久缓存：Keystore 可能只是暂时不可用，稍后重试
                cachedManualToken = null
                manualTokenRetryAt = now + MANUAL_TOKEN_RETRY_DELAY_MS
            }
            return token
        }

    val hasManualJsSourceApiToken: Boolean
        get() = !manualJsSourceApiToken.isNullOrBlank()

    /** 自动生成的令牌（明文偏好，未手动设置时每次服务启动轮换） */
    val autoJsSourceApiToken: String?
        get() = apiTokenPrefs().getString(JS_SOURCE_API_TOKEN, null)

    val webTokenMirrorEnabled: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.webTokenMirror, true)

    /** 服务启动时调用：手动令牌保持不变，自动令牌轮换 */
    fun onServiceStartToken(): String? {
        // 服务启动时给手动令牌一次重新读取的机会，避免临时性解密失败导致误回退
        manualTokenLoaded = false
        manualTokenRetryAt = 0L
        val manual = manualJsSourceApiToken
        if (!ApiToken.shouldRotate(manual)) {
            mirrorJsSourceApiToken(null)
            return manual
        }
        return regenerateJsSourceApiToken()
    }

    /** 确保存在访问令牌；手动令牌优先，自动令牌为空时生成 */
    fun ensureJsSourceApiToken(): String? {
        manualJsSourceApiToken?.takeIf { it.isNotBlank() }?.let { return it }
        val current = autoJsSourceApiToken
        if (!current.isNullOrBlank()) {
            mirrorJsSourceApiToken(current)
            return current
        }
        return regenerateJsSourceApiToken()
    }

    /**
     * 保存或清除手动令牌。
     * 传空值表示回到自动模式，并立即生成新的自动令牌，避免出现空令牌窗口。
     * @return 加密保存是否成功
     */
    fun setManualJsSourceApiToken(value: String?): Boolean {
        val normalized = normalizeJsSourceApiToken(value)
        return runCatching {
            if (normalized == null) {
                if (!clearManualToken()) {
                    error("清除手动访问令牌失败")
                }
                regenerateJsSourceApiToken()
            } else {
                val saved = apiTokenPrefs().edit()
                    .putString(
                        JS_SOURCE_API_MANUAL_TOKEN,
                        ApiTokenCipher.encrypt(normalized, ApiTokenKeyStore.key()),
                    )
                    .commit()
                if (!saved) {
                    error("写入手动访问令牌失败")
                }
                cachedManualToken = normalized
                manualTokenLoaded = true
                manualTokenRetryAt = 0L
                mirrorJsSourceApiToken(null)
            }
            true
        }.onFailure {
            AppLog.put("保存手动访问令牌失败", it)
        }.getOrDefault(false)
    }

    /**
     * 生成新的 32 位自动令牌（旧令牌立即失效），并同步镜像。
     * 写盘失败时返回仍然生效的旧令牌（没有则返回 null），不把未持久化的新值写进镜像。
     */
    fun regenerateJsSourceApiToken(): String? {
        val generated = ApiToken.generate()
        val saved = apiTokenPrefs().edit().putString(JS_SOURCE_API_TOKEN, generated).commit()
        if (!saved) {
            AppLog.put("保存自动访问令牌失败")
            val persisted = autoJsSourceApiToken
            if (!persisted.isNullOrBlank()) {
                mirrorJsSourceApiToken(persisted)
                return persisted
            }
            mirrorJsSourceApiToken(null)
            return null
        }
        mirrorJsSourceApiToken(generated)
        return generated
    }

    /** 外部目录镜像只用于自动令牌；手动令牌一律不落盘到外部目录 */
    fun syncTokenMirror(enabled: Boolean) {
        val token = when {
            !enabled -> null
            hasManualJsSourceApiToken -> null
            else -> ensureJsSourceApiToken()
        }
        mirrorJsSourceApiToken(token, force = true)
    }

    /** 把自动令牌镜像到 /sdcard/Android/data/<包名>/files/api_token.txt，便于 adb 读取 */
    fun mirrorJsSourceApiToken(token: String?, force: Boolean = false) {
        runCatching {
            val file = File(appCtx.externalFiles, TOKEN_MIRROR_FILE)
            ApiToken.mirror(file, token, enabled = force || webTokenMirrorEnabled)
        }.onFailure {
            AppLog.put("写入访问令牌镜像失败", it)
        }
    }

    private fun clearManualToken(): Boolean {
        val cleared = apiTokenPrefs().edit().remove(JS_SOURCE_API_MANUAL_TOKEN).commit()
        if (cleared) {
            cachedManualToken = null
            manualTokenLoaded = true
            manualTokenRetryAt = 0L
        }
        return cleared
    }

    private fun apiTokenPrefs(): SharedPreferences =
        appCtx.getSharedPreferences(JS_SOURCE_API_PREFS, MODE_PRIVATE)

    var tocUiUseReplace: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.tocUiUseReplace)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.tocUiUseReplace, value)
        }

    var tocCountWords: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.tocCountWords, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.tocCountWords, value)
        }

    var readRecordSimpleLayout: Boolean
        get() = appCtx.getPrefBoolean("readRecordSimpleLayout", true)
        set(value) { appCtx.putPrefBoolean("readRecordSimpleLayout", value) }

    var readRecordUseDays: Boolean
        get() = appCtx.getPrefBoolean("readRecordUseDays", false)
        set(value) { appCtx.putPrefBoolean("readRecordUseDays", value) }

    var readRecordShowSeconds: Boolean
        get() = appCtx.getPrefBoolean("readRecordShowSeconds", true)
        set(value) { appCtx.putPrefBoolean("readRecordShowSeconds", value) }

    var readRecordFixedCard: Boolean
        get() = appCtx.getPrefBoolean("readRecordFixedCard", true)
        set(value) { appCtx.putPrefBoolean("readRecordFixedCard", value) }

    val bookMetadataSync: String
        get() = appCtx.getPrefString(PreferKey.bookMetadataSync) ?: "never"

    var enableReadRecord: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.enableReadRecord, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.enableReadRecord, value)
        }

    var enableRssReadRecord: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.enableRssReadRecord, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.enableRssReadRecord, value)
        }

    val autoChangeSource: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.autoChangeSource, true)

    var changeSourceLoadInfo: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.changeSourceLoadInfo)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.changeSourceLoadInfo, value)
        }

    var changeSourceLoadToc: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.changeSourceLoadToc)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.changeSourceLoadToc, value)
        }

    var changeSourceLoadWordCount: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.changeSourceLoadWordCount) ||
                appCtx.getPrefBoolean(PreferKey.changeSourceSortRespondTime) ||
                appCtx.getPrefInt(PreferKey.changeSourceWordCountFilterMode) != 0
        set(value) {
            appCtx.putPrefBoolean(PreferKey.changeSourceLoadWordCount, value)
            if (!value) {
                changeSourceSortRespondTime = false
                changeSourceWordCountFilterMode = 0
            }
        }

    var changeSourceSortRespondTime: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.changeSourceSortRespondTime)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.changeSourceSortRespondTime, value)
        }

    var changeSourceWordCountFilterMode: Int
        get() = appCtx.getPrefInt(PreferKey.changeSourceWordCountFilterMode).coerceIn(0, 2)
        set(value) {
            val mode = value.coerceIn(0, 2)
            appCtx.putPrefInt(PreferKey.changeSourceWordCountFilterMode, mode)
        }

    var changeSourceWordCountFilterMin: Int
        get() = appCtx.getPrefInt(PreferKey.changeSourceWordCountFilterMin)
        set(value) {
            appCtx.putPrefInt(PreferKey.changeSourceWordCountFilterMin, value.coerceAtLeast(0))
        }

    var changeSourceWordCountFilterMax: Int
        get() = appCtx.getPrefInt(PreferKey.changeSourceWordCountFilterMax)
        set(value) {
            appCtx.putPrefInt(PreferKey.changeSourceWordCountFilterMax, value.coerceAtLeast(0))
        }

    var openBookInfoByClickTitle: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.openBookInfoByClickTitle, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.openBookInfoByClickTitle, value)
        }

    var showBookshelfFastScroller: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showBookshelfFastScroller, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showBookshelfFastScroller, value)
        }

    var contentSelectSpeakMod: Int
        get() = appCtx.getPrefInt(PreferKey.contentSelectSpeakMod)
        set(value) {
            appCtx.putPrefInt(PreferKey.contentSelectSpeakMod, value)
        }

    var batchChangeSourceDelay: Int
        get() = appCtx.getPrefInt(PreferKey.batchChangeSourceDelay)
        set(value) {
            appCtx.putPrefInt(PreferKey.batchChangeSourceDelay, value)
        }

    val importKeepName get() = appCtx.getPrefBoolean(PreferKey.importKeepName)
    val importKeepGroup get() = appCtx.getPrefBoolean(PreferKey.importKeepGroup)
    var importKeepEnable: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.importKeepEnable, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.importKeepEnable, value)
        }
    var importShowComment: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.importShowComment, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.importShowComment, value)
        }
    var importReplaceSource: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.importReplaceSource, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.importReplaceSource, value)
        }

    enum class ImportGroupType(val groupKey: String, val addKey: String) {
        BOOK_SOURCE(PreferKey.importLastGroupBookSource, PreferKey.importLastGroupBookSourceAdd),
        RSS_SOURCE(PreferKey.importLastGroupRssSource, PreferKey.importLastGroupRssSourceAdd),
    }

    var importRememberGroup: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.importRememberGroup, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.importRememberGroup, value)
            if (!value) clearImportLastGroups()
        }

    /**
     * 旧版全局分组记忆一次性迁移到按源类型分别保存的新键。
     * 已有的新值保留不覆盖；迁移完成后移除旧全局键，避免清空新分组后又从旧键恢复。
     * 需在读取 [importLastGroup] / [importLastGroupAdd] 之前调用。
     */
    fun migrateImportLastGroups() {
        val prefs = appCtx.defaultSharedPreferences
        val legacyGroup = prefs.getString(PreferKey.importLastGroup, null)
            ?.takeIf { it.isNotEmpty() }
        val legacyAdd = prefs.getBoolean(PreferKey.importLastGroupAdd, false)
        ImportGroupType.entries.forEach { type ->
            // 组名键与添加方式键都未保存时才迁移，避免清空过组名、仅保留添加方式键的类型被旧分组覆盖
            if (!prefs.contains(type.groupKey) && !prefs.contains(type.addKey) && legacyGroup != null) {
                setImportLastGroup(type, legacyGroup)
                setImportLastGroupAdd(type, legacyAdd)
            }
        }
        appCtx.removePref(PreferKey.importLastGroup)
        appCtx.removePref(PreferKey.importLastGroupAdd)
    }

    /** 按源类型读取记住的分组；调用前需先执行 [migrateImportLastGroups]。 */
    fun importLastGroup(type: ImportGroupType): String? =
        appCtx.getPrefString(type.groupKey)

    fun setImportLastGroup(type: ImportGroupType, value: String?) {
        if (value.isNullOrBlank()) appCtx.removePref(type.groupKey)
        else appCtx.putPrefString(type.groupKey, value)
    }

    /** 按源类型读取追加分组标志；调用前需先执行 [migrateImportLastGroups]。 */
    fun importLastGroupAdd(type: ImportGroupType): Boolean =
        appCtx.getPrefBoolean(type.addKey, false)

    fun setImportLastGroupAdd(type: ImportGroupType, value: Boolean) {
        appCtx.putPrefBoolean(type.addKey, value)
    }

    private fun clearImportLastGroups() {
        ImportGroupType.entries.forEach {
            appCtx.removePref(it.groupKey)
            appCtx.removePref(it.addKey)
        }
        appCtx.removePref(PreferKey.importLastGroup)
        appCtx.removePref(PreferKey.importLastGroupAdd)
    }

    val clickImgWay: String?
        get() = appCtx.getPrefString(PreferKey.clickImgWay)

    val highlightActionTrigger: String?
        get() = appCtx.getPrefString(PreferKey.highlightActionTrigger, "click")

    var preDownloadNum
        get() = appCtx.getPrefInt(PreferKey.preDownloadNum, 2)
        set(value) {
            appCtx.putPrefInt(PreferKey.preDownloadNum, value)
        }

    val syncBookProgress get() = appCtx.getPrefBoolean(PreferKey.syncBookProgress, true)

    val syncBookProgressPlus get() = appCtx.getPrefBoolean(PreferKey.syncBookProgressPlus, false)

    val mediaButtonOnExit get() = appCtx.getPrefBoolean("mediaButtonOnExit", true)

    val readAloudByMediaButton
        get() = appCtx.getPrefBoolean(PreferKey.readAloudByMediaButton, false)

    val readAloudStartAtSentence
        get() = appCtx.getPrefString(PreferKey.readAloudStart, "sentence") != "page"

    val readAloudFollowManualPage
        get() = appCtx.getPrefBoolean(PreferKey.readAloudFollowManualPage, false)

    val readAloudSwipePages
        get() = appCtx.getPrefBoolean(PreferKey.readAloudSwipePages, false)

    val readAloudDragSeek
        get() = appCtx.getPrefBoolean(PreferKey.readAloudDragSeek, false)

    val readAloudHighlightColorDay: Int
        get() = appCtx.getPrefInt(
            PreferKey.readAloudHighlightColor,
            appCtx.getCompatColor(R.color.read_aloud_highlight_day),
        )

    val readAloudHighlightColorNight: Int
        get() = appCtx.getPrefInt(
            PreferKey.readAloudHighlightColorNight,
            appCtx.getCompatColor(R.color.read_aloud_highlight_night),
        )

    val readAloudHighlightColor: Int
        get() = if (isNightTheme) readAloudHighlightColorNight else readAloudHighlightColorDay

    val hasCustomReadAloudHighlightColor: Boolean
        get() = appCtx.getPrefBoolean(
            if (isNightTheme) PreferKey.readAloudHighlightColorNightCustom
            else PreferKey.readAloudHighlightColorCustom,
            false,
        )

    val replaceEnableDefault get() = appCtx.getPrefBoolean(PreferKey.replaceEnableDefault, true)

    var manualReplaceRule: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.manualReplaceRule, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.manualReplaceRule, value)

    val webDavDir get() = appCtx.getPrefString(PreferKey.webDavDir, "legado")

    val webDavDeviceName get() = appCtx.getPrefString(PreferKey.webDavDeviceName, Build.MODEL)

    val webDavBookAutoRestore
        get() = appCtx.getPrefBoolean(PreferKey.webDavBookAutoRestore, false)

    /**
     * WebDAV 上保留的备份份数，默认 0 表示**不自动清理**。
     *
     * 之所以默认不清理：已有用户可能积累了大量备份，升级后若默认取一个小数字，
     * 会在下一次备份时把历史备份一次性删掉。设成 0 则对存量用户零影响，
     * 需要清理的用户自行填一个正整数（填 1 即只保留最新一份）。
     */
    val webDavBackupKeepCount: Int
        get() = appCtx.getPrefString(PreferKey.webDavBackupKeepCount)
            ?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    val webDavBookAutoUpload
        get() = appCtx.getPrefBoolean(PreferKey.webDavBookAutoUpload, false)

    val recordHeapDump get() = appCtx.getPrefBoolean(PreferKey.recordHeapDump, false)

    val loadCoverOnlyWifi get() = appCtx.getPrefBoolean(PreferKey.loadCoverOnlyWifi, false)

    val showAddToShelfAlert get() = appCtx.getPrefBoolean(PreferKey.showAddToShelfAlert, true)

    val ignoreAudioFocus get() = appCtx.getPrefBoolean(PreferKey.ignoreAudioFocus, false)

    var pauseReadAloudWhilePhoneCalls
        get() = appCtx.getPrefBoolean(PreferKey.pauseReadAloudWhilePhoneCalls, false)
        set(value) = appCtx.putPrefBoolean(PreferKey.pauseReadAloudWhilePhoneCalls, value)

    val onlyLatestBackup get() = appCtx.getPrefBoolean(PreferKey.onlyLatestBackup, true)

    val autoCheckNewBackup get() = appCtx.getPrefBoolean(PreferKey.autoCheckNewBackup, true)

    val autoBackup get() = appCtx.getPrefBoolean(PreferKey.autoBackup, true)

    val autoBackupWebDav get() = appCtx.getPrefBoolean(PreferKey.autoBackupWebDav, true)

    val autoBackupIntervalDays get() = appCtx.getPrefInt(PreferKey.autoBackupIntervalDays, 1).coerceAtLeast(1)

    val liveUpdateNotifications
        get() = appCtx.getPrefBoolean(PreferKey.liveUpdateNotifications, false)

    val defaultHomePage get() = appCtx.getPrefString(PreferKey.defaultHomePage, "bookshelf")

    val updateToVariant get() = appCtx.getPrefString(PreferKey.updateToVariant, "default_version")

    val streamReadAloudAudio get() = appCtx.getPrefBoolean(PreferKey.streamReadAloudAudio, false)

    var audioSkipOpenCredits: Int
        get() = appCtx.getPrefInt(PreferKey.audioSkipOpenCredits, 0)
        set(value) = appCtx.putPrefInt(PreferKey.audioSkipOpenCredits, value.coerceAtLeast(0))

    var audioSkipCloseCredits: Int
        get() = appCtx.getPrefInt(PreferKey.audioSkipCloseCredits, 0)
        set(value) = appCtx.putPrefInt(PreferKey.audioSkipCloseCredits, value.coerceAtLeast(0))

    var audioCacheTreeUri: String?
        get() = appCtx.getPrefString(PreferKey.audioCacheTreeUri)
        set(value) {
            if (value.isNullOrBlank()) {
                appCtx.removePref(PreferKey.audioCacheTreeUri)
            } else {
                appCtx.putPrefString(PreferKey.audioCacheTreeUri, value)
            }
        }

    val doublePageHorizontal: String?
        get() = appCtx.getPrefString(PreferKey.doublePageHorizontal)

    val progressBarBehavior: String?
        get() = appCtx.getPrefString(PreferKey.progressBarBehavior, "page")

    val keyPageOnLongPress
        get() = appCtx.getPrefBoolean(PreferKey.keyPageOnLongPress, false)

    val volumeKeyPage
        get() = appCtx.getPrefBoolean(PreferKey.volumeKeyPage, true)

    val volumeKeyPageOnPlay
        get() = appCtx.getPrefBoolean(PreferKey.volumeKeyPageOnPlay, true)

    val mouseWheelPage
        get() = appCtx.getPrefBoolean(PreferKey.mouseWheelPage, true)

    val mouseWheelScrollSpeed
        get() = appCtx.getPrefInt(PreferKey.mouseWheelScrollSpeed, 100).coerceIn(10, 400)

    val paddingDisplayCutouts
        get() = appCtx.getPrefBoolean(PreferKey.paddingDisplayCutouts, false)

    var searchScope: String
        get() = appCtx.getPrefString("searchScope") ?: ""
        set(value) {
            appCtx.putPrefString("searchScope", value)
        }

    var searchGroup: String
        get() = appCtx.getPrefString("searchGroup") ?: ""
        set(value) {
            appCtx.putPrefString("searchGroup", value)
        }

    var pageTouchSlop: Int
        get() = appCtx.getPrefInt(PreferKey.pageTouchSlop, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.pageTouchSlop, value)
        }

    val simulationCancelOnReverse: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.simulationCancelOnReverse, false)

    var pageTouchClick: Int
        get() = appCtx.getPrefInt(PreferKey.pageTouchClick, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.pageTouchClick, value)
        }

    val pullToToggleBookmark
        get() = appCtx.getPrefBoolean(PreferKey.pullToToggleBookmark, false)

    var pullBookmarkDistance: Int
        get() = appCtx.getPrefInt(PreferKey.pullBookmarkDistance, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.pullBookmarkDistance, value)
        }

    var bookshelfSort: Int
        get() = appCtx.getPrefInt(PreferKey.bookshelfSort, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.bookshelfSort, value)
        }

    fun getBookSortByGroupId(groupId: Long): Int {
        return appDb.bookGroupDao.getByID(groupId)?.getRealBookSort()
            ?: bookshelfSort
    }

    private fun getPrefUserAgent(): String {
        val ua = appCtx.getPrefString(PreferKey.userAgent)
        if (ua.isNullOrBlank()) {
            return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + BuildConfig.Cronet_Main_Version + " Safari/537.36"
        }
        return ua
    }

    var bitmapCacheSize: Int
        get() = appCtx.getPrefInt(PreferKey.bitmapCacheSize, 50)
        set(value) {
            appCtx.putPrefInt(PreferKey.bitmapCacheSize, value)
        }

    var imageRetainNum: Int
        get() = appCtx.getPrefInt(PreferKey.imageRetainNum, 0)
        set(value) {
            appCtx.putPrefInt(PreferKey.imageRetainNum, value)
        }

    var showReadTitleBarAddition: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showReadTitleAddition, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showReadTitleAddition, value)
        }

    var showReadTitleChapterNameOnly: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showReadTitleChapterNameOnly, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.showReadTitleChapterNameOnly, value)
        }

    var readBarStyleFollowPage: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.readBarStyleFollowPage, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.readBarStyleFollowPage, value)
        }

    var sourceEditMaxLine: Int
        get() {
            val maxLine = appCtx.getPrefInt(PreferKey.sourceEditMaxLine, Int.MAX_VALUE)
            if (maxLine < 10) {
                return Int.MAX_VALUE
            }
            return maxLine
        }
        set(value) {
            appCtx.putPrefInt(PreferKey.sourceEditMaxLine, value)
        }

    var audioPlayUseWakeLock: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.audioPlayWakeLock)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.audioPlayWakeLock, value)
        }

    /** 所有书籍、音频听书和沉浸听书共用的封面旋转总开关。 */
    var coverRotation: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.coverRotation, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.coverRotation, value)
        }

    /** 听书/沉浸听书「质感视效」新 UI 总开关（默认开启）。 */
    var qualityVisual: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.qualityVisual, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.qualityVisual, value)
        }

    var readAloudControlsImmersive: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.readAloudControlsImmersive, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.readAloudControlsImmersive, value)
        }

    var brightnessVwPos: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.brightnessVwPos)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.brightnessVwPos, value)
        }

    fun detectClickArea() {
        if (clickActionTL * clickActionTC * clickActionTR
            * clickActionML * clickActionMC * clickActionMR
            * clickActionBL * clickActionBC * clickActionBR != 0
        ) {
            appCtx.putPrefInt(PreferKey.clickActionMC, 0)
            appCtx.toastOnUi("当前没有配置菜单区域,自动恢复中间区域为菜单.")
        }
    }

    //跳转到漫画界面不使用富文本模式
    val showMangaUi: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.showMangaUi, true)

    //禁用漫画缩放
    var disableMangaScale: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.disableMangaScale, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.disableMangaScale, value)
        }

    var mangaLongClickSaveImage: Boolean
        get() = appCtx.getPrefBoolean(PreferKey.mangaLongClickSaveImage, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.mangaLongClickSaveImage, value)
        }

    var mangaPageAnim: Int
        get() = readMangaPageAnim(appCtx.defaultSharedPreferences)
        set(value) {
            appCtx.defaultSharedPreferences.edit()
                .remove(PreferKey.disableMangaPageAnim)
                .putInt(PreferKey.mangaPageAnim, value)
                .apply()
        }

    //漫画预加载数量
    var mangaPreDownloadNum
        get() = appCtx.getPrefInt(PreferKey.mangaPreDownloadNum, 10)
        set(value) {
            appCtx.putPrefInt(PreferKey.mangaPreDownloadNum, value)
        }

    //点击翻页
    var disableClickScroll
        get() = appCtx.getPrefBoolean(PreferKey.disableClickScroll, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.disableClickScroll, value)
        }

    //漫画滚动速度
    var mangaAutoPageSpeed
        get() = appCtx.getPrefInt(PreferKey.mangaAutoPageSpeed, 3)
        set(value) {
            appCtx.putPrefInt(PreferKey.mangaAutoPageSpeed, value)
        }

    //漫画页脚配置
    var mangaFooterConfig
        get() = appCtx.getPrefString(PreferKey.mangaFooterConfig, "")
        set(value) {
            appCtx.putPrefString(PreferKey.mangaFooterConfig, value)
        }

    //漫画水平滚动
    var enableMangaHorizontalScroll
        get() = appCtx.getPrefBoolean(PreferKey.enableMangaHorizontalScroll, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.enableMangaHorizontalScroll, value)
        }

    var mangaRightToLeft
        get() = appCtx.getPrefBoolean(PreferKey.mangaRightToLeft, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.mangaRightToLeft, value)
        }

    var mangaColorFilter
        get() = appCtx.getPrefString(PreferKey.mangaColorFilter, "")
        set(value) {
            appCtx.putPrefString(PreferKey.mangaColorFilter, value)
        }

    //禁用漫画内标题
    var hideMangaTitle
        get() = appCtx.getPrefBoolean(PreferKey.hideMangaTitle, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.hideMangaTitle, value)
        }

    //开启墨水屏模式
    var enableMangaEInk
        get() = appCtx.getPrefBoolean(PreferKey.enableMangaEInk, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.enableMangaEInk, value)
        }

    var mangaEInkThreshold
        get() = appCtx.getPrefInt(PreferKey.mangaEInkThreshold, 150)
        set(value) {
            appCtx.putPrefInt(PreferKey.mangaEInkThreshold, value)
        }

    var disableHorizontalPageSnap
        get() = appCtx.getPrefBoolean(PreferKey.disableHorizontalPageSnap, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.disableHorizontalPageSnap, value)
        }

    var enableMangaGray
        get() = appCtx.getPrefBoolean(PreferKey.enableMangaGray, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.enableMangaGray, value)
        }

    var welcomeImage
        get() = appCtx.getPrefString(PreferKey.welcomeImage)
        set(value) {
            appCtx.putPrefString(PreferKey.welcomeImage, value)
        }

    var welcomeShowText
        get() = appCtx.getPrefBoolean(PreferKey.welcomeShowText, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.welcomeShowText, value)
        }

    var welcomeShowIcon
        get() = appCtx.getPrefBoolean(PreferKey.welcomeShowIcon, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.welcomeShowIcon, value)
        }

    var welcomeImageDark
        get() = appCtx.getPrefString(PreferKey.welcomeImageDark)
        set(value) {
            appCtx.putPrefString(PreferKey.welcomeImageDark, value)
        }

    var welcomeShowTextDark
        get() = appCtx.getPrefBoolean(PreferKey.welcomeShowTextDark, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.welcomeShowTextDark, value)
        }

    var welcomeShowIconDark
        get() = appCtx.getPrefBoolean(PreferKey.welcomeShowIconDark, true)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.welcomeShowIconDark, value)
        }

    val autoUpdateVariant get() = appCtx.getPrefBoolean("autoUpdateVariant", true)

    var importingGroupName
        get() = appCtx.getPrefString(PreferKey.importingGroupName) ?: "导入中"
        set(value) {
            appCtx.putPrefString(PreferKey.importingGroupName, value)
        }

    var importFailedGroupName
        get() = appCtx.getPrefString(PreferKey.importFailedGroupName) ?: "导入失败"
        set(value) {
            appCtx.putPrefString(PreferKey.importFailedGroupName, value)
        }

    /** 老版本升级时把「导入中」「导入失败」排到「全部」之后，只做一次，之后随用户拖动 */
    var importGroupOrderPlaced
        get() = appCtx.getPrefBoolean(PreferKey.importGroupOrderPlaced, false)
        set(value) {
            appCtx.putPrefBoolean(PreferKey.importGroupOrderPlaced, value)
        }
}

internal fun normalizeJsSourceApiToken(value: String?): String? {
    return value?.trim()?.takeIf { it.isNotEmpty() }
}

