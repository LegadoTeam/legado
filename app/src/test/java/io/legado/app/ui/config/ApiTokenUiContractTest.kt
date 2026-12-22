package io.legado.app.ui.config

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ApiTokenUiContractTest {

    @Test
    fun `token settings expose manual input copy and mirror actions`() {
        val source = readProjectFile(
            "app/src/main/java/io/legado/app/ui/config/OtherConfigFragment.kt"
        )

        assertTrue(source.contains("PreferKey.jsSourceApiTokenManual"))
        assertTrue(source.contains("PreferKey.jsSourceApiTokenCopy"))
        assertTrue(source.contains("PreferKey.webTokenMirror"))
        assertTrue(source.contains("AppConfig.setManualJsSourceApiToken("))
        assertTrue(source.contains("AppConfig.ensureJsSourceApiToken()"))
        assertTrue(source.contains("AppConfig.syncTokenMirror("))
        assertTrue(source.contains("requireContext().sendToClip("))
        assertFalse(source.contains("jsSourceApiTokenRegenerate"))
        assertFalse(source.contains("AppConfig.jsSourceApiToken ="))
    }

    @Test
    fun `token settings are declared in preferences`() {
        val xml = readProjectFile("app/src/main/res/xml/pref_config_other.xml")

        assertTrue(xml.contains("android:key=\"webTokenMirror\""))
        assertTrue(xml.contains("android:key=\"jsSourceApiTokenManual\""))
        assertTrue(xml.contains("android:key=\"jsSourceApiTokenCopy\""))
        assertFalse(xml.contains("android:key=\"jsSourceApiToken\""))
        assertFalse(xml.contains("jsSourceApiTokenRegenerate"))
    }

    @Test
    fun `manual token is encrypted and skips rotation on service start`() {
        val source = readProjectFile("app/src/main/java/io/legado/app/help/config/AppConfig.kt")

        assertTrue(source.contains("ApiTokenCipher.encrypt("))
        assertTrue(source.contains("ApiTokenKeyStore.key()"))
        assertTrue(source.contains("fun onServiceStartToken()"))
        assertTrue(source.contains("ApiToken.shouldRotate("))
    }

    @Test
    fun `manual token write result and decrypt retry are handled`() {
        val source = readProjectFile("app/src/main/java/io/legado/app/help/config/AppConfig.kt")

        assertTrue(source.contains("if (!saved)"))
        assertTrue(source.contains("error(\"写入手动访问令牌失败\")"))
        assertTrue(source.contains("manualTokenRetryAt"))
        assertTrue(source.contains("MANUAL_TOKEN_RETRY_DELAY_MS"))
    }

    @Test
    fun `settings refresh the current token when a service starts`() {
        val source = readProjectFile(
            "app/src/main/java/io/legado/app/ui/config/OtherConfigFragment.kt"
        )

        assertTrue(source.contains("observeEventSticky<String>(EventBus.WEB_SERVICE)"))
        assertTrue(source.contains("observeEventSticky<String>(EventBus.MCP_SERVICE)"))
    }

    private fun readProjectFile(path: String): String {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        val repositoryRoot = generateSequence(userDirectory) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
        requireNotNull(repositoryRoot) { "Repository root not found from $userDirectory" }
        val file = File(repositoryRoot, path)
        require(file.isFile) { "Project file not found: $file" }
        return file.readText()
    }
}
