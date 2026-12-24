package io.legado.app.help.book

import org.junit.Assert.assertEquals
import org.junit.Test

class ContentReversalTest {
    @Test fun `left and right symbols mirror only in text`() {
        for ((original, reversed) in listOf(
            "《我饿了》" to "《了饿我》", "“你好。”" to "“。好你”",
            "3 < 5" to "5 > 3", "A ← B" to "B → A",
            "甲\"乙'丙。丁，戊↑己↓庚" to "庚↓己↑戊，丁。丙'乙\"甲",
        )) {
            assertEquals(reversed, reverseContentText(original))
            assertEquals(original, reverseContentText(reversed))
        }
        for (pair in listOf("“”", "‘’", "【】", "()", "<>", "{}", "[]", "（）", "《》",
            "〈〉", "〖〗", "〔〕", "『』", "「」", "｛｝", "≤≥", "≦≧", "⊆⊇", "⊂⊃",
            "◢◣", "◤◥", "←→", "↖↗", "↙↘", "☜☞", "꧁꧂", "╭╮", "╰╯", "«»",
            "〝〞", "＜＞", "［］", "｢｣")) {
            // Exercise both halves separately so angle brackets cannot be mistaken for markup.
            assertEquals("${pair[1]}甲", reverseContentText("甲${pair[0]}"))
            assertEquals("甲${pair[0]}", reverseContentText("${pair[1]}甲"))
        }
    }

    @Test fun `rich paragraph indentation stays before text and SVG markup is untouched`() {
        val review = """<img src="x,{"style":"text","reviewCount":"3","click":"f('《甲》')"}">"""
        val svg = """<svg viewBox="0 0 24 24" aria-label="《x>y》"><path d="M 1 2 L 3 4" data-text='a<b' /></svg>"""
        val original = "　　《甲乙》$review\r\n\t （丙丁）$review\n【戊己】$svg"
        val reversed = "　　《乙甲》$review\r\n\t （丁丙）$review\n【己戊】$svg"
        assertEquals(reversed, reverseContentText(original))
        assertEquals(original, reverseContentText(reversed))
    }

    @Test fun `plain text keeps Unicode code points and is reversible`() {
        val content = " \r\n甲😀e\u0301𠀀乙\n "
        assertEquals(" \n乙𠀀\u0301e😀甲\n\r ", reverseContentText(content))
        assertEquals(content, reverseContentText(reverseContentText(content)))
    }

    @Test fun `plain text reversal stays per paragraph not per rendered line`() {
        assertEquals("丁丙\n乙甲", reverseContentText("甲乙\n丙丁"))
        assertEquals("　　乙甲", reverseContentText("甲乙　　"))
    }

    @Test fun `display mirroring keeps clusters and swaps paired symbols`() {
        assertEquals("》", mirrorDisplayCluster("《"))
        assertEquals("）", mirrorDisplayCluster("（"))
        assertEquals("←", mirrorDisplayCluster("→"))
        assertEquals("甲", mirrorDisplayCluster("甲"))
        //组合音标是一个字形簇,镜像时不能把重音符号翻到前面
        assertEquals("e\u0301", mirrorDisplayCluster("e\u0301"))
        assertEquals("😀", mirrorDisplayCluster("😀"))
        //ASCII 版本的尖括号也要互换
        assertEquals("<", mirrorDisplayCluster(">"))
        assertEquals(">", mirrorDisplayCluster("<"))
    }

    @Test fun `angle brackets in plain text are mirrored but tags and review markup are not split`() {
        assertEquals("甲>乙", reverseContentText("乙<甲"))
        val review = """<img src="x,{"style":"text","reviewCount":"3","click":"f('《甲》')"}">"""
        val html = """<usehtml><b title="正文">甲&amp;乙</b></usehtml>"""
        assertEquals(
            "丁丙$review\n$html",
            reverseContentText("丙丁$review\n$html"),
        )
    }

    @Test fun `reader images and their nonstandard JSON stay byte for byte unchanged`() {
        val image = """<img src="https://example.com/image.png,{"style":"TEXT","reviewCount":"12","click":"getDP(1,12)","js":"dpurl(12,'正文')"}">"""
        val dataImage = """<img src="data:image/svg+xml;base64,PHN2Zy8+,{'click':'showCmt("1234567890123456789","49")','style':'text'}">"""
        assertEquals("乙甲${dataImage}丁丙", reverseContentText("甲乙${dataImage}丙丁"))
        val content = "甲😀乙$image 丙丁"
        assertEquals("乙😀甲${image}丁丙 ", reverseContentText(content))
        assertEquals(content, reverseContentText(reverseContentText(content)))
        val paragraphs = "甲乙$image\r\n丙丁$image\n"
        assertEquals("乙甲$image\r\n丁丙$image\n", reverseContentText(paragraphs))
        assertEquals(paragraphs, reverseContentText(reverseContentText(paragraphs)))
    }

    @Test fun `complete html scripts tags entities and newpage retain structure`() {
        val html = """<usehtml><b title="正文">甲&amp;乙</b>
<button>@onclick:java.toast('不能反转脚本')</button><img src="a,{"width":"50%"}"></usehtml>"""
        val content = "甲乙$html 丙丁[newpage]<b>戊己</b><!--正文-->"
        assertEquals("乙甲${html}丁丙 [newpage]<b>己戊</b><!--正文-->", reverseContentText(content))
        assertEquals(content, reverseContentText(reverseContentText(content)))
    }
}
