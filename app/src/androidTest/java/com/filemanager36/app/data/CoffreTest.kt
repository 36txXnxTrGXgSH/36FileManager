package com.filemanager36.app.data

import android.os.Build
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Coffre-fort : ce qui ne doit jamais faire perdre un fichier.
 *
 * Ces tests effacent le coffre de l'application testée : ils ne tournent que sur la
 * version d'essai (`.audit`), jamais sur l'application installée.
 */
@RunWith(AndroidJUnit4::class)
class CoffreTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val dossierCoffre = File(ctx.filesDir, "vault")
    private val depot = File(ctx.cacheDir, "essai-coffre")
    private val code get() = "1234".toCharArray()
    private lateinit var prefs: Prefs
    private lateinit var coffre: VaultRepository

    @Before fun coffreNeuf() {
        check(ctx.packageName.endsWith(".audit")) { "Refus : ce n'est pas la version d'essai" }
        dossierCoffre.deleteRecursively()
        depot.deleteRecursively()
        depot.mkdirs()
        prefs = Prefs(ctx)
        prefs.clearVault()
        coffre = VaultRepository(ctx, prefs)
        coffre.setup(code).getOrThrow()
    }

    @After fun ranger() {
        depot.deleteRecursively()
        dossierCoffre.deleteRecursively()
        ctx.filesDir.listFiles { f -> f.name.startsWith("vault-ancien-") }?.forEach { it.deleteRecursively() }
        prefs.clearVault()
    }

    private fun fichier(nom: String, contenu: String = "contenu de $nom") =
        File(depot, nom).apply { writeText(contenu) }

    /** Une nouvelle instance, comme après un redémarrage de l'application. */
    private fun relance() = VaultRepository(ctx, prefs).also { assertTrue(it.unlockWithPassword(code)) }

    private fun blobs() = dossierCoffre.listFiles { f -> f.name.endsWith(".bin") }!!.toList()

    @Test fun ajouter_puis_restaurer_rend_le_meme_contenu() {
        val f = fichier("note été.txt", "secret é\n".repeat(50_000))
        val attendu = f.readBytes()
        val res = coffre.importFiles(listOf(f))
        assertEquals(listOf<String>(), res.failed)
        assertFalse("l'original doit avoir disparu", f.exists())
        assertFalse("le contenu chiffré ne doit pas montrer le texte", blobs().single().readBytes().toString(Charsets.UTF_8).contains("secret"))
        val rendu = relance().run { exportEntry(loadIndex().single(), depot, removeFromVault = true).getOrThrow() }
        assertTrue(attendu.contentEquals(rendu.readBytes()))
        assertEquals(0, blobs().size)
    }

    @Test fun mauvais_code_refuse() {
        assertFalse(VaultRepository(ctx, prefs).unlockWithPassword("0000".toCharArray()))
    }

    @Test fun fichier_chiffre_altere_est_detecte() {
        coffre.importFiles(listOf(fichier("a.txt", "x".repeat(5000))))
        val b = blobs().single()
        b.writeBytes(b.readBytes().also { it[2000] = (it[2000] + 1).toByte() })
        assertTrue(coffre.exportEntry(coffre.loadIndex().single(), depot, true).isFailure)
        assertEquals("rien ne doit être retiré du coffre", 1, coffre.loadIndex().size)
    }

    /** B-01 : `saveIndex` efface l'index avant de renommer le nouveau. */
    @Test fun coupure_pendant_l_ecriture_de_l_index() {
        coffre.importFiles(listOf(fichier("a.txt"), fichier("b.txt")))
        // État exact du disque si l'application est tuée entre `delete()` et `renameTo()`.
        assertTrue(File(dossierCoffre, "index.enc").renameTo(File(dossierCoffre, "index.tmp")))
        assertEquals(2, relance().loadIndex().size)
    }

    /** B-01 : après une telle coupure, l'ajout suivant écrase définitivement l'ancien index. */
    @Test fun ajout_apres_coupure_garde_les_anciens_fichiers() {
        coffre.importFiles(listOf(fichier("a.txt"), fichier("b.txt")))
        assertTrue(File(dossierCoffre, "index.enc").renameTo(File(dossierCoffre, "index.tmp")))
        relance().importFiles(listOf(fichier("c.txt")))
        assertEquals(setOf("a.txt", "b.txt", "c.txt"), relance().loadIndex().map { it.name }.toSet())
    }

    /** B-01 : un index illisible est pris pour un coffre vide, puis écrasé. */
    @Test fun index_illisible_n_est_pas_ecrase() {
        coffre.importFiles(listOf(fichier("a.txt"), fichier("b.txt")))
        val index = File(dossierCoffre, "index.enc")
        val sain = index.readBytes()
        index.writeBytes(sain.copyOf(sain.size / 2))
        val abime = index.readBytes()
        val c = fichier("c.txt")
        runCatching { relance().importFiles(listOf(c)) }
        val conserve = dossierCoffre.listFiles()!!.any { it.name.startsWith("index") && it.readBytes().contentEquals(abime) }
        assertTrue("l'index abîmé (et avec lui a.txt et b.txt) a été écrasé", conserve)
        assertTrue("c.txt ne doit pas quitter le stockage si le coffre n'est pas sûr", c.exists() || relance().loadIndex().any { it.name == "c.txt" })
    }

    /** B-07 : ajout qui échoue. */
    @Test fun ajout_en_echec_ne_laisse_rien() {
        val res = coffre.importFiles(listOf(File(depot, "absent.txt")))
        assertEquals(1, res.failed.size)
        assertEquals("fichier chiffré partiel oublié", 0, blobs().size)
    }

    /** B-08 : original impossible à effacer (ici un fichier du système, en lecture seule). */
    @Test fun original_non_efface_est_signale() {
        val f = File("/system/etc/hosts")
        assertTrue(f.canRead())
        val res = coffre.importFiles(listOf(f))
        assertTrue(f.exists())
        assertEquals("annoncé « protégé » alors que l'original est toujours là", 1, res.failed.size)
    }

    /** B-14 : la date d'une photo est une information de l'utilisateur. */
    @Test fun la_date_est_rendue() {
        val f = fichier("photo.jpg").apply { setLastModified(1_500_000_000_000) }
        coffre.importFiles(listOf(f))
        val rendu = coffre.exportEntry(coffre.loadIndex().single(), depot, true).getOrThrow()
        assertEquals(1_500_000_000_000, rendu.lastModified())
    }

    /** B-16 : recréer un coffre par-dessus un coffre dont les réglages ont été perdus. */
    @Test fun recreer_un_coffre_ne_detruit_pas_l_ancien() {
        coffre.importFiles(listOf(fichier("a.txt")))
        val ancien = File(dossierCoffre, "index.enc").readBytes()
        prefs.clearVault()
        VaultRepository(ctx, prefs).setup("5678".toCharArray())
        val garde = ctx.filesDir.walkTopDown().any { it.isFile && it.length() == ancien.size.toLong() && it.readBytes().contentEquals(ancien) }
        assertTrue("l'ancien index a été écrasé sans avertir", garde)
    }

    /** D-02 : un second appui sur « Créer » remplaçait la clé des fichiers déjà chiffrés. */
    @Test fun creer_deux_fois_garde_la_premiere_cle() {
        coffre.importFiles(listOf(fichier("a.txt")))
        assertTrue(coffre.setup(code).isFailure)
        val rendu = relance().run { exportEntry(loadIndex().single(), depot, true).getOrThrow() }
        assertEquals("contenu de a.txt", rendu.readText())
    }

    /** C-01, côté coffre : un fichier arrivé pendant le chiffrement du dossier n'est nulle part ailleurs. */
    @Test fun fichier_arrive_pendant_l_ajout_d_un_dossier() {
        val dossier = File(depot, "Photos").apply { mkdirs() }
        repeat(20) { File(dossier, "$it.txt").writeText("x".repeat(200_000)) }
        val tardif = File(dossier, "arrivee.txt")
        val res = coffre.importFiles(listOf(dossier)) { _, faits, _ -> if (faits > 0 && !tardif.exists()) tardif.writeText("nouvelle") }
        assertEquals("l'original gardé doit être signalé", 1, res.failed.size)
        assertTrue("arrivée pendant l'ajout, puis effacée", tardif.exists())
        assertEquals(1, tardif.parentFile!!.list()!!.size)
    }

    /** L'index perdu en entier : les fichiers reviennent, sans leur nom. */
    @Test fun index_perdu_les_fichiers_sont_retrouves() {
        coffre.importFiles(listOf(fichier("a.txt")))
        coffre.importFiles(listOf(fichier("b.txt")))
        File(dossierCoffre, "index.enc").writeText("abîmé")
        val r = relance()
        val liste = r.loadIndex()
        assertEquals(2, liste.size)
        assertEquals("a.txt", liste[0].name)
        assertEquals("contenu de b.txt", r.exportEntry(liste[1], depot, false).getOrThrow().readText())
    }

    /** Aucune copie en clair ne traîne pendant ou après l'ajout d'un dossier. */
    @Test fun aucun_zip_en_clair_dans_le_cache() {
        val dossier = File(depot, "Papiers").apply { mkdirs() }
        File(dossier, "secret.txt").writeText("numéro secret")
        var vu = false
        val res = coffre.importFiles(listOf(dossier)) { _, _, _ ->
            if (ctx.cacheDir.listFiles()!!.any { it.name.endsWith(".zip") }) vu = true
        }
        assertEquals(listOf<String>(), res.failed)
        assertFalse("archive en clair dans le cache", vu)
        val zip = coffre.exportEntry(coffre.loadIndex().single(), depot, true).getOrThrow()
        java.util.zip.ZipFile(zip).use { assertEquals("numéro secret", it.getInputStream(it.getEntry("Papiers/secret.txt")).reader().readText()) }
    }

    /** B-15 : la liste n'est plus réécrite à chaque fichier. */
    @Test fun beaucoup_de_fichiers() {
        val f = List(400) { fichier("photo $it.jpg") }
        val debut = System.nanoTime()
        val res = coffre.importFiles(f)
        println("400 fichiers ajoutés en ${(System.nanoTime() - debut) / 1_000_000} ms")
        assertEquals(400, res.succeeded)
        assertEquals(400, relance().loadIndex().size)
        val rendus = relance().run { restoreEntries(loadIndex(), File(depot, "retour")) }
        assertEquals(400, rendus.succeeded)
        assertEquals(0, blobs().size)
        assertEquals(400, File(depot, "retour").list()!!.size)
    }

    @Test fun changer_le_code() {
        coffre.importFiles(listOf(fichier("a.txt")))
        assertTrue(coffre.changePassword("0000".toCharArray(), "9999".toCharArray()).isFailure)
        coffre.changePassword(code, "9999".toCharArray()).getOrThrow()
        val r = VaultRepository(ctx, prefs)
        assertFalse(r.unlockWithPassword(code))
        assertTrue(r.unlockWithPassword("9999".toCharArray()))
        assertEquals(1, r.loadIndex().size)
    }

    // ------------------------------------------------------------------ seconde lecture

    private val index get() = File(dossierCoffre, "index.enc")

    /**
     * N-B-01 : le fichier du lot, déjà chiffré, passait pour un fichier perdu. Deux lignes pour un seul
     * contenu : supprimer la seconde détruisait la copie unique.
     */
    @Test fun ajout_apres_une_liste_abimee_n_inscrit_pas_deux_fois() {
        coffre.importFiles(listOf(fichier("a.txt")))
        coffre.importFiles(listOf(fichier("b.txt")))
        index.writeText("abîmé") // la précédente, qui ne connaît pas b.txt, se lit encore
        val r = relance()
        r.importFiles(listOf(fichier("c.txt")))
        val liste = r.loadIndex()
        assertEquals("deux lignes pour un même contenu : ${liste.map { it.name }}", 3, liste.size)
        assertEquals(3, liste.map { it.id }.toSet().size)
        assertEquals(1, liste.count { it.name == "c.txt" })
    }

    /** N-B-01, à l'écran : pendant un ajout, une autre fenêtre ne doit rien voir de « perdu ». */
    @Test fun pendant_l_ajout_rien_ne_passe_pour_perdu() {
        val autre = relance()
        val vus = HashSet<String>()
        coffre.importFiles(List(5) { fichier("photo $it.jpg", "x".repeat(400_000)) }) { _, _, _ -> vus += autre.loadIndex().map { it.name } }
        assertEquals(emptyList<String>(), vus.filter { it.startsWith("Fichier retrouvé") })
        assertEquals(5, autre.loadIndex().size)
    }

    /** N-B-02 : liste écrasée par une version d'avant la 2.7.0, plus courte mais parfaitement lisible. */
    @Test fun fichiers_oublies_par_une_liste_lisible_sont_montres() {
        coffre.importFiles(listOf(fichier("a.txt")))
        val courte = index.readBytes()
        coffre.importFiles(listOf(fichier("b.txt")))
        index.writeBytes(courte)
        val r = relance()
        val retrouve = r.loadIndex().single { it.name != "a.txt" }
        assertEquals("contenu de b.txt", r.exportEntry(retrouve, depot, true).getOrThrow().readText())
        assertEquals(listOf("a.txt"), r.loadIndex().map { it.name })
    }

    /** N-B-02 : aucune liste ne se lit. « Coffre illisible », sans rien pouvoir faire de fichiers intacts. */
    @Test fun aucune_liste_lisible_les_fichiers_ressortent() {
        coffre.importFiles(listOf(fichier("a.txt"), fichier("b.txt")))
        index.writeText("abîmé")
        File(dossierCoffre, "index.bak").delete()
        val r = relance()
        val liste = r.loadIndex()
        assertEquals(setOf("contenu de a.txt", "contenu de b.txt"), liste.map { r.exportEntry(it, depot, true).getOrThrow().readText() }.toSet())
        assertEquals(0, r.loadIndex().size)
        assertEquals(listOf<String>(), r.importFiles(listOf(fichier("c.txt"))).failed)
    }

    /** N-B-02 : un contenu d'avant la 2.1.0 n'a pas d'empreinte. Retrouvé sans la liste, il était dit « altéré ». */
    @Test fun ancien_format_retrouve_sans_la_liste() {
        val iv = VaultCrypto.newFileIv()
        val texte = "ancien contenu ".repeat(20_000)
        val chiffre = VaultCrypto.fileCipher(coffre.dataKey!!, true, iv).doFinal(texte.toByteArray())
        File(dossierCoffre, "${java.util.UUID.randomUUID()}.bin").writeBytes(iv + chiffre)
        assertEquals(texte, coffre.exportEntry(coffre.loadIndex().single(), depot, true).getOrThrow().readText())
    }

    /** N-B-02 : tué en plein chiffrement. L'original n'a pas bougé, la moitié chiffrée ne doit rester nulle part. */
    @Test fun reste_d_un_chiffrement_interrompu_efface_au_lancement() {
        val reste = File(dossierCoffre, "${java.util.UUID.randomUUID()}.part").apply { writeText("moitié") }
        VaultRepository::class.java.getDeclaredField("LEFTOVERS_CLEANED").apply { isAccessible = true }
            .let { (it.get(null) as java.util.concurrent.atomic.AtomicBoolean).set(false) }
        assertEquals(0, relance().loadIndex().size)
        coffre.clearOpenCache()
        assertFalse("place perdue sans que rien ne le montre", reste.exists())
    }

    /** N-B-04 : trente vidéos de 1 Go ne tenaient pas deux fois dans 10 Go libres. */
    @Test fun restaurer_de_gros_fichiers_libere_la_place_en_route() {
        val gros = List(8) { i -> File(depot, "v$i.bin").apply { outputStream().use { s -> val b = ByteArray(1 shl 20); repeat(16) { s.write(b) } } } }
        assertEquals(8, coffre.importFiles(gros).succeeded)
        var reste = 8
        val res = coffre.restoreEntries(coffre.loadIndex(), depot, onProgress = { nom, _, _ -> if (nom.isNotEmpty()) reste = blobs().size })
        assertEquals(8, res.succeeded)
        assertTrue("copies chiffrées gardées jusqu'au dernier fichier : $reste", reste <= 4)
        assertEquals(0, blobs().size)
    }

    /** N-B-05 : tué entre l'enregistrement du code et la première liste, par une version d'avant. */
    @Test fun creation_interrompue_ne_bloque_pas_le_coffre() {
        dossierCoffre.listFiles()!!.forEach { it.delete() }
        File(dossierCoffre, "index.tmp").writeText("moiti")
        val r = relance()
        assertEquals(listOf<String>(), r.importFiles(listOf(fichier("a.txt"))).failed)
        assertEquals(listOf<String>(), r.importFiles(listOf(fichier("b.txt"))).failed)
        assertEquals(setOf("a.txt", "b.txt"), relance().loadIndex().map { it.name }.toSet())
    }

    /** N-B-05 : tué juste avant l'enregistrement du code. On recommence, sans rien mettre de côté. */
    @Test fun creation_interrompue_avant_le_code_se_recommence() {
        prefs.clearVault()
        VaultRepository(ctx, prefs).setup(code).getOrThrow()
        assertEquals(0, ctx.filesDir.listFiles { f -> f.name.startsWith("vault-ancien-") }!!.size)
        assertEquals(0, relance().loadIndex().size)
    }

    /**
     * N-B-06 : Android accepte « : » ou 252 octets dans un nom de dossier, pas dans le nom de fichier
     * que devient son archive. L'original était effacé, et l'archive ne pouvait plus sortir.
     */
    @Test fun dossier_au_nom_refuse_pour_un_fichier_ressort_du_coffre() {
        val partage = File(android.os.Environment.getExternalStorageDirectory(), "essai-coffre").apply { deleteRecursively(); mkdirs() }
        try {
            for ((ou, nom) in listOf(depot to "Réunion 14:30", partage to "é".repeat(126))) {
                val dossier = File(ou, nom).apply { check(mkdirs()) { "dossier refusé : $nom" } }
                File(dossier, "note.txt").writeText("contenu")
                assertEquals(listOf<String>(), coffre.importFiles(listOf(dossier)).failed)
                assertFalse(dossier.exists())
                val entree = coffre.loadIndex().single()
                assertTrue("« Ouvrir » échoue", coffre.decryptToCache(entree).isSuccess)
                val rendu = coffre.exportEntry(entree, partage, true).getOrThrow()
                java.util.zip.ZipFile(rendu).use { z -> assertEquals("contenu", z.getInputStream(z.getEntry("$nom/note.txt")).reader().readText()) }
                assertTrue(rendu.delete())
            }
        } finally { partage.deleteRecursively() }
    }

    /**
     * N-B-14 : Android 8 vide, à chaque mise à jour, le dossier dont il a noté le numéro pour `code_cache`.
     * Après « Effacer les données », ce numéro peut être celui du dossier du coffre.
     */
    @Test fun numero_de_cache_perime_ne_designe_plus_le_coffre() {
        assumeTrue("corrigé dans Android 9", Build.VERSION.SDK_INT <= Build.VERSION_CODES.O_MR1)
        val app = ctx.dataDir.path
        fun noter(nom: String, designe: File) = Os.setxattr(app, CacheMarkers.attribute(nom),
            ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(Os.stat(designe.path).st_ino).array(), 0)
        fun note(nom: String) = runCatching { Os.getxattr(app, CacheMarkers.attribute(nom)) }.isSuccess
        val bons = mapOf("cache" to ctx.cacheDir, "code_cache" to ctx.codeCacheDir)
        try {
            for (nom in bons.keys) noter(nom, ctx.filesDir)
            CacheMarkers.dropStale(ctx.dataDir)
            for (nom in bons.keys) assertFalse("$nom désigne encore le coffre", note(nom))
            for ((nom, dossier) in bons) noter(nom, dossier)
            CacheMarkers.dropStale(ctx.dataDir)
            for (nom in bons.keys) assertTrue("numéro juste effacé : $nom", note(nom))
        } finally {
            for ((nom, dossier) in bons) noter(nom, dossier)
        }
    }
}
