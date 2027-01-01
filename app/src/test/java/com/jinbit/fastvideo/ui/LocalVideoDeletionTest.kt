package com.jinbit.fastvideo.ui

import com.jinbit.fastvideo.model.LocalVideoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalVideoDeletionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun create(name: String) = folder.newFile(name).apply { writeText("test") }

    private fun File.item() = LocalVideoItem(this, nameWithoutExtension, length(), lastModified())

    @Test
    fun `delete once per video and report only removed videos and their companion subtitles`() {
        val first = create("first.mp4")
        val second = create("other.mkv")
        val otherFolder = folder.newFolder("elsewhere")
        val third = File(otherFolder, "first.mp4").apply { writeText("video") }
        val subtitles = listOf(
            create("FIRST.srt"), create("first.zh-Hans.VTT"), create("first_en.ass"),
            create("other.ssa"), File(otherFolder, "first.srt").apply { writeText("sub") }
        )
        val kept = listOf(create("first2.srt"), create("first.txt"), create("other.mp4.part"), create("extra.mp4"))
        val result = LocalVideoDeletion.deleteFiles(listOf(first.item(), second.item(), first.item(), third.item()))

        assertEquals(3, result.deleted)
        assertEquals(0, result.failed)
        assertEquals(listOf(first, second, third).map { it.absolutePath }, result.deletedPaths)
        assertEquals(subtitles.map { it.absolutePath }.toSet(), result.subtitlePaths.toSet())
        assertTrue((subtitles + listOf(first, second, third)).none { it.exists() })
        assertTrue(kept.all { it.isFile })
    }

    @Test
    fun `unselected videos with same stem or longer stem keep their subtitles`() {
        val a = create("part.mp4")
        val b = create("movie.mkv")
        val kept = listOf(
            create("part_2.mp4"), create("part_2.zh.srt"), create("part.10.mp4"),
            create("part.10_en.vtt"), create("movie.webm"), create("movie.srt")
        )
        val removed = create("part.en.srt")
        LocalVideoDeletion.deleteFiles(listOf(a.item(), b.item()))
        assertFalse(removed.exists())
        assertTrue(kept.all { it.isFile })
    }

    @Test
    fun `missing and replaced videos fail safely without touching their subtitles or blocking others`() {
        val missing = create("remove_02.mp4").item()
        val resized = create("larger.mp4").item()
        val newer = create("changed.mp4").item()
        val unaffected = create("remove.mp4").item()
        val kept = listOf(create("remove_02.srt"), create("larger.srt"), create("changed.zh.ssa"))
        assertTrue(missing.file.delete())
        resized.file.writeText("replaced")
        assertTrue(newer.file.setLastModified(newer.lastModified - 10_000L))
        val attempted = mutableListOf<File>()
        val result = LocalVideoDeletion.deleteFiles(listOf(missing, resized, newer, unaffected)) {
            attempted.add(it)
            false
        }

        assertTrue(attempted.isEmpty())
        assertEquals(setOf(missing.file.absolutePath, resized.file.absolutePath, newer.file.absolutePath), result.failedPaths)
        assertEquals(listOf(unaffected.file.absolutePath), result.deletedPaths)
        assertTrue(kept.all { it.isFile })
        assertEquals("replaced", resized.file.readText())
        assertTrue(newer.file.isFile)
    }

    @Test
    fun `a video-like folder and a nonvideo file must never be removed`() {
        val directory = folder.newFolder("not-a-video.mp4")
        val data = create("not-a-video.txt")
        val result = LocalVideoDeletion.deleteFiles(listOf(directory.item(), data.item()))
        assertEquals(0, result.deleted)
        assertEquals(2, result.failed)
        assertTrue(directory.isDirectory)
        assertTrue(data.isFile)
    }

    @Test
    fun `MediaStore must remove the actual file and permission errors must not abort the batch`() {
        val blocked = create("blocked.mp4")
        val staleRow = create("stale.mp4")
        val removable = create("removable.mp4")
        val sub = create("blocked.srt")
        val batch = listOf(blocked, staleRow, removable).map { actual ->
            object : File(actual.absolutePath) {
                override fun delete() = false
            }.item()
        }
        val result = LocalVideoDeletion.deleteFiles(batch) { file ->
            when (file.absolutePath) {
                blocked.absolutePath -> throw SecurityException("No permission")
                staleRow.absolutePath -> true
                else -> removable.delete()
            }
        }
        assertEquals(2, result.failed)
        assertEquals(listOf(removable.absolutePath), result.deletedPaths)
        assertTrue(blocked.isFile && staleRow.isFile && sub.isFile)
        assertFalse(removable.exists())
    }
}
