package io.legado.app.service

class SpeechFollowState {

    enum class NextChapterDecision {
        ContinueWithVisibleSync,
        ContinueSpeechOnly,
        Stop
    }

    @Volatile
    var followReadAloudPosition: Boolean = true
        private set

    private var revision = 0L
    @Volatile
    var pendingPosition: Long? = null
        private set
    @Volatile
    var detachedDuringPending: Boolean = false
        private set
    @Volatile
    private var pendingWillFollow: Boolean = false

    val isFollowingOrPendingFollow: Boolean
        @Synchronized
        get() = followReadAloudPosition ||
            (pendingPosition != null && pendingWillFollow && !detachedDuringPending)

    @Synchronized
    fun beginPositionChange(willFollow: Boolean = false): Long {
        val token = ++revision
        pendingPosition = token
        followReadAloudPosition = false
        detachedDuringPending = false
        pendingWillFollow = willFollow
        return token
    }

    @Synchronized
    fun finishPositionChange(token: Long): Boolean {
        if (pendingPosition != token) return false
        pendingPosition = null
        pendingWillFollow = false
        return true
    }

    @Synchronized
    fun cancelPositionChanges() {
        pendingPosition = null
        detachedDuringPending = false
        pendingWillFollow = false
        revision++
    }

    @Synchronized
    fun detachForManualNavigation() {
        followReadAloudPosition = false
        if (pendingPosition != null) {
            detachedDuringPending = true
            pendingWillFollow = false
        }
    }

    @Synchronized
    fun restoreForNewSpeechSession() {
        if (pendingPosition == null) followReadAloudPosition = true
    }

    fun shouldSyncSpeechNavigation(): Boolean {
        return followReadAloudPosition
    }

    fun shouldApplySpeechProgressToVisibleReader(isSpeechPlaying: Boolean): Boolean {
        return isSpeechPlaying && followReadAloudPosition
    }

    fun nextChapterDecision(
        hasNextSpeechChapter: Boolean,
        visibleSyncMoved: Boolean
    ): NextChapterDecision {
        if (!hasNextSpeechChapter) {
            return NextChapterDecision.Stop
        }
        if (visibleSyncMoved) {
            return NextChapterDecision.ContinueWithVisibleSync
        }
        return if (followReadAloudPosition) {
            NextChapterDecision.Stop
        } else {
            NextChapterDecision.ContinueSpeechOnly
        }
    }
}
