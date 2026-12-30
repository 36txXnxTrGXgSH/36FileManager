package com.filemanager36.app.audit

import com.filemanager36.app.data.Archives
import com.filemanager36.app.data.FileOperations
import com.filemanager36.app.data.TreeCopier
import com.filemanager36.app.util.SafeName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Défauts C-01 à C-19 de l'audit : chaque essai décrit ce que l'utilisateur doit retrouver. */
class PertesDeFichiersTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun f(chemin: String, contenu: String) =
        File(tmp.root, chemin).apply { parentFile!!.mkdirs(); writeText(contenu) }
    private fun dossier(chemin: String) = File(tmp.root, chemin).apply { mkdirs() }

    private fun zip(nom: String, charset: Charset, vararg entrees: Pair<String, String>) = File(tmp.root, nom).also { z ->
        ZipOutputStream(z.outputStream(), charset).use { o ->
            for ((n, c) in entrees) { o.putNextEntry(ZipEntry(n)); o.write(c.toByteArray()); o.closeEntry() }
        }
    }

    private fun extrait(archive: File): File {
        val sortie = dossier("sortie")
        Archives.extract(archive, sortie, null)
        return sortie.listFiles()!!.single()
    }

    @Test fun `C-01 un fichier arrive pendant un deplacement n'est pas efface`() {
        val src = dossier("source"); f("source/a.txt", "a"); val dest = dossier("dest")
        val tardif = File(src, "arrivee.txt")
        TreeCopier.run(listOf(src), dest, move = true, allowRename = false) {
            if (it.phase == TreeCopier.Phase.COPY && !tardif.exists()) tardif.writeText("nouvelle photo")
        }
        assertTrue("la nouvelle photo n'existe plus nulle part", tardif.exists() || File(dest, "source/arrivee.txt").exists())
    }

    @Test fun `C-01 un fichier modifie pendant un deplacement garde sa derniere version`() {
        val src = dossier("source"); val a = f("source/a.txt", "avant"); f("source/b.txt", "b".repeat(3_000_000)); val dest = dossier("dest")
        var change = false
        TreeCopier.run(listOf(src), dest, move = true, allowRename = false) {
            if (it.phase == TreeCopier.Phase.CLEANUP && !change) { change = true; a.writeText("apres, plus long") }
        }
        val restes = listOf(a, File(dest, "source/a.txt")).filter { it.exists() }.map { it.readText() }
        assertTrue("dernière version perdue : $restes", "apres, plus long" in restes)
    }

    @Test fun `C-02 deux fichiers de meme nom venus de dossiers differents`() {
        val a = f("a/x.txt", "contenu a"); val b = f("b/x.txt", "contenu b"); val dest = dossier("dest")
        TreeCopier.run(listOf(a, b), dest, move = true, allowRename = false)
        assertEquals(setOf("contenu a", "contenu b"), dest.listFiles()!!.map { it.readText() }.toSet())
    }

    @Test fun `C-03 un caractere invisible ne cache pas une remontee`() {
        assertEquals("", SafeName.of(".\u0001."))
        assertEquals("", SafeName.of(".." + " ".repeat(300) + "x"))
    }

    @Test fun `C-03 archive piegee`() {
        val z = zip("piege.zip", Charsets.UTF_8, "bon.txt" to "ok", ".\u0001./.\u0001./evade.txt" to "pirate")
        val victime = f("evade.txt", "ma vraie photo")
        runCatching { extrait(z) }
        assertEquals("ma vraie photo", victime.readText())
    }

    @Test fun `C-06 un fichier illisible n'empeche pas de copier les autres`() {
        val src = dossier("source"); repeat(50) { f("source/f%02d.txt".format(it), "x$it") }; val dest = dossier("dest")
        RandomAccessFile(File(src, "f00.txt"), "rw").use { r ->
            r.channel.lock().use { TreeCopier.run(listOf(src), dest, move = false, allowRename = false) }
        }
        val copies = File(dest, "source").list()?.size ?: 0
        assertTrue("$copies fichiers copiés sur 49 possibles", copies >= 49)
    }

    @Test fun `C-07 un ZIP rate ne reste pas sur le disque`() {
        val z = File(tmp.root, "r.zip")
        val r = FileOperations.zip(listOf(f("un.txt", "1"), File(tmp.root, "absent.txt")), z) { _, _, _ -> }
        assertTrue(r.isFailure)
        assertFalse("archive incomplète laissée, qui s'ouvre normalement", z.exists())
    }

    @Test fun `C-13 accents d'un ZIP de Windows`() {
        val d = extrait(zip("win.zip", Charset.forName("IBM850"), "À faire.txt" to "x"))
        assertEquals(listOf("À faire.txt"), d.list()!!.toList())
    }

    @Test fun `C-13 accents d'un ZIP de Mac`() {
        val z = zip("mac.zip", Charsets.ISO_8859_1, String("Été.txt".toByteArray(), Charsets.ISO_8859_1) to "x")
        assertEquals(listOf("Été.txt"), extrait(z).list()!!.toList())
    }

    @Test fun `C-14 README et readme sont gardes tous les deux`() {
        val d = extrait(zip("casse.zip", Charsets.UTF_8, "README" to "grand", "readme" to "petit"))
        assertEquals(setOf("grand", "petit"), d.listFiles()!!.map { it.readText() }.toSet())
    }

    @Test fun `C-14 un nom tres long garde son extension`() {
        assertTrue(SafeName.of("映".repeat(90) + ".mp4").endsWith(".mp4"))
    }

    @Test fun `C-15 un ZIP garde la date des fichiers`() {
        val a = f("a.txt", "a").apply { setLastModified(1_500_000_000_000) }; val z = File(tmp.root, "d.zip")
        FileOperations.zip(listOf(a), z) { _, _, _ -> }.getOrThrow()
        assertEquals(1_500_000_000_000 / 10_000, ZipFile(z).use { it.getEntry("a.txt").time } / 10_000)
    }

    @Test fun `C-19 changer seulement la casse d'un nom`() {
        assertTrue(FileOperations.rename(f("photo.JPG", "x"), "photo.jpg").isSuccess)
        assertTrue("photo.jpg" in tmp.root.list()!!)
    }
}
