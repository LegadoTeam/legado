package io.legado.app.help.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPasswordStateVerifyTest {

    @Test
    fun verifyEncryptedBackupEntries() {
        val encrypted = BackupAES("correct-pass").encryptBase64("[]")
        val state = BackupPasswordState.Required(mapOf(BackupConfig.cookieFileName to encrypted))
        assertTrue(state.verify("correct-pass"))
        assertFalse(state.verify("wrong-pass"))
        assertFalse(state.verify(""))
    }

    @Test
    fun verifyLegacyPlainEntriesAndNotRequired() {
        val state = BackupPasswordState.Required(
            mapOf(BackupConfig.runtimeSourceCacheFileName to "[]")
        )
        assertTrue(state.verify("any-pass"))
        assertFalse(state.verify(""))
    }
}
