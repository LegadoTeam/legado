package io.legado.app.ui.book.audio

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import io.legado.app.R
import io.legado.app.databinding.ItemAudioSubtitleBinding
import io.legado.app.databinding.ViewAudioCoverPageBinding
import io.legado.app.databinding.ViewAudioSubtitlePageBinding
import io.legado.app.lib.theme.ThemeStore
import io.legado.app.utils.ColorUtils
import io.legado.app.utils.dpToPx

/**
 * 听书与沉浸听书共用的横向分页：
 * 第 0 页是旋转封面与当前字幕，向左滑到第 1 页展示全部字幕并可直接点选播放。
 * 没有字幕时只有封面页，不显示可滑动的分页。
 */
class AudioSubtitlePager(
    pagerView: ViewPager2?,
    private val onSelectSubtitle: (Int) -> Unit,
) {
    private val pager = requireNotNull(pagerView)
    val coverBinding: ViewAudioCoverPageBinding =
        ViewAudioCoverPageBinding.inflate(LayoutInflater.from(pager.context))
    val subtitleBinding: ViewAudioSubtitlePageBinding =
        ViewAudioSubtitlePageBinding.inflate(LayoutInflater.from(pager.context))

    private val subtitleAdapter = SubtitleAdapter()
    private var lines: List<String> = emptyList()
    private var activeIndex = -1

    init {
        // 预加载的页面视图需要在 ViewPager2 内部 RecyclerView 中以全尺寸布局
        fun pageParams() = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        coverBinding.root.layoutParams = pageParams()
        subtitleBinding.root.layoutParams = pageParams()
        pager.adapter = CoverAndSubtitleAdapter()
        pager.offscreenPageLimit = 1
        pager.isUserInputEnabled = false
        subtitleBinding.rvSubtitleList.apply {
            layoutManager = LinearLayoutManager(pager.context)
            adapter = subtitleAdapter
        }
    }

    fun setSubtitles(newLines: List<String>) {
        if (lines == newLines) return
        lines = newLines
        subtitleAdapter.notifyDataSetChanged()
        // 固定两页、只切换是否允许用户滑动，避免动态 notifyDataSetChanged
        // 导致复用同一预加载封面视图时发生重复 attach。
        pager.isUserInputEnabled = lines.isNotEmpty()
        if (lines.isEmpty() && pager.currentItem != 0) {
            pager.setCurrentItem(0, false)
        }
    }

    fun setActiveIndex(index: Int, scrollToActive: Boolean = false) {
        if (index == activeIndex && !scrollToActive) return
        val previous = activeIndex
        activeIndex = index
        if (previous in lines.indices && previous != index) subtitleAdapter.notifyItemChanged(previous)
        if (index in lines.indices) {
            subtitleAdapter.notifyItemChanged(index)
            if (scrollToActive) {
                subtitleBinding.rvSubtitleList.scrollToPosition(index)
            }
        }
    }

    fun showSubtitleList() {
        if (lines.isNotEmpty()) pager.setCurrentItem(1, true)
    }

    fun showCover() {
        pager.setCurrentItem(0, true)
    }

    val isShowingSubtitleList: Boolean
        get() = lines.isNotEmpty() && pager.currentItem == 1

    private inner class CoverAndSubtitleAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = 2

        override fun getItemViewType(position: Int): Int = position

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val view: View = if (viewType == 0) coverBinding.root else subtitleBinding.root
            return object : RecyclerView.ViewHolder(view) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
    }

    private inner class SubtitleAdapter : RecyclerView.Adapter<SubtitleViewHolder>() {
        override fun getItemCount(): Int = lines.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SubtitleViewHolder {
            return SubtitleViewHolder(
                ItemAudioSubtitleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            )
        }

        override fun onBindViewHolder(holder: SubtitleViewHolder, position: Int) {
            holder.bind(lines[position], position == activeIndex)
        }
    }

    private inner class SubtitleViewHolder(
        private val binding: ItemAudioSubtitleBinding,
    ) : RecyclerView.ViewHolder(binding.root) {
        private val accent = ThemeStore.accentColor(binding.root.context)
        private val highlight = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(ColorUtils.withAlpha(accent, .20f))
            cornerRadius = 12.dpToPx().toFloat()
        }
        private val normalTextColor = ContextCompat.getColor(
            binding.root.context,
            R.color.md_white_1000,
        )

        fun bind(text: String, active: Boolean) {
            binding.tvSubtitleItem.apply {
                this.text = text.ifEmpty { " " }
                textSize = if (active) 16f else 14f
                setTextColor(if (active) accent else normalTextColor)
                typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                background = if (active) highlight else null
                setOnClickListener { onSelectSubtitle(bindingAdapterPosition) }
            }
        }
    }
}
