package com.markreader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which entry a file opened again takes over, and what is given up when one leaves the list. */
class RecentFilesTest {

    private fun file(uri: String, at: Long, name: String = "notes.md", hash: String? = "h") =
        RecentFile(uri, name, at, hash)

    private fun record(current: List<RecentFile>, opened: RecentFile, vararg lasting: String) =
        recordRecentFile(current, opened) { it in lasting }

    private val RecentFilesUpdate.uris get() = files.map { it.uri }

    @Test
    fun `a file opened again moves to the front`() {
        val update = record(listOf(file("a", 2, "a.md"), file("b", 1, "b.md")), file("b", 3, "b.md"))
        assertEquals(listOf("b", "a"), update.uris)
        assertEquals(RecentFileRecord("b"), update.record)
        assertEquals(emptyList<String>(), update.dropped)
    }

    @Test
    fun `the same lent file under a new URI replaces its old entry`() {
        val update = record(listOf(file("lent1", 1)), file("lent2", 2))
        assertEquals(listOf("lent2"), update.uris)
        assertEquals(RecentFileRecord("lent2", replacedUri = "lent1"), update.record)
        assertEquals(listOf("lent1"), update.dropped)
    }

    @Test
    fun `a lent file already listed with lasting access keeps that entry`() {
        val update = record(listOf(file("other", 2, "o.md"), file("own", 1)), file("lent", 3), "own")
        assertEquals(listOf("own", "other"), update.uris)
        assertEquals(3L, update.files.first().lastOpenedMillis)
        assertEquals(RecentFileRecord("own"), update.record)
    }

    @Test
    fun `lasting access replaces a lent entry`() {
        val update = record(listOf(file("lent", 1)), file("own", 2), "own")
        assertEquals(listOf("own"), update.uris)
        assertEquals("lent", update.record.replacedUri)
    }

    @Test
    fun `two files with lasting access stay two files`() {
        val update = record(listOf(file("own1", 1)), file("own2", 2), "own1", "own2")
        assertEquals(listOf("own2", "own1"), update.uris)
        assertNull(update.record.replacedUri)
    }

    @Test
    fun `another name, other contents or no known contents is another file`() {
        val current = listOf(file("a", 3, name = "x.md"), file("b", 2, hash = "other"), file("c", 1, hash = null))
        assertEquals(listOf("new", "a", "b", "c"), record(current, file("new", 4)).uris)
        assertEquals(listOf("new", "c"), record(listOf(file("c", 1, hash = null)), file("new", 4, hash = null)).uris)
    }

    @Test
    fun `the oldest file is dropped past the cap`() {
        val full = (0 until MAX_RECENT_FILES).map { file("f$it", 100L - it, "f$it.md") }
        val update = record(full, file("new", 200))
        assertEquals(MAX_RECENT_FILES, update.files.size)
        assertEquals(listOf("f${MAX_RECENT_FILES - 1}"), update.dropped)
    }
}
