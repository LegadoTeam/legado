package io.legado.app.ui.book.read

/** Follow the most recently pressed finger, independently of MotionEvent index order. */
internal class FollowPointerTracker {
    private val pressed = ArrayList<Int>(2)
    val activeId: Int get() = pressed.lastOrNull() ?: -1

    fun begin(id: Int) {
        clear()
        pointerDown(id)
    }

    fun pointerDown(id: Int) {
        // A missed UP must not leave a reused id in the handoff order twice.
        pressed.remove(id)
        pressed.add(id)
    }

    /** Only lifting the active finger requires rebasing the scroll origin. */
    fun pointerUp(id: Int): Boolean {
        val changed = activeId == id
        pressed.remove(id)
        return changed
    }

    fun clear() = pressed.clear()
}
