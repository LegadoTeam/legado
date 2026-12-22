package io.legado.app.ui.config

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsPaneTest {
    @Test fun disabledByDefaultEvenOnLargeWindows() {
        assertFalse(useSettingsPanes(false, 1280, 800))
    }

    @Test fun enabledOnlyWhenTheCurrentWindowFitsBothPanes() {
        assertTrue(useSettingsPanes(true, 600, 480))
        assertTrue(useSettingsPanes(true, 660, 720))
        assertTrue(useSettingsPanes(true, 1024, 768))
        assertFalse(useSettingsPanes(true, 599, 480))
        assertFalse(useSettingsPanes(true, 600, 479))
        assertFalse(useSettingsPanes(true, 390, 840))
        assertFalse(useSettingsPanes(true, 850, 390))
    }
}
