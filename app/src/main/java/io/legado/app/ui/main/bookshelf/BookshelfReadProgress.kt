package io.legado.app.ui.main.bookshelf

import android.graphics.Color
import android.widget.TextView
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.legado.app.R
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.readProgress
import io.legado.app.help.book.readSimulating
import io.legado.app.help.config.AppConfig
import io.legado.app.help.config.BookshelfReadProgressMode
import io.legado.app.lib.theme.accentColor
import io.legado.app.ui.widget.text.BadgeView
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.dpToPx
import io.legado.app.utils.gone
import io.legado.app.utils.visible
import kotlin.math.roundToInt

fun BadgeView.updateBookshelfUnread(book: Book) {
    val updated = book.lastCheckCount > 0
    val unread = book.getUnreadChapterNum()
    setHighlight(updated)
    setBadgeCount(unread)
    // 已读到末章时只显示更新圆点，不虚增未读章数。
    if (updated && unread == 0 && book.durChapterIndex > 0 && !book.isLocal && !book.readSimulating()) {
        contentDescription = context.getString(R.string.auto_task_book_update_title, book.name)
        visible()
    } else {
        contentDescription = null
    }
}

fun LinearProgressIndicator.updateBookshelfReadProgress(
    book: Book,
    percentView: TextView? = null,
) {
    val progressFraction = book.readProgress()
        ?.takeIf { AppConfig.showBookshelfReadProgress }
    if (progressFraction == null) {
        gone()
        percentView?.gone()
        return
    }

    val progressPercent = (progressFraction * 100).roundToInt()
    val accent = context.accentColor
    setIndicatorColor(accent)
    trackColor = ColorUtils.withAlpha(accent, Color.alpha(trackColor) / 255f)
    trackThickness = BookshelfReadProgressMode
        .thicknessDp(AppConfig.bookshelfReadProgressMode)
        .dpToPx()
    progress = progressPercent
    visible()
    percentView?.apply {
        text = "$progressPercent%"
        visible()
    }
}
