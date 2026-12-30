package com.filemanager36.app.data

import android.os.Build
import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Noms que le stockage partagé refuse depuis Android 11 (`: * ? " < > |`), et qu'il acceptait
 * avant. Un document Google Drive ou un fichier de Mac en contient souvent.
 */
@RunWith(AndroidJUnit4::class)
class NomsTest {
    private val racine = File(Environment.getExternalStorageDirectory(), "audit-noms")
    private val recent = Build.VERSION.SDK_INT >= 30

    @Before fun ouvrir() { racine.deleteRecursively(); assertTrue(racine.mkdirs()) }
    @After fun fermer() { racine.deleteRecursively() }

    @Test fun nom_adapte_seulement_si_le_support_le_refuse() {
        assertEquals("Été & co.txt", FileOperations.storableName(racine, "Été & co.txt"))
        val nom = "Réunion 14:30 ?.txt"
        val adapte = FileOperations.storableName(racine, nom)
        assertEquals(if (recent) "Réunion 14_30 _.txt" else nom, adapte)
        assertTrue(File(racine, adapte).createNewFile())
        assertEquals("un essai a laissé un fichier", listOf(adapte), racine.list().orEmpty().toList())
    }

    @Test fun renommer_dit_quel_caractere_est_refuse() {
        val f = File(racine, "a.txt").apply { writeText("x") }
        val r = FileOperations.rename(f, "a:b?.txt")
        if (recent) {
            assertEquals("Caractère refusé dans un nom : : ?", r.exceptionOrNull()?.message)
            assertTrue(f.exists())
        } else assertTrue(r.isSuccess)
    }

    /** Depuis Android 11, un tel dossier se crée, mais aucun fichier ne peut y entrer. */
    @Test fun dossier_ou_rien_ne_pourrait_entrer_refuse() {
        val r = FileOperations.newFolder(racine, "Photos <2026>")
        if (recent) {
            assertEquals("Caractère refusé dans un nom : < >", r.exceptionOrNull()?.message)
            assertEquals("un dossier inutilisable est resté", emptyList<String>(), racine.list().orEmpty().toList())
        } else assertTrue(File(r.getOrThrow(), "a.txt").createNewFile())
    }

    /** Copier un dossier venu d'un téléphone plus ancien : le nom en cause est dit, pas « Operation not permitted ». */
    @Test fun copie_dans_un_dossier_au_nom_refuse_dit_lequel() {
        val source = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "Réunion 14:30").apply { mkdirs() }
        File(source, "note.txt").writeText("x")
        val r = FileOperations.copyOrMove(listOf(source), racine, move = false)
        source.deleteRecursively()
        if (recent) assertTrue("${r.failed}", r.failed.single().contains("à changer dans « Réunion 14:30 »"))
        else assertEquals(emptyList<String>(), r.failed)
    }
}
