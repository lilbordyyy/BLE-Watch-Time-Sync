package io.github.lilbordyyy.watchtimesync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class DataExtractionRulesTest {
    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val requiredExcludedDomains = setOf("root", "file", "database", "sharedpref", "external")

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("android/app", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun parseXml(file: File): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(file).documentElement
    }

    @Test
    fun manifestDisablesBackupAndReferencesDataExtractionRules() {
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val root = parseXml(manifestFile)
        val appNodes = root.getElementsByTagName("application")
        assertEquals(1, appNodes.length)
        val app = appNodes.item(0) as Element

        assertEquals("false", app.getAttributeNS(androidNs, "allowBackup"))
        assertEquals("false", app.getAttributeNS(androidNs, "fullBackupContent"))
        assertEquals(
            "@xml/data_extraction_rules",
            app.getAttributeNS(androidNs, "dataExtractionRules"),
        )
    }

    @Test
    fun dataExtractionRulesExcludeAllDomainsForCloudAndDeviceTransfer() {
        val rulesFile = resolveAppFile("src/main/res/xml/data_extraction_rules.xml")
        val root = parseXml(rulesFile)
        assertEquals("data-extraction-rules", root.tagName)

        for (sectionName in listOf("cloud-backup", "device-transfer")) {
            val sections = root.getElementsByTagName(sectionName)
            assertEquals("Expected one <$sectionName> block", 1, sections.length)
            val section = sections.item(0) as Element

            if (sectionName == "cloud-backup") {
                assertEquals("true", section.getAttribute("disableIfNoEncryptionCapabilities"))
            }

            val includes = section.getElementsByTagName("include")
            assertEquals("<$sectionName> must not include any domains", 0, includes.length)

            val excludes = section.getElementsByTagName("exclude")
            val excludedDomains = mutableMapOf<String, String>()
            for (i in 0 until excludes.length) {
                val node = excludes.item(i) as Element
                val domain = node.getAttribute("domain")
                val path = node.getAttribute("path")
                excludedDomains[domain] = path
            }

            assertEquals(requiredExcludedDomains, excludedDomains.keys)
            for (domain in requiredExcludedDomains) {
                assertNotNull(excludedDomains[domain])
                assertEquals(
                    "<$sectionName> exclude for '$domain' must set path='.'",
                    ".",
                    excludedDomains[domain],
                )
            }
        }
    }
}
