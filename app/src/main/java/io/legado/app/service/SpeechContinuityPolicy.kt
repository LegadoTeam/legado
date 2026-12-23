package io.legado.app.service

import io.legado.app.model.AudioPlay

/**
 * 换源后朗读是否需要自动播放。
 * 暂停时朗读服务仍在运行(isRun=true, pause=true)，换源不能把暂停状态变成续播。
 */
internal data class SourceChangePlayback(
    val play: Boolean,
)

/**
 * 换源结束、新书内容就绪后是否重启朗读，以及是否自动播放。
 * 返回 null 表示换源前本来就没有在朗读，不需要重启。
 */
internal fun resolveSourceChangePlayback(
    isRun: Boolean,
    isPlaying: Boolean,
): SourceChangePlayback? {
    if (!isRun) return null
    return SourceChangePlayback(play = isPlaying)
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
