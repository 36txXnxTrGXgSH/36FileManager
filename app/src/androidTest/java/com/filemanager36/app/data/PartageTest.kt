package com.filemanager36.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket
import java.net.URLEncoder
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/** Le vrai serveur de partage, interrogé par de vraies connexions, dans un dossier d'essai. */
@RunWith(AndroidJUnit4::class)
class PartageTest {
    private val contexte = InstrumentationRegistry.getInstrumentation().targetContext
    private val racine = File(contexte.cacheDir, "essai-partage")
    private var reglages = ShareConfig(rootPath = racine.path, inboxPath = File(racine, "recus").path, requireCode = false)
    private val demandes = HashMap<String, ShareOffer>()
    private var port = 0

    private val serveur = HttpShareServer(contexte, object : HttpShareServer.Hooks {
        override fun config() = reglages
        override fun accessCode(): String? = null
        override fun onWebActivity(address: String) {}
        override fun onOfferReceived(offer: ShareOffer): String? { demandes[offer.id] = offer; return null }
        override fun offerById(id: String) = demandes[id]
        override fun closeOffer(id: String) { demandes.remove(id) }
        override fun onIncomingStart(name: String, total: Long, peerName: String) = name
        override fun onIncomingProgress(id: String, bytes: Long) {}
        override fun onIncomingDone(id: String, error: String?) {}
    }, stallMs = 3000)

    @Before fun ouvrir() {
        racine.deleteRecursively(); racine.mkdirs()
        port = serveur.start(0, "127.0.0.1").getOrThrow()
    }

    @After fun fermer() { serveur.stop(); racine.deleteRecursively() }

    private class Reponse(val code: Int, val entetes: Map<String, String>, val corps: ByteArray) {
        val texte get() = String(corps)
    }

    private fun lire(s: Socket): Reponse {
        val tout = s.getInputStream().readBytes()
        val fin = String(tout, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
        val lignes = String(tout, 0, fin).split("\r\n")
        val entetes = lignes.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        return Reponse(lignes[0].split(' ')[1].toInt(), entetes, tout.copyOfRange(fin + 4, tout.size))
    }

    private fun appel(
        methode: String, cible: String, corps: ByteArray? = null, vararg entetes: String, longueur: Long? = null
    ): Reponse = Socket("127.0.0.1", port).use { s ->
        s.soTimeout = 20_000
        val tete = buildString {
            append("$methode $cible HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nX-Fm36: 1\r\n")
            entetes.forEach { append(it).append("\r\n") }
            if (corps != null && entetes.none { it.startsWith("Transfer-Encoding") })
                append("Content-Length: ${longueur ?: corps.size}\r\n")
            append("\r\n")
        }
        s.getOutputStream().apply { write(tete.toByteArray()); corps?.let { write(it) }; flush() }
        s.shutdownOutput()
        lire(s)
    }

    private fun e(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun enveloppe(nom: String, contenu: ByteArray, complete: Boolean = true): ByteArray =
        "--X\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$nom\"\r\n\r\n".toByteArray() + contenu +
            if (complete) "\r\n--X--\r\n".toByteArray() else ByteArray(0)

    private fun depose(nom: String, contenu: ByteArray, plus: String = "", complete: Boolean = true) = appel(
        "POST", "/api/upload?path=${e(racine.path)}&rel=${e(nom)}&size=${contenu.size}$plus",
        enveloppe(nom, contenu, complete), "Content-Type: multipart/form-data; boundary=X"
    )

    private fun noms(dossier: File = racine) = dossier.list().orEmpty().sorted()

    // ------------------------------------------------------------------ dépôts

    @Test fun remplacer_demande_la_meme_autorisation_que_supprimer() {
        val garder = File(racine, "garder.txt").apply { writeText("version du téléphone") }
        reglages = reglages.copy(allowManage = false)
        assertEquals(200, depose("garder.txt", ByteArray(0), "&mode=replace").code)
        assertEquals("version du téléphone", garder.readText())
        assertEquals(listOf("garder (1).txt", "garder.txt"), noms())

        reglages = reglages.copy(allowManage = true)
        assertEquals(200, depose("garder.txt", "version du PC".toByteArray(), "&mode=replace").code)
        assertEquals("version du PC", garder.readText())
        assertEquals(2, noms().size)
    }

    @Test fun meme_nom_depose_en_meme_temps() {
        repeat(40) { tour ->
            val fils = listOf('a', 'b').map { lettre ->
                thread { depose("cover$tour.jpg", ByteArray(50_000) { lettre.code.toByte() }) }
            }
            fils.forEach { it.join() }
        }
        val fichiers = racine.listFiles().orEmpty()
        assertEquals(80, fichiers.size)
        fichiers.forEach { f ->
            val octets = f.readBytes()
            assertEquals(f.name, 50_000, octets.size)
            assertEquals("${f.name} mélange deux envois", 1, octets.distinct().size)
        }
    }

    @Test fun depot_coupe_ne_laisse_rien_et_garde_l_ancienne_version() {
        val ancien = File(racine, "film.mkv").apply { writeText("ancien film") }
        depose("film.mkv", ByteArray(300_000), "&mode=replace", complete = false)
        depose("neuf.mkv", ByteArray(300_000), complete = false)
        assertEquals("ancien film", ancien.readText())
        assertEquals(listOf("film.mkv"), noms())
    }

    @Test fun depot_garde_la_date_du_fichier() {
        depose("photo.jpg", ByteArray(10), "&mtime=1500000000000")
        assertEquals(1_500_000_000L, File(racine, "photo.jpg").lastModified() / 1000)
    }

    /** Sur le stockage partagé, qui refuse « : » et « ? » depuis Android 11. */
    @Test fun nom_venu_d_un_mac_depose_et_reconnu() {
        val public = File(android.os.Environment.getExternalStorageDirectory(), "audit-partage")
        public.deleteRecursively(); public.mkdirs()
        try {
            reglages = reglages.copy(rootPath = public.path)
            serveur.stop(); port = serveur.start(0, "127.0.0.1").getOrThrow()
            val rel = "Notes 12:05/Bilan 14:30 ?.txt"
            val cible = "path=${e(public.path)}&rel=${e(rel)}&size=5"
            val r = appel("POST", "/api/upload?$cible", enveloppe("x", "bilan".toByteArray()), "Content-Type: multipart/form-data; boundary=X")
            assertEquals(r.texte, 200, r.code)
            val recu = public.walk().single { it.isFile }
            assertEquals("bilan", recu.readText())
            assertEquals(if (android.os.Build.VERSION.SDK_INT >= 30) "Bilan 14_30 _.txt" else "Bilan 14:30 ?.txt", recu.name)
            // Déposé une seconde fois : reconnu, au lieu d'être rangé à côté sous un autre nom.
            assertTrue(appel("POST", "/api/precheck", cible.toByteArray()).texte.contains("same"))
        } finally { public.deleteRecursively() }
    }

    /** Un chiffre corrigé sur l'ordinateur ne change pas la taille : la page le disait « identique » et ne l'envoyait pas. */
    @Test fun meme_taille_mais_plus_recent_n_est_pas_dit_deja_present() {
        val date = 1_500_000_000_000L
        File(racine, "reglages.txt").apply { writeText("port=8036"); setLastModified(date) }
        fun etat(mtime: String) = appel("POST", "/api/precheck", "path=${e(racine.path)}&rel=reglages.txt&size=9$mtime".toByteArray())
            .texte.substringAfter("\"state\":\"").substringBefore('"')
        assertEquals("different", etat("&mtime=${date + 60_000}"))
        for ((cas, d) in mapOf("même date" to 0L, "carte SD" to 1_900L, "heure d'été" to 3_600_000L, "plus ancien" to -86_400_000L))
            assertEquals(cas, "same", etat("&mtime=${date + d}"))
        assertEquals("page d'une ancienne version", "same", etat(""))
    }

    /**
     * Le Wi-Fi change de bande au milieu d'un envoi : plus rien n'arrive, mais rien ne le dit au téléphone, qui
     * attendait la suite trois minutes en gardant le nom. Le même envoi, relancé, devenait « film (1).mp4 ».
     */
    @Test fun envoi_relance_prend_la_place_du_precedent() {
        Socket("127.0.0.1", port).use { muet ->
            val debut = enveloppe("film.mp4", ByteArray(50_000) { 1 }, complete = false)
            val tete = "POST /api/upload?path=${e(racine.path)}&rel=film.mp4&size=100000&id=abc HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                "X-Fm36: 1\r\nContent-Type: multipart/form-data; boundary=X\r\nContent-Length: 100200\r\n\r\n"
            muet.getOutputStream().apply { write(tete.toByteArray() + debut); flush() }
            val fin = System.currentTimeMillis() + 5_000
            while (noms().isEmpty() && System.currentTimeMillis() < fin) Thread.sleep(20)
            assertTrue("le premier envoi n'a pas commencé", noms().isNotEmpty())

            val contenu = ByteArray(100_000) { 2 }
            val r = depose("film.mp4", contenu, "&id=abc")
            assertTrue(r.texte, r.texte.contains("\"name\":\"film.mp4\""))
            assertEquals(listOf("film.mp4"), noms())
            assertArrayEquals(contenu, File(racine, "film.mp4").readBytes())
        }
    }

    @Test fun depot_sans_longueur_refuse() {
        val r = appel(
            "POST", "/api/upload?path=${e(racine.path)}&rel=a.txt", "5\r\nabcde\r\n0\r\n\r\n".toByteArray(),
            "Content-Type: multipart/form-data; boundary=X", "Transfer-Encoding: chunked"
        )
        assertEquals(411, r.code)
        assertEquals(emptyList<String>(), noms())
    }

    @Test fun place_insuffisante_dite_avant_l_envoi() {
        val r = appel("POST", "/api/precheck", "path=${e(racine.path)}&rel=gros.bin&size=1000000000000000".toByteArray())
        assertEquals(507, r.code)
        assertTrue(r.texte, r.texte.contains("Place insuffisante"))
    }

    // ------------------------------------------------------------------ téléchargements

    @Test fun reprise_d_un_telechargement() {
        val f = File(racine, "video.mp4").apply { writeBytes(ByteArray(1000) { it.toByte() }) }
        val cible = "/api/file?path=${e(f.path)}"
        val etag = appel("GET", cible).entetes["etag"]!!
        val suite = appel("GET", cible, null, "Range: bytes=600-", "If-Range: $etag")
        assertEquals(206, suite.code)
        assertEquals(400, suite.corps.size)
        // Le fichier a changé depuis : il faut tout reprendre.
        f.setLastModified(1_500_000_000_000)
        val tout = appel("GET", cible, null, "Range: bytes=600-", "If-Range: $etag")
        assertEquals(200, tout.code)
        assertEquals(1000, tout.corps.size)
    }

    @Test fun archive_complete_ou_qui_dit_ce_qui_manque() {
        val profond = generateSequence(racine) { File(it, "d") }.elementAt(30).apply { mkdirs() }
        File(profond, "au-fond.txt").writeText("x")
        File(racine, "vide").mkdirs()
        File(racine, ".trashed-1-photo.jpg").writeText("corbeille")
        File(racine, "vieux.txt").apply { writeText("vieux"); setLastModified(1_500_000_000_000) }
        val abime = File(racine, "abime.jpg").apply { writeText("abîmé"); setReadable(false, false) }
        val contenu = HashMap<String, Pair<String, Long>>()
        val r = appel("GET", "/api/zip?path=${e(racine.path)}")
        ZipInputStream(ByteArrayInputStream(deplier(r.corps))).use { z ->
            while (true) { val n = z.nextEntry ?: break; contenu[n.name] = String(z.readBytes()) to n.time }
        }
        abime.setReadable(true)
        assertTrue(contenu.keys.any { it.endsWith("au-fond.txt") })
        assertTrue("vide/" in contenu)
        assertFalse(contenu.keys.any { it.contains("trashed") || it.startsWith("abime") })
        assertEquals("abime.jpg : illisible", contenu["FICHIERS-NON-INCLUS.txt"]?.first)
        assertEquals(1_500_000_000L, contenu["vieux.txt"]!!.second / 1000)
    }

    /** Corps envoyé par morceaux annoncés (« chunked »). */
    private fun deplier(corps: ByteArray): ByteArray {
        val sortie = java.io.ByteArrayOutputStream()
        var i = 0
        while (true) {
            var j = i
            while (corps[j] != '\r'.code.toByte()) j++
            val n = String(corps, i, j - i).toInt(16)
            if (n == 0) return sortie.toByteArray()
            sortie.write(corps, j + 2, n)
            i = j + 2 + n + 2
        }
    }

    // ------------------------------------------------------------------ tenue du serveur

    /** Une machine qui ouvre des connexions sans rien demander ne prive que elle-même. */
    @Test fun appareil_muet_ne_gene_que_lui() {
        val muets = List(40) { Socket("127.0.0.1", port) }
        Thread.sleep(300)
        try {
            assertTrue("huit connexions au plus par appareil", runCatching { appel("GET", "/api/session") }.isFailure)
            val voisin = Socket().apply {
                bind(java.net.InetSocketAddress("127.0.0.2", 0))
                connect(java.net.InetSocketAddress("127.0.0.1", this@PartageTest.port), 3_000)
                soTimeout = 5_000
            }
            voisin.use {
                it.getOutputStream().write("GET /api/session HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
                assertEquals(200, lire(it).code)
            }
        } finally { muets.forEach { it.close() } }
    }

    @Test fun requete_au_compte_gouttes_coupee() {
        Socket("127.0.0.1", port).use { s ->
            val debut = System.currentTimeMillis()
            // Un octet par demi-seconde : chaque attente est courte, l'ensemble ne finirait jamais.
            val coupee = runCatching {
                repeat(80) { s.getOutputStream().write('a'.code); s.getOutputStream().flush(); Thread.sleep(500) }
            }.isFailure
            val duree = System.currentTimeMillis() - debut
            assertTrue("coupée après $duree ms", coupee && duree < 30_000)
        }
    }

    // ------------------------------------------------------------------ renommer, supprimer

    @Test fun nom_avec_barre_refuse() {
        val f = File(racine, "a.pdf").apply { writeText("x") }
        assertEquals(400, appel("POST", "/api/rename", "path=${e(f.path)}&name=${e("Facture 12/2025.pdf")}".toByteArray()).code)
        assertEquals(400, appel("POST", "/api/mkdir", "path=${e(racine.path)}&name=${e("Photos/2026")}".toByteArray()).code)
        assertEquals(listOf("a.pdf"), noms())
    }

    @Test fun supprimer_et_deplacer_demandent_l_autorisation() {
        val f = File(racine, "a.txt").apply { writeText("x") }
        val la = File(racine, "la").apply { mkdirs() }
        reglages = reglages.copy(allowManage = false)
        assertEquals(403, appel("POST", "/api/delete", "path=${e(f.path)}".toByteArray()).code)
        assertEquals(403, appel("POST", "/api/rename", "path=${e(f.path)}&name=b.txt".toByteArray()).code)
        assertEquals(403, appel("POST", "/api/move", "path=${e(f.path)}&dest=${e(la.path)}".toByteArray()).code)
        assertEquals(listOf("a.txt", "la"), noms())
        reglages = reglages.copy(allowManage = true)
        assertEquals(200, appel("POST", "/api/delete", "path=${e(f.path)}".toByteArray()).code)
        assertEquals(listOf("la"), noms())
    }

    @Test fun suppression_coupee_n_efface_rien() {
        val photo = File(racine, "DCIM/Camera/IMG_1.jpg").apply { parentFile!!.mkdirs(); writeText("photo") }
        val corps = "path=${e(File(racine, "DCIM").path)}".toByteArray() // il manquait « /Camera/IMG_1.jpg »
        val r = runCatching { appel("POST", "/api/delete", corps, longueur = corps.size + 30L) }.getOrNull()
        assertTrue("réponse ${r?.code}", r == null || r.code >= 400)
        assertTrue("le dossier parent a été effacé", photo.exists())
    }

    @Test fun cinq_cents_noms_longs_supprimes_en_une_fois() {
        val fichiers = (1..500).map { File(racine, "é".repeat(60) + "$it.jpg").apply { writeText("x") } }
        val r = appel("POST", "/api/delete", fichiers.joinToString("&") { "path=${e(it.path)}" }.toByteArray())
        assertEquals(r.texte, 200, r.code)
        assertEquals(emptyList<String>(), noms())
    }

    // ------------------------------------------------------------------ entre téléphones

    private fun propose(noms: List<String>, taille: Long): String {
        val r = appel("POST", "/api/push/offer", "from=A&size=$taille&names=${e(noms.joinToString("\n"))}".toByteArray())
        assertEquals(r.texte, 200, r.code)
        return r.texte
    }

    @Test fun miniature_d_une_photo_prise_debout() {
        val f = File(racine, "debout.jpg").also { photoOrientee(it, 6) }
        val corps = appel("GET", "/api/thumb?path=${e(f.path)}").corps
        val b = android.graphics.BitmapFactory.decodeByteArray(corps, 0, corps.size)
        assertTrue("miniature couchée : ${b.width} × ${b.height}", b.height > b.width)
    }

    @Test fun mille_fichiers_en_une_proposition() {
        assertTrue(propose((1..1000).map { "Été à la plage, photo n° $it.jpg" }, 1000).contains("\"files\":1000"))
    }

    /** Ramenée au maximum sans le dire, la demande était acceptée, puis l'envoi coupé en route. */
    @Test fun demande_trop_grosse_refusee_avant_de_deranger() {
        fun code(noms: List<String>, taille: Long) =
            appel("POST", "/api/push/offer", "from=Essai&size=$taille&names=${e(noms.joinToString("\n"))}".toByteArray()).code
        assertEquals(413, code((1..1001).map { "$it.jpg" }, 1000))
        assertEquals(413, code(listOf("disque.img"), 65L * 1024 * 1024 * 1024))
        assertEquals(413, code(listOf("film.mkv"), -1))
        assertTrue("une demande refusée s'affiche quand même", demandes.isEmpty())
    }

    /** Huit téléchargements ouverts sans être lus tenaient huit fils sur douze pour toujours. */
    @Test fun telechargement_que_personne_ne_lit_est_coupe() {
        File(racine, "gros.bin").outputStream().use { s -> val bloc = ByteArray(1 shl 20); repeat(64) { s.write(bloc) } }
        val muets = (1..8).map {
            Socket().apply {
                receiveBufferSize = 4096
                connect(java.net.InetSocketAddress("127.0.0.1", this@PartageTest.port))
                getOutputStream().write("GET /api/file?path=${e(File(racine, "gros.bin").path)} HTTP/1.1\r\nHost: 127.0.0.1:${this@PartageTest.port}\r\n\r\n".toByteArray())
            }
        }
        try {
            Thread.sleep(500)
            assertTrue("rien n'est en cours", fils() >= 8)
            val fin = System.currentTimeMillis() + 15_000
            while (fils() > 0 && System.currentTimeMillis() < fin) Thread.sleep(200)
            assertEquals("fils encore tenus", 0, fils())
        } finally { muets.forEach { it.close() } }
        // Lu normalement, même lentement au début, il arrive entier.
        assertEquals(64 shl 20, appel("GET", "/api/file?path=${e(File(racine, "gros.bin").path)}").corps.size)
    }

    /** Réponses en cours sur le serveur. */
    private fun fils(): Int {
        val champ = HttpShareServer::class.java.getDeclaredField("outlets").apply { isAccessible = true }
        return (champ.get(serveur) as Map<*, *>).size
    }

    /** La page affichait « Remplacé » pour un fichier posé à côté, et ne disait pas sous quel nom. */
    @Test fun depot_dit_le_nom_et_le_geste_reels() {
        File(racine, "budget.txt").writeText("ancien")
        reglages = reglages.copy(allowManage = false)
        assertTrue(depose("budget.txt", "un".toByteArray(), "&mode=replace").texte.contains("\"name\":\"budget (1).txt\",\"replaced\":false"))
        reglages = reglages.copy(allowManage = true)
        assertTrue(depose("budget.txt", "deux".toByteArray(), "&mode=replace").texte.contains("\"name\":\"budget.txt\",\"replaced\":true"))
        assertTrue(depose("neuf.txt", "x".toByteArray(), "&mode=replace").texte.contains("\"name\":\"neuf.txt\",\"replaced\":false"))
    }

    @Test fun nom_annonce_est_celui_qui_sera_enregistre() {
        propose(listOf("photo.jpg/../jeu.apk"), 1)
        assertEquals(listOf("jeu.apk"), demandes.values.single().fileNames)
    }

    @Test fun reception_entre_telephones() {
        val id = Regex("\"id\":\"([^\"]+)\"").find(propose(listOf("a.jpg", "b.jpg"), 8))!!.groupValues[1]
        assertEquals(403, appel("POST", "/api/push/send?id=$id&name=a.jpg", "aaaa".toByteArray()).code)
        demandes[id]!!.answer = OfferAnswer.ACCEPTED
        assertEquals(403, appel("POST", "/api/push/send?id=$id&name=autre.jpg", "aaaa".toByteArray()).code)
        assertEquals(200, appel("POST", "/api/push/send?id=$id&name=a.jpg&mtime=1500000000000", "aaaa".toByteArray()).code)
        assertEquals(1_500_000_000L, File(racine, "recus/a.jpg").lastModified() / 1000)
        appel("POST", "/api/push/send?id=$id&name=b.jpg", "bb".toByteArray(), longueur = 4)
        assertEquals("un fichier coupé est resté", listOf("a.jpg"), noms(File(racine, "recus")))
        assertEquals(200, appel("POST", "/api/push/send?id=$id&name=b.jpg", "bbbb".toByteArray()).code)
        assertNull("la proposition honorée reste ouverte", demandes[id])
        assertTrue(appel("GET", "/api/push/state?id=$id").texte.contains("expired"))
    }
}
