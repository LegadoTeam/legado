package io.legado.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ServiceStartupGateTest {
    @Test
    fun disabledOrAlreadyRunningDoesNotStartLaterInTheSameProcess() {
        for ((enabled, running) in listOf(false to false, false to true, true to true)) {
            val gate = ServiceStartupGate()
            gate.attempt(enabled, running, { error("unexpected start") }, { throw it })
            assertFalse(gate.pending)
            gate.attempt(true, false, { error("unexpected restart") }, { throw it })
        }
    }

    @Test
    fun consumesBeforeDispatchAndOnlyANewProcessCanStartAgain() {
        var attempts = 0
        repeat(2) {
            val gate = ServiceStartupGate()
            gate.attempt(true, false, {
                attempts++
                gate.attempt(true, false, { attempts++ }, { throw it })
            }, { throw it })
            // The service was stopped manually before returning to the app.
            gate.attempt(true, false, { attempts++ }, { throw it })
        }
        assertEquals(2, attempts)
    }

    @Test
    fun tileActionDoesNotPreventTheOtherServiceFromStarting() {
        val web = ServiceStartupGate()
        val mcp = ServiceStartupGate()
        val started = mutableListOf<String>()
        web.skip()
        web.attempt(true, false, { started.add("web") }, { throw it })
        mcp.attempt(true, false, { started.add("mcp") }, { throw it })
        assertEquals(listOf("mcp"), started)
    }

    @Test
    fun systemDenialIsReportedOnceAndDoesNotBlockTheOtherService() {
        for (denial in listOf(IllegalStateException(), SecurityException())) {
            val web = ServiceStartupGate()
            val mcp = ServiceStartupGate()
            val errors = mutableListOf<RuntimeException>()
            var starts = 0
            repeat(2) {
                web.attempt(true, false, { throw denial }, { errors.add(it) })
                mcp.attempt(true, false, { starts++ }, { throw it })
            }
            assertEquals(listOf(denial), errors)
            assertEquals(1, starts)
        }
    }

    @Test
    fun systemBackupAndTransferExcludeLocalConsentAndItsBackupCopy() {
        val xml = listOf(File("src/main/res/xml"), File("app/src/main/res/xml")).first { it.isDirectory }
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val backup = parser.parse(File(xml, "backup_rules.xml"))
        val transfer = parser.parse(File(xml, "data_extraction_rules.xml"))
        val scopes = listOf(
            backup.documentElement,
            transfer.getElementsByTagName("cloud-backup").item(0),
            transfer.getElementsByTagName("device-transfer").item(0)
        )
        for (scope in scopes) {
            val exclusions = scope.childNodes
            val paths = (0 until exclusions.length).map { exclusions.item(it) }
                .filter { it.nodeName == "exclude" }
                .filter { it.attributes.getNamedItem("domain").nodeValue == "sharedpref" }
                .map { it.attributes.getNamedItem("path").nodeValue }
            assertEquals(
                setOf("service_auto_start.xml", "service_auto_start.xml.bak"),
                paths.filter { it.startsWith("service_auto_start.") }.toSet()
            )
        }
    }
}
