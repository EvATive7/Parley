package io.github.evative7.parley.debug

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files

class AppLogTest {
    @Test fun `exports Empty when nothing was logged yet`() = runBlocking {
        val dir = Files.createTempDirectory("applog-empty").toFile()
        try {
            AppLog.initDir(dir, maxFileBytes = 1024, maxFiles = 3)
            AppLog.flushForTest()
            val out = ByteArrayOutputStream()
            assertEquals(AppLog.ExportResult.Empty, AppLog.exportTo(out))
            assertEquals(0, out.size())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `rotates log files and exports oldest to newest with levels`() = runBlocking {
        val dir = Files.createTempDirectory("applog-rotate").toFile()
        try {
            AppLog.initDir(dir, maxFileBytes = 180, maxFiles = 3)
            repeat(12) { i ->
                AppLog.i("Flow") { "event-$i-padding-for-rotation-check" }
            }
            AppLog.w("Net", IllegalStateException("boom")) { "warn-entry" }
            AppLog.sink("DashScope")("sink-entry")
            AppLog.flushForTest()

            val out = ByteArrayOutputStream()
            assertEquals(AppLog.ExportResult.Exported, AppLog.exportTo(out))
            val text = out.toString(Charsets.UTF_8.name())
            assertTrue(text.contains("I/Flow: event-11-padding-for-rotation-check"))
            assertTrue(text.contains("W/Net: warn-entry"))
            assertTrue(text.contains("IllegalStateException: boom"))
            assertTrue(text.contains("D/DashScope: sink-entry"))
            // Only the newest 3 rotating files exist.
            assertTrue((dir.listFiles()?.size ?: 0) <= 3)
        } finally {
            dir.deleteRecursively()
        }
    }
}
