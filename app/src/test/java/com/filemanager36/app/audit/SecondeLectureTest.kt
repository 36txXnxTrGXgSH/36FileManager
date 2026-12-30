package com.filemanager36.app.audit

import com.filemanager36.app.data.Archives
import com.filemanager36.app.data.FileOperations
import com.filemanager36.app.data.TreeCopier
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.util.zip.ZipFile

/** Défauts N-C et N-A de l'audit, trouvés en relisant les premières corrections. */
class SecondeLectureTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun f(chemin: String, contenu: String) =
        File(tmp.root, chemin).apply { parentFile!!.mkdirs(); writeText(contenu) }
    private fun dossier(chemin: String) = File(tmp.root, chemin).apply { mkdirs() }

    private fun tar(nom: String, vararg entrees: Pair<String, String?>) = File(tmp.root, nom).also { t ->
        TarArchiveOutputStream(t.outputStream()).use { o ->
            for ((n, c) in entrees) {
                val octets = c?.toByteArray() ?: ByteArray(0)
                o.putArchiveEntry(TarArchiveEntry(n).apply { size = octets.size.toLong() })
                o.write(octets); o.closeArchiveEntry()
            }
        }
    }

    // ---------------------------------------------------------------- copier et déplacer

    @Test fun `N-C-01 annuler n'efface pas un fichier pose a l'arrivee par un autre`() {
        val film = f("source/film.bin", "x".repeat(3_000_000)); val dest = dossier("dest")
        val autre = File(dest, "film.bin"); var appels = 0
        TreeCopier.run(listOf(film), dest, move = true, allowRename = false, cancelRequest = {
            if (++appels == 8) autre.writeText("enregistré par le PC")
            autre.exists()
        })
        assertTrue("fichier d'un autre effacé par l'annulation", autre.exists())
        assertTrue(film.exists())
    }

    @Test fun `N-C-01 annuler laisse les photos prises entre-temps et retire les copies`() {
        val src = dossier("DCIM"); repeat(40) { f("DCIM/a$it.jpg", "photo $it") }; val dest = dossier("carte")
        val prise = File(dest, "DCIM/nouvelle.jpg"); var vue = false
        val out = TreeCopier.run(listOf(src), dest, move = true, allowRename = false, cancelRequest = {
            if (!vue && File(dest, "DCIM").list().orEmpty().size > 3) { prise.writeText("prise pendant la copie"); vue = true }
            vue
        })
        assertTrue(out.cancelled)
        assertEquals(listOf("nouvelle.jpg"), File(dest, "DCIM").list()!!.toList())
        assertEquals(40, src.list()!!.size)
        assertEquals("ce qui reste à l'arrivée n'est pas dit", listOf("DCIM"), out.leftBehind)
    }

    @Test fun `N-C-01 annuler sans rien d'autre a l'arrivee ne laisse rien`() {
        val src = dossier("DCIM"); repeat(40) { f("DCIM/s/a$it.jpg", "photo $it") }; val dest = dossier("carte")
        val out = TreeCopier.run(listOf(src), dest, move = true, allowRename = false,
            cancelRequest = { File(dest, "DCIM/s").list().orEmpty().size > 3 })
        assertTrue(out.cancelled)
        assertEquals(0, dest.list()!!.size)
        assertTrue(out.leftBehind.isEmpty())
    }

    @Test fun `N-C-04 deux cent cinquante echecs n'empechent pas de copier la suite`() {
        val src = dossier("source")
        val refuses = (1..250).map { f("source/a/f%03d.txt".format(it), "x") }
        repeat(50) { f("source/z/bon$it.txt", "y") }
        val dest = dossier("dest")
        // Rendre la lecture impossible, comme sur un secteur abîmé : un verrou exclusif sous Windows,
        // le droit de lire retiré ailleurs, où un verrou n'empêche rien.
        val windows = File.separatorChar == '\\'
        val verrous = if (!windows) emptyList() else
            refuses.map { FileChannel.open(it.toPath(), StandardOpenOption.WRITE).also { c -> c.lock() } }
        if (!windows) refuses.forEach { assertTrue(it.setReadable(false, false)) }
        val out = try { TreeCopier.run(listOf(src), dest, move = false) } finally { verrous.forEach { it.close() } }
        assertEquals("le reste du dossier n'a pas été tenté", 50, File(dest, "source/z").list().orEmpty().size)
        assertTrue(out.failed.single(), "249 autre(s)" in out.failed.single())
    }

    @Test fun `N-C-05 annuler arrete un deplacement sur le meme stockage`() {
        val photos = (1..50).map { f("source/p$it.jpg", "x") }; val dest = dossier("dest")
        val out = TreeCopier.run(photos, dest, move = true, cancelRequest = { dest.list()!!.size >= 5 })
        assertTrue(out.cancelled)
        assertEquals(5, dest.list()!!.size)
        assertEquals(45, File(tmp.root, "source").list()!!.size)
    }

    @Test fun `N-C-12 un reste incomplet n'empeche pas de copier le dossier`() {
        val src = dossier("source")
        f("source/film.mkv", "f".repeat(3_000_000)); f("source/film.mkv.incomplet", "i".repeat(2_000_000)); val dest = dossier("dest")
        val out = TreeCopier.run(listOf(src), dest, move = true, allowRename = false)
        assertEquals(emptyList<String>(), out.failed)
        assertEquals(setOf("film.mkv", "film.mkv.incomplet"), File(dest, "source").list()!!.toSet())
        assertFalse(src.exists())
    }

    @Test fun `N-C-16 un fichier date d'avant 1970 se copie avec sa date`() {
        val a = f("source/1955.jpg", "photo ancienne"); val dest = dossier("dest")
        val date = FileTime.fromMillis(-463_000_000_000L)
        Files.setLastModifiedTime(a.toPath(), date)
        val out = TreeCopier.run(listOf(a), dest, move = false)
        assertEquals(emptyList<String>(), out.failed)
        assertEquals(date, Files.getLastModifiedTime(File(dest, "1955.jpg").toPath()))
    }

    // ---------------------------------------------------------------- écrire en entier ou pas du tout

    @Test fun `N-A-07 un nom pris pendant l'envoi ne fait rien perdre`() {
        val dest = dossier("dest"); val voulu = File(dest, "film.mkv")
        val ecrit = FileOperations.writeWhole(voulu) { it.write("envoi".toByteArray()); voulu.writeText("copie locale") }
        assertEquals("copie locale", voulu.readText())
        assertEquals("envoi", ecrit.readText())
        assertEquals("film (1).mkv", ecrit.name)
        assertEquals(2, dest.list()!!.size)
    }

    @Test fun `N-C-08 remplacer garde l'ancienne version si l'ecriture echoue`() {
        val cible = f("dest/budget.xlsx", "ancien")
        runCatching { FileOperations.writeWhole(cible, replace = true) { it.write(1); error("coupure") } }
        assertEquals("ancien", cible.readText())
        FileOperations.writeWhole(cible, replace = true) { it.write("nouveau".toByteArray()) }
        assertEquals("nouveau", cible.readText())
        assertEquals(1, cible.parentFile!!.list()!!.size)
    }

    @Test fun `N-C-09 un ZIP porte un nom provisoire tant qu'il n'est pas fini`() {
        val src = dossier("source"); repeat(30) { f("source/$it.txt", "x") }; val zip = File(dossier("dest"), "a.zip")
        var vu = false
        val res = FileOperations.zip(listOf(src), zip) { _, _, _ ->
            vu = vu || zip.exists()
            if (!File(zip.parentFile, "depose").exists()) { File(zip.parentFile, "depose").writeText(""); }
        }
        assertFalse("un ZIP incomplet a porté le nom final", vu)
        assertEquals(31, ZipFile(res.getOrThrow()).use { it.size() })
    }

    @Test fun `N-C-09 un ZIP n'ecrase pas un fichier arrive entre-temps`() {
        val src = f("source/a.txt", "x"); val zip = File(dossier("dest"), "a.zip")
        val res = FileOperations.zip(listOf(src), zip) { _, _, _ -> if (!zip.exists()) zip.writeText("d'un autre") }
        assertEquals("d'un autre", zip.readText())
        assertEquals("a (1).zip", res.getOrThrow().name)
    }

    @Test fun `N-C-10 annuler pendant le comptage d'une compression`() {
        val src = dossier("source"); repeat(200) { f("source/$it.txt", "x") }
        val res = FileOperations.zip(listOf(src), File(dossier("dest"), "a.zip"), isCancelled = { true })
        assertTrue(res.exceptionOrNull() is FileOperations.ZipCancelled)
        assertEquals(0, File(tmp.root, "dest").list()!!.size)
    }

    // ---------------------------------------------------------------- archives

    @Test fun `N-C-02 une extraction porte un nom provisoire jusqu'a la fin`() {
        val t = tar("cours.tar", *Array(40) { "p$it.txt" to "page $it" }); val dest = dossier("dest")
        var retenu: File? = null; var final = false
        val r = Archives.extract(t, dest, onOutputCreated = { retenu = it }) { _, _, _ -> final = final || File(dest, "cours").exists() }
        assertTrue("dossier à effacer au lancement suivant : ${retenu?.name}", retenu!!.name.endsWith(FileOperations.PARTIAL))
        assertFalse("un dossier incomplet a porté le nom final", final)
        assertEquals("cours", r.output.name)
        assertEquals(40, r.output.list()!!.size)
        assertEquals(1, dest.list()!!.size)
    }

    @Test fun `N-C-18 la mise en place du dossier est annoncee en dernier`() {
        val etapes = mutableListOf<Triple<String, Long, Long>>()
        Archives.extract(tar("cours.tar", "a.txt" to "a", "b.txt" to "b"), dossier("dest")) { n, d, t -> synchronized(etapes) { etapes += Triple(n, d, t) } }
        assertEquals(Triple(Archives.SETTLING, 0L, 0L), etapes.last())
    }

    @Test fun `N-C-02 extraire un gz isole`() {
        val gz = File(tmp.root, "note.txt.gz").also { java.util.zip.GZIPOutputStream(it.outputStream()).use { o -> o.write("texte".toByteArray()) } }
        val dest = dossier("dest"); var retenu: File? = null
        val r = Archives.extract(gz, dest, onOutputCreated = { retenu = it })
        assertTrue(retenu!!.name.endsWith(FileOperations.PARTIAL))
        assertEquals("note.txt", r.output.name); assertEquals("texte", r.output.readText())
        assertEquals(1, dest.list()!!.size)
    }

    @Test fun `N-C-07 un support qui refuse n'est pas une archive endommagee`() {
        val dit = Archives.describe(com.filemanager36.app.data.ArchiveWriteRefused("film.mkv", java.io.IOException("File too large")))
        assertFalse(dit, "ndommag" in dit)
        assertTrue(dit, "film.mkv" in dit && "4 Go" in dit)
    }

    @Test fun `N-C-14 un TAR mis a jour donne la derniere version`() {
        val r = Archives.extract(tar("a.tar", "rapport.txt" to "janvier", "x.txt" to "x", "rapport.txt" to "mars"), dossier("dest"))
        assertEquals("mars", File(r.output, "rapport.txt").readText())
        assertEquals(setOf("rapport.txt", "x.txt"), r.output.list()!!.toSet())
    }

    @Test fun `N-C-15 un fichier et un dossier de meme nom sortent tous les deux`() {
        val r = Archives.extract(tar("a.tar", "BUILD" to "regles", "build/" to null, "build/x.txt" to "x", "build/sous/y.txt" to "y", "fin.txt" to "fin"), dossier("dest"))
        val textes = r.output.walk().filter { it.isFile }.map { it.readText() }.toSet()
        assertEquals(setOf("regles", "x", "y", "fin"), textes)
    }

    @Test fun `N-E-06 renommer un dossier dont le nom contient un point`() {
        val stem = { nom: String -> nom.take(com.filemanager36.app.ui.components.stemLength(nom)) }
        assertEquals("photo", stem("photo.jpg"))
        assertEquals("photos", stem("photos.tar.gz"))
        assertEquals("Rapport v1.2", stem("Rapport v1.2.pdf"))
        assertEquals(".nomedia", stem(".nomedia"))
        assertEquals("LISEZMOI", stem("LISEZMOI"))
        assertEquals(".tar", stem(".tar.gz"))
    }
}
