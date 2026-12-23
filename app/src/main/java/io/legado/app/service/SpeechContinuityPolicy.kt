package io.legado.app.service

import io.legado.app.model.AudioPlay

/**
 * 换源结束后需要恢复的朗读状态。
 * 暂停时服务仍在运行(isRun=true, pause=true)，换源不能把暂停状态变成续播。
 */
internal enum class SourceChangeResume {
    None,
    Play,
    Pause,
}

internal fun resolveSourceChangeResume(
    isRun: Boolean,
    isPlaying: Boolean,
): SourceChangeResume {
    return when {
        !isRun -> SourceChangeResume.None
        isPlaying -> SourceChangeResume.Play
        else -> SourceChangeResume.Pause
    }
}

/**
 * 朗读进度写回可见阅读位置前的目标校验。
 * 换源后章节序号可能完全不变，仅比较序号会把旧书的进度写进新书。
 */
internal fun canSyncSpeechProgressToReader(
    speechBookUrl: String?,
    speechChapterUrl: String?,
    speechChapterIndex: Int,
    readerBookUrl: String?,
    readerChapterUrl: String?,
    readerChapterIndex: Int,
): Boolean {
    if (speechChapterIndex < 0 || speechChapterIndex != readerChapterIndex) return false
    if (speechBookUrl.isNullOrEmpty() || readerBookUrl.isNullOrEmpty()) return false
    if (speechBookUrl != readerBookUrl) return false
    if (!speechChapterUrl.isNullOrEmpty() && !readerChapterUrl.isNullOrEmpty() &&
        speechChapterUrl != readerChapterUrl
    ) {
        return false
    }
    return true
}

/**
 * 沉浸听书自动播完一章后的目标章节；null 表示沿用默认的下一章逻辑(顺序播放或结束)。
 * 随机模式在任意章节结束后都按随机选章，而不是只在最后一章才随机。
 */
internal fun resolveImmersiveAutoAdvanceChapter(
    playMode: AudioPlay.PlayMode?,
    currentIndex: Int,
    chapterCount: Int,
    randomIndex: (Int) -> Int = { bound -> kotlin.random.Random.nextInt(bound) },
): Int? {
    if (chapterCount <= 0 || currentIndex < 0) return null
    return when (playMode) {
        AudioPlay.PlayMode.SINGLE_LOOP -> currentIndex
        AudioPlay.PlayMode.LIST_LOOP -> if (currentIndex >= chapterCount - 1) 0 else null
        AudioPlay.PlayMode.RANDOM -> {
            if (chapterCount <= 1) {
                null
            } else {
                val picked = randomIndex(chapterCount)
                if (picked !in 0 until chapterCount || picked == currentIndex) {
                    (currentIndex + 1) % chapterCount
                } else {
                    picked
                }
            }
        }

        else -> null
    }
}

/**
 * 段落模式下的朗读起点。
 * 段落朗读只认章内字符位置：调用方明确指定了页码或页内偏移(拖动进度条、跳章)时才换算，
 * 否则沿用当前游标，避免从页首重读。
 */
internal fun resolveParagraphPlaybackPosition(
    pageStartPosition: Int?,
    pageIndex: Int,
    startPos: Int,
    currentPageIndex: Int,
    currentPosition: Int,
): Int {
    val current = currentPosition.coerceAtLeast(0)
    val explicitPosition = startPos != 0 || pageIndex != currentPageIndex
    if (!explicitPosition) return current
    if (pageStartPosition == null) return current
    return (pageStartPosition + startPos.coerceAtLeast(0)).coerceAtLeast(0)
}
