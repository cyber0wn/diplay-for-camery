package com.shilapi.xcertplay.btprobe

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ProbeReportStoreTest {
    @Test fun appendsPreserveExistingEvidenceAcrossProcessRestart() = withStore { file ->
        file.writeText("previous\n")
        val store = ProbeReportStore(file)
        assertEquals("previous\nnext\n", store.append("next\n"))
        assertEquals("previous\nnext\n", file.readText())
        assertEquals(file.readText(), ProbeReportStore(file).read())
    }

    @Test fun displayTailIsBoundedWithoutRewritingEveryEntry() = withStore { file ->
        val store = ProbeReportStore(file, 5, 1024)
        store.append("12345")
        assertEquals("34567", store.append("67"))
        assertEquals("1234567", file.readText())
    }

    @Test fun compactionKeepsNewestEvidenceAndNoTemporaryFile() = withStore { file ->
        val store = ProbeReportStore(file, 5, 6)
        store.append("12345")
        assertEquals("34567", store.append("67"))
        assertEquals("34567", file.readText())
        assertFalse(java.io.File(file.path + ".tmp").exists())
    }

    @Test fun clearDiscardsCachedAndPersistedHistory() = withStore { file ->
        val store = ProbeReportStore(file)
        store.append("old")
        store.clear()
        assertEquals("", store.read())
        assertEquals("new", store.append("new"))
        assertEquals("new", file.readText())
    }

    @Test fun unicodeCompactionUsesBytesAndPreservesCharacters() = withStore { file ->
        val store = ProbeReportStore(file, 4, 8)
        store.append("中文")
        assertEquals("中文测试", store.append("测试"))
        assertEquals("中文测试", file.readText())
    }

    private fun withStore(action: (java.io.File) -> Unit) {
        val directory = Files.createTempDirectory("probe-report-test").toFile()
        try { action(java.io.File(directory, "report.txt")) }
        finally { directory.deleteRecursively() }
    }
}
