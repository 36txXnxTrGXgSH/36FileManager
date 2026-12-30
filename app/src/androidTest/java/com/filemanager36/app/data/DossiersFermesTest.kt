package com.filemanager36.app.data

import android.os.Build
import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Depuis Android 11, « Android/data » et « Android/obb » paraissent vides à toute application. Copier
 * tout le stockage avant de réinitialiser son téléphone doit donc dire qu'ils manquent.
 */
@RunWith(AndroidJUnit4::class)
class DossiersFermesTest {
    private val stockage = Environment.getExternalStorageDirectory()
    private val cible = File(stockage, "essai-dossiers-fermes")

    @Before fun preparer() {
        assumeTrue("Android 8 à 10 laissent lire ces dossiers", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        cible.deleteRecursively(); cible.mkdirs()
    }

    @After fun ranger() { cible.deleteRecursively() }

    @Test fun copier_dit_ce_qui_manque() {
        val r = FileOperations.copyOrMove(listOf(File(stockage, "Android")), cible, move = false)
        assertTrue("rien ne dit que « data » manque : $r", r.hasError)
    }

    @Test fun zipper_dit_ce_qui_manque() {
        val r = FileOperations.zip(listOf(File(stockage, "Android")), File(cible, "Android.zip"))
        assertTrue("archive incomplète rendue sans un mot", r.isFailure)
        assertTrue("${r.exceptionOrNull()?.message}", "Android/data" in r.exceptionOrNull()?.message.orEmpty())
    }
}
