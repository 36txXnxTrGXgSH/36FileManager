package com.filemanager36.app.audit

import com.filemanager36.app.data.FileItem
import com.filemanager36.app.data.StorageRepo
import com.filemanager36.app.data.StorageVolumeInfo
import com.filemanager36.app.data.MediaRepository
import com.filemanager36.app.data.SortField
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class TriTest {
    /** Le tri des catégories a été accéléré : il doit rendre exactement le même ordre. */
    @Test fun meme_ordre_qu_avant() {
        val hasard = Random(36)
        val items = List(2_000) { i ->
            val nom = buildString { repeat(1 + hasard.nextInt(3)) { append("aAbBéÉzZ019 _-"[hasard.nextInt(14)]) } } + ".jpg"
            FileItem("/s/$i/$nom", nom, false, hasard.nextLong(20), hasard.nextLong(20), false, -1)
        }
        for (champ in SortField.entries) for (croissant in listOf(true, false)) {
            val cmp = when (champ) {
                SortField.NAME -> compareBy<FileItem> { it.name.lowercase() }
                SortField.SIZE -> compareBy { it.size }
                SortField.DATE -> compareBy { it.lastModified }
            }
            assertEquals(
                "$champ croissant=$croissant",
                items.sortedWith(if (croissant) cmp else cmp.reversed()).map { it.path },
                MediaRepository.sort(items, champ, croissant).map { it.path }
            )
        }
    }

    @Test
    fun `la racine d'un stockage porte son nom, pas son numero`() {
        val volumes = listOf(
            StorageVolumeInfo("Stockage interne", "/storage/emulated/0", false, false, 0, 0, true, true),
            StorageVolumeInfo("SDCARD", "/storage/1A2B-3C4D", true, false, 0, 0, true, false)
        )
        assertEquals("Stockage interne", StorageRepo.labelOf("/storage/emulated/0", volumes))
        assertEquals("SDCARD", StorageRepo.labelOf("/storage/1A2B-3C4D", volumes))
        assertEquals("Photos", StorageRepo.labelOf("/storage/emulated/0/Photos", volumes))
        assertEquals("/", StorageRepo.labelOf("/", emptyList()))
    }
}
