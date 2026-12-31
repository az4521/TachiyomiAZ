package eu.kanade.tachiyomi.domain.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OrphanedDownloadsTest {
    private fun find(
        dirNames: List<String>,
        vararg known: String
    ) = OrphanedDownloads.find(dirNames, known.mapTo(HashSet(), OrphanedDownloads::normalize), "_tmp")

    @Test
    fun `only folders without a chapter are orphaned`() {
        assertEquals(
            listOf("Old group_Ch.1"),
            find(listOf("Group_Ch.1", "Old group_Ch.1", "Ch.2"), "Group_Ch.1", "Ch.2")
        )
    }

    @Test
    fun `everything is orphaned when no chapter is known`() {
        assertEquals(listOf("Ch.1", "Ch.2_tmp"), find(listOf("Ch.1", "Ch.2_tmp")))
    }

    @Test
    fun `an unfinished download belongs to its chapter`() {
        assertEquals(listOf("Ch.2_tmp"), find(listOf("Ch.1_tmp", "Ch.2_tmp"), "Ch.1"))
    }

    @Test
    fun `a chapter whose own name ends like an unfinished download is kept`() {
        assertEquals(emptyList(), find(listOf("Ch.1_tmp"), "Ch.1_tmp"))
    }

    @Test
    fun `case is ignored`() {
        assertEquals(emptyList(), find(listOf("GROUP_ch.1", "ch.2_TMP"), "Group_Ch.1", "Ch.2"))
    }

    @Test
    fun `hidden files are kept`() {
        assertEquals(emptyList(), find(listOf(".nomedia")))
    }

    @Test
    fun `source folders are told apart from other folders`() {
        listOf("MangaDex (EN)", "Some Site (PT-BR)", "Site (Beta) (ALL)").forEach {
            assertTrue(OrphanedDownloads.isSourceDirName(it), it)
        }
        listOf("local", "backup", "automatic", "Photos (old)", "(EN)").forEach {
            assertFalse(OrphanedDownloads.isSourceDirName(it), it)
        }
    }
}
