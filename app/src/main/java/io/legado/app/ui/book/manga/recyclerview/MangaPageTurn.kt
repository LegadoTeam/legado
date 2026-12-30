package io.legado.app.ui.book.manga.recyclerview

import android.view.ViewTreeObserver
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import io.legado.app.help.config.MangaIReaderPreferences
import io.legado.app.lib.eink.IReaderDisplaySettings
import io.legado.app.model.ReadManga
import io.legado.app.ui.book.manga.entities.BaseMangaPage
import io.legado.app.ui.book.manga.entities.MangaPage
import io.legado.app.ui.book.read.page.IReaderTurnResult
import io.legado.app.ui.book.read.page.NativePageTurnRefreshSession
import io.legado.app.ui.book.read.page.prepareTurn
import io.legado.app.utils.defaultSharedPreferences

internal class MangaPageTurn(
    private val view: WebtoonRecyclerView,
    private val layout: MangaLayoutManager,
    private val adapter: MangaAdapter,
    private val onFailure: () -> Unit,
    private val reading: () -> Boolean,
) : ViewTreeObserver.OnPreDrawListener {
    private val preferences = MangaIReaderPreferences(view.context.defaultSharedPreferences)
    private val refresh = NativePageTurnRefreshSession()
    private val gate = MangaTurnGate()
    private var prepared: IReaderTurnResult? = null

    init {
        IReaderDisplaySettings.warmUp()
    }

    fun scrollBy(dx: Int, dy: Int) {
        val before = anchor()
        view.scrollBy(dx, dy)
        if (view.nativePageTurn !== this) return
        val listening = gate.hasPending
        gate.request(before, anchor(), layout.reverseLayout)
        if (!gate.hasPending) {
            if (listening) removeListener()
            return
        }
        if (!listening) view.viewTreeObserver.addOnPreDrawListener(this)
        view.invalidate()
    }

    override fun onPreDraw(): Boolean {
        val center = view.currentPagePosition()
        val binding = (view.findViewHolderForAdapterPosition(center) as? MangaAdapter.PageViewHolder)?.binding
        val current = if (binding == null || binding.retry.isVisible) null else anchor(center)
        val ready = binding != null && binding.flProgress.isGone && binding.image.drawable != null &&
            binding.image.tag == current?.imageUrl
        val forward = gate.consume(current, ready)
        if (!gate.hasPending) removeListener()
        if (forward == null || current == null) return true

        prepared = refresh.prepareTurn(view, current.bookUrl, forward, preferences.options())
        if (prepared == IReaderTurnResult.FAILED) {
            view.post { if (view.nativePageTurn === this) onFailure() }
        }
        return true
    }

    private fun removeListener() {
        view.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
    }

    fun cancel() {
        if (gate.hasPending) removeListener()
        gate.clear()
        prepared = null
    }

    fun onDrawn() {
        val result = prepared ?: return
        prepared = null
        when (result) {
            IReaderTurnResult.FULL -> refresh.recordDraw(true)
            IReaderTurnResult.PARTIAL -> refresh.recordDraw(false)
            else -> Unit
        }
    }

    private fun anchor(center: Int = view.currentPagePosition()): MangaTurnAnchor? {
        if (!reading() || !view.isShown || !view.hasWindowFocus() || view.scaleX != 1f ||
            view.scrollState != RecyclerView.SCROLL_STATE_IDLE || center == RecyclerView.NO_POSITION
        ) return null
        val bookUrl = ReadManga.book?.bookUrl ?: return null
        val page = adapter.getItem(center) as? BaseMangaPage ?: return null
        val child = layout.findViewByPosition(center) ?: return null
        val offset = when {
            !adapter.isHorizontal -> view.paddingTop - child.top
            layout.reverseLayout -> child.right - (view.width - view.paddingRight)
            else -> view.paddingLeft - child.left
        }
        return MangaTurnAnchor(
            bookUrl, view.display?.rotation ?: 0, page.chapterIndex, page.index, offset,
            (page as? MangaPage)?.mImageUrl,
        )
    }
}
