package com.filemanager36.app.data

import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.MainActivity
import com.filemanager36.app.util.FileKind
import com.filemanager36.app.util.Thumbnails
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ConfortTest {
    private val contexte = InstrumentationRegistry.getInstrumentation().targetContext
    private val dossier = File(contexte.cacheDir, "essai-confort").apply { deleteRecursively(); mkdirs() }

    /**
     * Avant Android 9 (Android 10 sur certains Samsung), la demande d'empreinte est une fenêtre
     * AppCompat, qui ferme l'application si son thème ne lui convient pas.
     */
    @Test fun fenetre_d_empreinte_des_vieux_android() {
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activite ->
                // Par son nom : la bibliothèque n'arrive ici qu'à travers celle de la biométrie.
                val type = Class.forName("androidx.appcompat.app.AlertDialog\$Builder")
                val fenetre = type.getConstructor(Context::class.java).newInstance(activite)
                (type.getMethod("create").invoke(fenetre) as Dialog).apply { show(); dismiss() }
            }
        }
    }

    private fun image(nom: String, couleur: Int, date: Long) = File(dossier, nom).apply {
        val b = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888).also { it.eraseColor(couleur) }
        outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        setLastModified(date)
    }

    /** Une clé USB en veille arrêtait le défilement : l'affichage d'une ligne ne doit plus rien lire. */
    @Test fun vignette_deja_faite_sans_lire_le_disque() {
        val f = image("a.png", Color.RED, 1_500_000_000_000)
        assertNull(Thumbnails.peek(f))
        val faite = runBlocking { Thumbnails.load(contexte, f, FileKind.IMAGE) }
        assertNotNull(faite)
        assertTrue(f.delete())
        assertEquals("fichier disparu, vignette connue", faite, Thumbnails.peek(f))
        assertNull("fichier disparu : rien à décoder", runBlocking { Thumbnails.load(contexte, f, FileKind.IMAGE) })
    }

    @Test fun vignette_refaite_quand_l_image_change() {
        val f = image("b.png", Color.RED, 1_500_000_000_000)
        runBlocking { Thumbnails.load(contexte, f, FileKind.IMAGE) }
        image("b.png", Color.GREEN, 1_600_000_000_000)
        val b = runBlocking { Thumbnails.load(contexte, f, FileKind.IMAGE) }!!
        assertTrue("ancienne image", Color.green(b.getPixel(10, 10)) > 200 && Color.red(b.getPixel(10, 10)) < 60)
        assertEquals(b, Thumbnails.peek(f))
    }
}
