package com.filemanager36.app.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.util.FileKind
import com.filemanager36.app.util.Thumbnails
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Le décodeur récent d'Android applique lui-même l'orientation. Classe à part : Android 8, qui ne le
 * connaît pas, refuserait sinon de charger les essais.
 */
private object Reference {
    fun decode(f: File): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, _, _ ->
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
}

/** Photo de 640 × 320 avec son orientation notée à côté. Enregistrée : rouge en haut à gauche, vert à droite ; bleu et jaune en dessous. */
internal fun photoOrientee(f: File, orientation: Int) {
    val b = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888)
    val c = Canvas(b)
    listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).forEachIndexed { i, couleur ->
        val x = (i % 2) * 320f; val y = (i / 2) * 160f
        c.drawRect(x, y, x + 320, y + 160, Paint().apply { color = couleur })
    }
    val jpeg = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    // Bloc EXIF écrit à la main, juste après l'en-tête. Le lecteur d'Android 8.0 renonce sous
    // 5 000 octets, taille qu'aucune vraie photo n'a : on complète.
    val exif = byteArrayOf(-1, 0xE1.toByte(), 0, 34) + "Exif\u0000\u0000MM\u0000*".toByteArray() +
        byteArrayOf(0, 0, 0, 8, 0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0)
    f.writeBytes(jpeg.copyOfRange(0, 2) + exif + jpeg.copyOfRange(2, jpeg.size) + ByteArray(6000))
}

/** Une photo doit s'afficher droite, et une longue capture d'écran rester lisible. */
@RunWith(AndroidJUnit4::class)
class ImagesTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val dossier = File(instr.targetContext.cacheDir, "essai-images").apply { deleteRecursively(); mkdirs() }

    private fun photo(nom: String, orientation: Int) = File(dossier, nom).also { photoOrientee(it, orientation) }

    private fun coins(b: Bitmap): String {
        fun nom(x: Int, y: Int): Char {
            val p = b.getPixel(x, y); val r = Color.red(p) > 120; val v = Color.green(p) > 120; val bl = Color.blue(p) > 120
            return if (r && v) 'J' else if (r) 'R' else if (v) 'V' else if (bl) 'B' else '?'
        }
        val g = b.width / 8; val h = b.height / 8
        return "${nom(g, h)}${nom(b.width - g, h)}${nom(g, b.height - h)}${nom(b.width - g, b.height - h)}"
    }

    @Test fun les_huit_orientations_d_un_appareil_photo() {
        val attendu = mapOf(1 to "RVBJ", 2 to "VRJB", 3 to "JBVR", 4 to "BJRV", 5 to "RBVJ", 6 to "BRJV", 7 to "JVBR", 8 to "VJRB")
        for ((orientation, coins) in attendu) {
            val f = photo("o$orientation.jpg", orientation)
            val grande = Thumbnails.loadFull(f)!!
            assertEquals("orientation $orientation", coins, coins(grande))
            assertEquals("orientation $orientation : côtés", if (orientation < 5) 640 to 320 else 320 to 640, grande.width to grande.height)
            // La vignette est recadrée en carré : ses coins gardent leurs couleurs.
            assertEquals("vignette $orientation", coins, coins(runBlocking { Thumbnails.load(instr.targetContext, f, FileKind.IMAGE) }!!))
        }
    }

    @Test fun photo_heic_prise_debout() {
        assumeTrue("HEIC lu depuis Android 9", Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
        val f = File(dossier, "debout.heic")
        instr.context.assets.open("debout.heic").use { i -> f.outputStream().use { i.copyTo(it) } }
        val reference = Reference.decode(f)
        assertEquals("BRJV", coins(reference))
        val vue = Thumbnails.loadFull(f)!!
        assertEquals("orientation", coins(reference), coins(vue))
        assertEquals("côtés", reference.width to reference.height, vue.width to vue.height)
    }

    @Test fun capture_defilante_lisible_et_grande_photo_bornee() {
        val longue = File(dossier, "capture.png")
        Bitmap.createBitmap(1080, 12_000, Bitmap.Config.RGB_565).also { b ->
            longue.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }; b.recycle()
        }
        val vue = Thumbnails.loadFull(longue)!!
        val mini = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) 500 else 250
        assertTrue("illisible : ${vue.width} × ${vue.height}", vue.width >= mini)

        val photo = File(dossier, "photo.jpg")
        Bitmap.createBitmap(4000, 3000, Bitmap.Config.RGB_565).also { b ->
            photo.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }; b.recycle()
        }
        val p = Thumbnails.loadFull(photo)!!
        assertEquals(2000 to 1500, p.width to p.height)
    }
}
