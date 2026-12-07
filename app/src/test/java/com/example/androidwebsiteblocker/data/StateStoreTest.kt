package com.example.androidwebsiteblocker.data

import com.example.androidwebsiteblocker.core.model.BlockMode
import com.example.androidwebsiteblocker.core.model.BlockSet
import com.example.androidwebsiteblocker.core.model.Target
import com.example.androidwebsiteblocker.core.schedule.WeeklySchedule
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StateStoreTest {
    private fun set(i: Int) = BlockSet("s$i", "Set $i", BlockMode.HARD, setOf(Target.App("com.a")), WeeklySchedule(emptyList()), pinHash = "x")

    @Test fun `many quick updates - memory is immediate and disk ends with the newest`() {
        val file = File(Files.createTempDirectory("store").toFile(), "state.json")
        val store = StateStore(file)
        repeat(200) { i ->
            store.update { it.copy(sets = it.sets + set(i)) }
            assertEquals(i + 1, store.state.value.sets.size) // in-memory state never waits for disk
        }
        store.awaitWrites()
        assertEquals(store.state.value, StateStore(file).state.value)
        assertEquals(200, StateStore(file).state.value.sets.size)
    }

    private fun goodFile(): File {
        val file = File(Files.createTempDirectory("store").toFile(), "state.json")
        val store = StateStore(file)
        store.update { it.copy(sets = listOf(set(1), set(2))) }
        store.awaitWrites()
        return file
    }

    private fun corruptCopies(file: File) = file.parentFile!!.listFiles { f -> f.name.startsWith("state.json.corrupt-") }!!.toList()

    @Test fun `unreadable file sets loadError, keeps a copy and the error, and blocks writes`() {
        val file = goodFile()
        file.writeText("{not json")
        val store = StateStore(file, retryDelayMs = 0)
        assertNotNull(store.loadError.value)
        assertEquals(0, store.state.value.sets.size)
        assertTrue(File(file.parentFile, StateStore.ERROR_FILE).readText().contains("Exception"))

        store.update { it.copy(sets = listOf(set(9))) }
        store.awaitWrites()
        assertEquals("{not json", file.readText()) // never overwritten
        assertEquals(0, store.state.value.sets.size)

        val copies = corruptCopies(file)
        assertEquals(1, copies.size)
        assertEquals("{not json", copies.single().readText())
    }

    @Test fun `no duplicate copies of the same unreadable file`() {
        val file = goodFile()
        file.writeText("{not json")
        repeat(3) { StateStore(file, retryDelayMs = 0) }
        val store = StateStore(file, retryDelayMs = 0)
        store.reload()
        assertEquals(1, corruptCopies(file).size)
        file.writeText("{different junk")
        StateStore(file, retryDelayMs = 0)
        assertEquals(2, corruptCopies(file).size)
    }

    @Test fun `reload brings the sets back once the file reads again`() {
        val file = goodFile()
        val good = file.readText()
        file.writeText("{not json")
        val store = StateStore(file, retryDelayMs = 0)
        assertFalse(store.reload())
        assertNotNull(store.loadError.value)

        file.writeText(good)
        assertTrue(store.reload())
        assertNull(store.loadError.value)
        assertEquals(2, store.state.value.sets.size)
        assertEquals(1, store.reloads.value)

        // Saving works again.
        store.update { it.copy(sets = it.sets + set(3)) }
        store.awaitWrites()
        assertEquals(3, StateStore(file).state.value.sets.size)
    }

    @Test fun `missing file is a fresh start, not an error`() {
        val store = StateStore(File(Files.createTempDirectory("store").toFile(), "state.json"))
        assertNull(store.loadError.value)
        assertTrue(store.reload())
    }

    @Test fun `no write when nothing changed`() {
        val file = File(Files.createTempDirectory("store").toFile(), "state.json")
        val store = StateStore(file)
        store.update { it }
        store.awaitWrites()
        assertEquals(false, file.exists())
    }
}
