package com.filemanager36.app.mesures

import android.os.Bundle
import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.FmApplication
import com.filemanager36.app.ShareService
import com.filemanager36.app.data.Prefs
import com.filemanager36.app.data.ShareConfig
import com.filemanager36.app.data.ShareOffer
import com.filemanager36.app.data.ShareRepository
import com.filemanager36.app.data.SharePeer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * D'un appareil à l'autre, par le vrai Wi-Fi : découverte, demande, accord, refus, envoi.
 *
 * Demande deux appareils, donc hors de la suite ordinaire. `scripts/entre_appareils.py` lance d'abord
 * celui qui reçoit (`-e role recevoir`), puis celui qui envoie (`-e role envoyer -e pair <adresse>`).
 * Personne ne touche l'écran : l'accord est donné par le test, sauf pour les noms en « refuser ».
 */
@RunWith(AndroidJUnit4::class)
class EntreAppareilsTest {

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val ctx = instr.targetContext
    private val root = File(Environment.getExternalStorageDirectory(), "36audit-mesures")
    private val recus = File(root, "recus")
    private lateinit var partage: ShareRepository

    private companion object {
        /** Nom et taille : le contenu s'en déduit, les deux appareils le connaissent. */
        val ENVOIS = listOf("vide.txt" to 0, "été à Noël & #1 100%.txt" to 1_234, "photo.jpg" to 3_000_000, "film.mp4" to 200_000_000)
        const val DATE = 1_614_830_760_000L
    }

    @Before
    fun prepare() {
        assumeTrue(args.getString("role") != null)
        check(ctx.packageName.endsWith(".audit")) { "Refus : ce n'est pas la version d'essai" }
        root.deleteRecursively()
        check(recus.mkdirs()) { "Accès aux fichiers non accordé" }
        partage = ShareRepository(ctx, Prefs(ctx))
        partage.updateConfig(ShareConfig(rootPath = root.path, inboxPath = recus.path))
    }

    @After
    fun range() {
        if (::partage.isInitialized) partage.stop()
        root.deleteRecursively()
    }

    private fun dit(texte: String) = instr.sendStatus(0, Bundle().apply { putString("mesure", texte) })

    private fun ecrit(f: File, taille: Int) {
        val hasard = Random(taille.toLong()); val bloc = ByteArray(1 shl 20)
        f.outputStream().use { s ->
            var reste = taille
            while (reste > 0) { hasard.nextBytes(bloc); val n = minOf(reste, bloc.size); s.write(bloc, 0, n); reste -= n }
        }
        f.setLastModified(DATE)
    }

    private fun intact(f: File, taille: Int): Boolean {
        if (f.length() != taille.toLong()) return false
        val hasard = Random(taille.toLong()); val attendu = ByteArray(1 shl 20); val lu = ByteArray(1 shl 20)
        f.inputStream().buffered(1 shl 20).use { s ->
            var reste = taille
            while (reste > 0) {
                hasard.nextBytes(attendu); val n = minOf(reste, attendu.size); var a = 0
                while (a < n) { val k = s.read(lu, a, n - a); if (k < 0) return false; a += k }
                for (i in 0 until n) if (lu[i] != attendu[i]) return false
                reste -= n
            }
        }
        return true
    }

    @Test
    fun recevoir() {
        assumeTrue(args.getString("role") == "recevoir")
        val demandes = Collections.synchronizedList(mutableListOf<ShareOffer>())
        val refusee = CountDownLatch(1)
        partage.onOffer = { o ->
            demandes += o
            val refus = o.fileNames.any { it.startsWith("refuser") }
            partage.answerOffer(o.id, !refus)
            if (refus) refusee.countDown()
        }
        assertEquals(null, partage.start())
        dit("prêt sur ${partage.boundAddress}")
        assertTrue("l'autre appareil n'est pas allé au bout", refusee.await(150, TimeUnit.SECONDS))
        Thread.sleep(4_000)   // l'expéditeur lit la réponse, puis redemande

        assertEquals(ENVOIS.map { it.first }.sorted(), recus.list().orEmpty().sorted())
        for ((nom, taille) in ENVOIS) {
            assertTrue("$nom est abîmé", intact(File(recus, nom), taille))
            assertTrue("date de $nom", kotlin.math.abs(File(recus, nom).lastModified() - DATE) < 2_000)
        }
        assertEquals(ENVOIS.map { it.first }, demandes.first().fileNames)
        dit("reçu : ${ENVOIS.size} fichiers intacts, dates gardées, demande de « ${demandes.first().fromName} »")
    }

    /**
     * Le partage tel que l'application le fait tourner, avec son service, pendant `-e duree` secondes, et tout accepté :
     * pour voir s'il reste joignable écran éteint (`scripts/ecran_eteint.py`), ou essayer à la main l'autre appareil.
     */
    @Test
    fun accepter() {
        assumeTrue(args.getString("role") == "accepter")
        partage = (ctx.applicationContext as FmApplication).share
        partage.updateConfig(ShareConfig(rootPath = root.path, inboxPath = recus.path))
        partage.onOffer = { o -> partage.answerOffer(o.id, true); dit("accepté : ${o.fileNames} de « ${o.fromName} »") }
        assertEquals(null, partage.start())
        ShareService.start(ctx)
        dit("prêt sur ${partage.boundAddress}")
        Thread.sleep((args.getString("duree") ?: "60").toLong() * 1_000)
        dit("reçu : " + recus.listFiles().orEmpty().joinToString { "${it.name} (${it.length()} o)" })
        ShareService.stop(ctx)
    }

    @Test
    fun envoyer() {
        assumeTrue(args.getString("role") == "envoyer")
        val adresse = checkNotNull(args.getString("pair")) { "-e pair <adresse de l'autre appareil>" }
        assertEquals(null, partage.start())
        var pair: SharePeer? = null; var essais = 0; val debut = System.currentTimeMillis()
        while (pair == null && essais++ < 6) pair = partage.scanPeers().firstOrNull { it.address == adresse }
        assertNotNull("l'autre appareil n'apparaît pas dans la liste", pair)
        dit("trouvé : « ${pair!!.name} », recherche n° $essais, ${System.currentTimeMillis() - debut} ms")

        val fichiers = ENVOIS.map { (nom, taille) -> File(root, nom).also { ecrit(it, taille) } }
        val t = System.nanoTime()
        assertEquals(null, partage.sendFiles(pair, fichiers))
        val ms = (System.nanoTime() - t) / 1_000_000
        dit("envoyé : ${ENVOIS.sumOf { it.second } / 1_000_000} Mo en $ms ms, accord compris")

        val refus = File(root, "refuser.txt").apply { writeText("non") }
        assertEquals("Transfert refusé par l'autre appareil", partage.sendFiles(pair, listOf(refus)))
        dit("refus compris")
        val encore = partage.sendFiles(pair, listOf(refus)).orEmpty()
        assertTrue(encore, encore.contains("deux minutes"))
        dit("nouvelle demande aussitôt : « $encore »")
    }
}
