package io.legado.app.constant

import androidx.annotation.IntDef

@Suppress("ConstPropertyName")
object PageAnim {

    const val coverPageAnim = 0

    const val slidePageAnim = 1

    const val simulationPageAnim = 2

    const val scrollPageAnim = 3

    const val noAnim = 4

    const val ireaderPageAnim = 5

    // 墨水屏:复用无动画瞬翻 + 自动翻页秒级倒计时条(与上游 ireader 原生特效区分)
    const val eInkPageAnim = 6

    @Target(AnnotationTarget.VALUE_PARAMETER)
    @Retention(AnnotationRetention.SOURCE)
    @IntDef(coverPageAnim, slidePageAnim, simulationPageAnim, scrollPageAnim, noAnim, ireaderPageAnim, eInkPageAnim)
    annotation class Anim

}
