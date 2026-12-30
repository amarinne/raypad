package com.ez.flipperremote.storage

import com.ez.flipperremote.model.ItemKind
import com.ez.flipperremote.ui.ParsedInputs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class StorageFailureScopeTest {

    /** Runs [work] with a recording process-wide crash handler and returns (reported, crashed). */
    private fun runEdit(work: suspend () -> Unit): Pair<List<Throwable>, List<Throwable>> {
        val reported = CopyOnWriteArrayList<Throwable>()
        val crashed = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, err -> crashed.add(err) }
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO).reportingStorageFailures { reported.add(it) }
            runBlocking {
                scope.launch { work() }.join()
                var stillUsable = false
                scope.launch { stillUsable = true }.join()
                assertTrue("One failed edit must not stop later ones", stillUsable)
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        return reported to crashed
    }

    @Test
    fun refusedLibraryEditIsReportedInsteadOfCrashing() {
        val root = Files.createTempDirectory("raypad-edit-refused-").toFile()
        try {
            val repo = LibraryRepository.createForDirectory(root)
            val item = runBlocking {
                repo.saveFile(
                    ItemKind.IR,
                    "TV",
                    "Filetype: IR signals file\nVersion: 1\nname: Power\ntype: parsed\nprotocol: NEC\naddress: 04 00 00 00\ncommand: 08 00 00 00\n",
                )
            }
            File(root, "library_meta.json").writeText("{not valid json")
            val (reported, crashed) = runEdit { repo.togglePin(item.id) }
            assertEquals(1, reported.size)
            assertEquals(emptyList<Throwable>(), crashed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun programmingErrorsStillCrash() {
        val (reported, crashed) = runEdit { error("bug") }
        assertEquals(emptyList<Throwable>(), reported)
        assertEquals(listOf("bug"), crashed.map { it.message })
    }

    @Test
    fun editScopesUseTheReporter() {
        val main = "src/main/java/com/ez/flipperremote"
        val vm = File("$main/ui/MainViewModel.kt").readText()
        assertEquals("Every coordinator edits the library", 3, Regex("scope = editScope,").findAll(vm).count())
        assertFalse(vm.contains("scope = viewModelScope,"))
        for (widget in listOf("QuickIrWidgetProvider", "RemotePadWidgetProvider")) {
            assertTrue(widget, File("$main/widget/$widget.kt").readText().contains(".reportingStorageFailures {"))
        }
    }

    /** A rename starts a parse; a second library update cancels it. The new title must still be parsed. */
    @Test
    fun cancelledCardParseIsNotCountedAsDone() {
        val parsed = ParsedInputs<List<String>, Map<String, Long>>()
        val stamps = mapOf("card.nfc" to 1L)
        parsed.record(listOf("Old title"), stamps)

        val renamed = listOf("New title")
        assertFalse(parsed.matches(renamed, stamps))
        // The first parse was cancelled here, so nothing was recorded.
        assertFalse(parsed.matches(renamed, stamps))
        parsed.record(renamed, stamps)
        assertTrue(parsed.matches(renamed, stamps))
    }
}
