package com.ferry.windows

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class DiagnosticsTest {

    @get:Rule val folder = TemporaryFolder()

    @Test fun `the report holds the logs and this PC's details, but not the pairing key`() {
        File(folder.root, "ferry.log").writeText("this run")
        File(folder.root, "ferry-previous.log").writeText("the run before")
        File(folder.root, "ferry_prefs.properties").writeText("pairing_ed25519_seed=SECRET")
        val report = Diagnostics(folder.root).saveReport(Preferences(Context(folder.root)), folder.newFolder())
        ZipFile(report).use { zip ->
            val files = zip.entries().asSequence().associate { it.name to zip.getInputStream(it).reader().readText() }
            assertEquals(setOf("about.txt", "ferry.log", "ferry-previous.log"), files.keys)
            assertEquals("the run before", files["ferry-previous.log"])
            assertFalse(files.values.any { "SECRET" in it })
            val about = files.getValue("about.txt")
            println(about.substringBefore("== Threads"))
            assertTrue("name Ferry PC" in about && "== Threads" in about)
        }
    }

    @Test fun `the log starts a new file when full, and keeps the last one`() {
        val log = FileLog(folder.root, maxChars = 200)
        (1..10).forEach { log.i("line $it " + "x".repeat(60)) }
        val now = File(folder.root, "ferry.log").readText()
        val before = File(folder.root, "ferry-previous.log").readText()
        assertTrue("line 10 " in now)
        assertTrue(before.isNotEmpty() && "line 10 " !in before)
    }

    @Test fun `details are logged only when asked for`() {
        val log = FileLog(folder.root)
        log.d("hidden")
        log.detailed = true
        log.d("shown")
        val text = File(folder.root, "ferry.log").readText()
        assertTrue("shown" in text && "hidden" !in text)
    }
}
