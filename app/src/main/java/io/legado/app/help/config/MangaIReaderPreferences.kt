package io.legado.app.help.config

import android.content.SharedPreferences
import androidx.preference.PreferenceDataStore
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import io.legado.app.utils.getBooleanCompat

internal fun readMangaPageAnim(prefs: SharedPreferences): Int {
    if (!prefs.contains(PreferKey.mangaPageAnim)) {
        return if (prefs.getBooleanCompat(PreferKey.disableMangaPageAnim, false)) {
            PageAnim.noAnim
        } else PageAnim.scrollPageAnim
    }
    return try {
        prefs.getInt(PreferKey.mangaPageAnim, PageAnim.scrollPageAnim)
    } catch (_: ClassCastException) {
        prefs.all[PreferKey.mangaPageAnim]?.toString()?.toIntOrNull() ?: PageAnim.scrollPageAnim
    }
}

internal fun effectiveMangaPageAnim(requested: Int, nativeAvailable: Boolean): Int = when (requested) {
    PageAnim.noAnim -> PageAnim.noAnim
    PageAnim.ireaderPageAnim -> if (nativeAvailable) requested else PageAnim.scrollPageAnim
    else -> PageAnim.scrollPageAnim
}

// 在加载设置面板前切换存储，避免 XML 默认值写入文字阅读的偏好。
internal class MangaIReaderPreferences(private val prefs: SharedPreferences) : PreferenceDataStore() {
    private fun mangaKey(name: String) = PreferKey.mangaIReaderPrefix + name

    private val effect get() = readIReaderPageTurnEffect(prefs, mangaKey(PreferKey.iReaderPageTurnEffect))
    private val speed get() = readIReaderPageTurnSpeed(prefs, mangaKey(PreferKey.iReaderPageTurnSpeed))
    private val interval get() = readIReaderPageTurnRefreshInterval(
        prefs, mangaKey(PreferKey.iReaderPageTurnRefreshInterval),
    )

    override fun getString(key: String, defValue: String?) = when (key) {
        PreferKey.iReaderPageTurnEffect -> effect.toString()
        PreferKey.iReaderPageTurnSpeed -> speed.toString()
        PreferKey.iReaderPageTurnRefreshInterval -> interval.toString()
        else -> defValue
    }

    override fun putString(key: String, value: String?) {
        prefs.edit().putString(mangaKey(key), value).apply()
    }

    override fun getBoolean(key: String, defValue: Boolean) = prefs.getBooleanCompat(mangaKey(key), defValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(mangaKey(key), value).apply()
    }

    fun options() = IReaderPageTurnOptions(
        effect, speed,
        getBoolean(PreferKey.iReaderPageTurnReverse, false),
        getBoolean(PreferKey.iReaderPageTurnReverseLandscape, false),
        interval,
    )
}
