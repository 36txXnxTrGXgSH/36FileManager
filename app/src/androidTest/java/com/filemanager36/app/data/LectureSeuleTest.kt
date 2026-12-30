package com.filemanager36.app.data

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Là où Android interdit d'écrire, la raison est dite et rien n'est fait à moitié : on lisait
 * « 0 copié(s), 1 échec(s) : photo.jpg », ou « archive endommagée » pour une archive saine.
 */
@RunWith(AndroidJUnit4::class)
class LectureSeuleTest {

    /** Lisible par tous, jamais inscriptible, sur toutes les versions. */
    private val system = File("/system")
    private val why = "Ce dossier est en lecture seule"
    private lateinit var dir: File

    @Before
    fun prepare() {
        dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "essai-lecture-seule")
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun nettoie() { dir.deleteRecursively() }

    @Test
    fun chaque_operation_dit_la_raison() {
        val file = File(dir, "a.txt").apply { writeText("a") }
        assertEquals(why, FileOperations.readOnlyReason(system))
        assertEquals(why, FileOperations.newFolder(system, "x36").exceptionOrNull()?.message)
        assertEquals(why, FileOperations.rename(File(system, "etc"), "etc36").exceptionOrNull()?.message)
        assertEquals(listOf(why), TreeCopier.run(listOf(file), system, move = false).failed)
        assertEquals(why, FileOperations.zip(listOf(file), File(system, "a.zip")).exceptionOrNull()?.message)

        val archive = FileOperations.zip(listOf(file), File(dir, "a.zip")).getOrThrow()
        val refused = runCatching { Archives.extract(archive, system) }.exceptionOrNull()
        assertEquals(why, refused?.let { Archives.describe(it) })
    }

    @Test
    fun deplacer_ce_qui_ne_peut_etre_efface_ne_laisse_pas_de_copie() {
        val out = TreeCopier.run(listOf(File(system, "etc/hosts")), dir, move = true)
        assertEquals(0, out.succeeded)
        assertTrue(out.failed.toString(), out.failed.single().startsWith(why) && "copiez" in out.failed.single())
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun un_dossier_ordinaire_n_est_pas_refuse_et_rien_n_y_reste() {
        assertNull(FileOperations.readOnlyReason(dir))
        assertNull(FileOperations.readOnlyReason(null))
        assertEquals(emptyList<String>(), dir.list()!!.toList())
    }

    @Test
    fun carte_sd_avant_android_11() {
        assumeTrue(Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
        val card = File("/storage").listFiles().orEmpty()
            .find { it.name != "self" && it.name != "emulated" && it.isDirectory }
        assumeTrue("pas de carte SD sur cet appareil", card != null)
        val said = FileOperations.readOnlyReason(card)
        assertTrue("$card : $said", said != null && "ne peut pas y écrire" in said)
    }
}
