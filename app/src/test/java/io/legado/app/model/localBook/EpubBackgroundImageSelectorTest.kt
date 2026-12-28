package io.legado.app.model.localBook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * CSS 选择器解析：块注释与换行不应并入选择器分组，导致 body 类规则被跳过。
 */
class EpubBackgroundImageSelectorTest {

    @Test
    fun `plain body class selector keeps the class name`() {
        assertEquals("qmp0001", bodySelectorClass("body.qmp0001"))
    }

    @Test
    fun `comment before selector and newline do not hide the body class`() {
        assertEquals("qmp0000", bodySelectorClass("/*全面屏*/\n\nbody.qmp0000"))
    }

    @Test
    fun `multiple classes on body are not a single match`() {
        assertNull(bodySelectorClass("body.plate.dark"))
    }

    @Test
    fun `descendant combinator selector does not match body class`() {
        assertNull(bodySelectorClass("body.plate .icon"))
    }

    @Test
    fun `id selector does not match body class`() {
        assertNull(bodySelectorClass("body#plate"))
    }

    @Test
    fun `non-body element selector does not match body class`() {
        assertNull(bodySelectorClass("div.qmp0000"))
    }

    @Test
    fun `child combinator selector does not match body class`() {
        assertNull(bodySelectorClass("body>.plate"))
        assertNull(bodySelectorClass("body + .plate"))
        assertNull(bodySelectorClass("body ~ .plate"))
    }

    @Test
    fun `pseudo class and grouped selectors do not match body class`() {
        assertNull(bodySelectorClass("body.plate:hover"))
        assertNull(bodySelectorClass("body.plate, .icon"))
        assertNull(bodySelectorClass("body.plate *"))
    }
}
