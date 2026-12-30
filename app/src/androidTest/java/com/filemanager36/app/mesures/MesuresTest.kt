package com.filemanager36.app.mesures

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Debug
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.MainActivity
import com.filemanager36.app.data.Archives
import com.filemanager36.app.data.FileItem
import com.filemanager36.app.data.FileOperations
import com.filemanager36.app.data.FileSearch
import com.filemanager36.app.data.HttpShareServer
import com.filemanager36.app.data.MediaRepository
import com.filemanager36.app.data.Prefs
import com.filemanager36.app.data.ShareConfig
import com.filemanager36.app.data.SortField
import com.filemanager36.app.data.StorageRepo
import com.filemanager36.app.data.TreeCopier
import com.filemanager36.app.data.TreeDeleter
import com.filemanager36.app.data.VaultRepository
import com.filemanager36.app.util.FileKind
import com.filemanager36.app.util.Thumbnails
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.net.Socket
import java.net.URLEncoder
import java.util.Locale
import java.util.Random

/**
 * Durées des opérations lourdes, sur le stockage partagé où sont les vrais fichiers.
 *
 * Hors de la suite ordinaire : il écrit 1,5 Go. À lancer par `scripts/mesures.py`, ou :
 * `am instrument -r -w -e mesures oui -e class com.filemanager36.app.mesures.MesuresTest …`.
 * Chaque mesure est répétée ; la médiane compte, le minimum et le maximum disent la dispersion.
 * En millisecondes, sauf si le nom finit par une autre unité entre parenthèses.
 * N'emploie que des fonctions présentes depuis la 2.6.2, pour comparer deux versions.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class MesuresTest {

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val ui get() = instr.uiAutomation
    private val ctx = instr.targetContext
    private val root = File(Environment.getExternalStorageDirectory(), "36audit-mesures")
    private val random = Random(36)

    @Before
    fun prepare() {
        assumeTrue(args.getString("mesures") == "oui")
        check(ctx.packageName.endsWith(".audit")) { "Refus : ce n'est pas la version d'essai" }
        root.deleteRecursively()
        check(root.mkdirs()) { "Accès aux fichiers non accordé" }
    }

    @After
    fun range() { root.deleteRecursively() }

    private fun mesure(nom: String, fois: Int = 3, mo: Int = 0, avant: () -> Unit = {}, action: () -> Unit) {
        val ms = List(fois) {
            avant()
            System.gc()
            val t = System.nanoTime()
            action()
            (System.nanoTime() - t) / 1_000_000.0
        }
        note(nom, ms, mo)
    }

    private fun note(nom: String, valeurs: List<Double>, mo: Int = 0) {
        val v = valeurs.sorted()
        instr.sendStatus(36, Bundle().apply {
            // Le nom reste hors du format : il peut contenir « % ».
            putString("mesure", "$nom;" + "%.1f;%.1f;%.1f;%d;%d".format(Locale.ROOT, v[v.size / 2], v.first(), v.last(), v.size, mo))
        })
    }

    private fun petits(dir: File, n: Int, taille: Int = 4096): File {
        dir.mkdirs()
        val data = ByteArray(taille).also { random.nextBytes(it) }
        repeat(n) { File(dir, "fichier %05d.txt".format(it)).writeBytes(data) }
        return dir
    }

    private fun gros(file: File, mo: Int): File {
        val bloc = ByteArray(1 shl 20).also { random.nextBytes(it) }
        file.outputStream().use { out -> repeat(mo) { bloc[it % bloc.size]++; out.write(bloc) } }
        return file
    }

    private fun neuf(nom: String) = File(root, nom).also { it.deleteRecursively(); it.mkdirs() }

    @Test
    fun a_parcourir() {
        val dir = petits(File(root, "liste"), 3_000, 10)
        mesure("ouvrir un dossier de 3 000 fichiers", 5) {
            check(StorageRepo.list(dir, false, SortField.NAME, true, true)?.size == 3_000)
        }
        val items = List(20_000) { FileItem("/s/$it", "Photo ${random.nextInt(99_999)}.jpg", false, it.toLong(), it.toLong(), false, -1) }
        mesure("trier 20 000 photos par nom", 5) { check(MediaRepository.sort(items, SortField.NAME, true).size == 20_000) }
        repeat(30) { petits(File(root, "arbre/dossier $it"), 100, 10) }
        mesure("chercher parmi 6 000 fichiers") {
            var n = 0
            FileSearch.search(listOf(root), "fichier 00042", false, 500) { n++ }
            check(n == 31) { "$n trouvés" }
        }
        mesure("supprimer 3 000 fichiers", 1) { check(TreeDeleter.delete(listOf(dir)).remaining.isEmpty()) }
    }

    @Test
    fun b_copier() {
        val lot = petits(File(root, "lot"), 2_000)
        val film = gros(File(root, "film.bin"), 256)
        mesure("copier 2 000 petits fichiers", avant = { neuf("ici") }) {
            check(TreeCopier.run(listOf(lot), File(root, "ici"), move = false).failed.isEmpty())
        }
        mesure("copier un fichier de 256 Mo", mo = 256, avant = { neuf("ici") }) {
            check(TreeCopier.run(listOf(film), File(root, "ici"), move = false).failed.isEmpty())
        }
        // Comme vers un autre stockage : copie, écriture assurée sur le support, puis effacement.
        mesure("déplacer 2 000 petits fichiers vers un autre stockage", 1, avant = { neuf("ici") }) {
            check(TreeCopier.run(listOf(lot), File(root, "ici"), move = true, allowRename = false).failed.isEmpty())
        }
    }

    @Test
    fun c_archives() {
        val dir = petits(File(root, "source"), 500)
        gros(File(dir, "gros.bin"), 100)
        val zip = File(root, "a.zip")
        mesure("compresser 500 fichiers et 100 Mo", mo = 102, avant = { zip.delete() }) {
            FileOperations.zip(listOf(dir), zip).getOrThrow()
        }
        mesure("extraire 501 fichiers et 100 Mo", mo = 102, avant = { neuf("ici") }) {
            check(Archives.extract(zip, File(root, "ici")).files == 501)
        }
    }

    @Test
    fun d_coffre() {
        val vaultDir = File(ctx.filesDir, "vault")
        val prefs = Prefs(ctx)
        fun code() = "1234".toCharArray()
        try {
            vaultDir.deleteRecursively()
            prefs.clearVault()
            val vault = VaultRepository(ctx, prefs)
            vault.setup(code()).getOrThrow()
            mesure("déverrouiller le coffre", 5, avant = { vault.lock() }) { check(vault.unlockWithPassword(code())) }
            mesure("mettre 100 Mo au coffre", mo = 100, avant = { gros(File(root, "secret.bin"), 100) }) {
                check(vault.importFiles(listOf(File(root, "secret.bin"))).failed.isEmpty())
            }
            val entry = vault.loadIndex().first()
            mesure("ressortir 100 Mo du coffre", mo = 100, avant = { neuf("ici") }) {
                vault.exportEntry(entry, File(root, "ici"), false).getOrThrow()
            }
            mesure("mettre 300 petits fichiers au coffre", 1, avant = { petits(File(root, "petits"), 300) }) {
                check(vault.importFiles(File(root, "petits").listFiles()!!.toList()).failed.isEmpty())
            }
        } finally {
            vaultDir.deleteRecursively()
            prefs.clearVault()
        }
    }

    @Test
    fun e_images() {
        val photo = File(root, "photo 0.jpg")
        val bmp = Bitmap.createBitmap(4_000, 3_000, Bitmap.Config.ARGB_8888)
        val line = IntArray(4_000)
        for (y in 0 until 3_000) {
            for (x in line.indices) line[x] = 0xFF000000.toInt() or ((x * 255 / 4_000) shl 16) or ((y * 255 / 3_000) shl 8) or random.nextInt(64)
            bmp.setPixels(line, 0, 4_000, 0, y, 4_000, 1)
        }
        photo.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        val photos = List(40) { i -> File(root, "photo ${i + 1}.jpg").also { photo.copyTo(it) } }
        mesure("40 vignettes de photos de 12 Mpx", avant = { Thumbnails.clear() }) {
            runBlocking { check(photos.map { async { Thumbnails.load(ctx, it, FileKind.IMAGE) } }.awaitAll().none { it == null }) }
        }
        mesure("ouvrir une photo de 12 Mpx en grand", 5) { checkNotNull(Thumbnails.loadFull(photo)).recycle() }
    }

    /** Sert le seul dossier des mesures. Un mandataire : la signature d'un rappel diffère entre les versions comparées. */
    private fun serveur(code: String?): HttpShareServer {
        val config = ShareConfig(rootPath = root.path, inboxPath = File(root, "recus").path, requireCode = code != null)
        val hooks = java.lang.reflect.Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(HttpShareServer.Hooks::class.java)
        ) { _, m, a ->
            when (m.name) { "config" -> config; "accessCode" -> code; "onOfferReceived" -> true; "onIncomingStart" -> a!![0]; else -> null }
        } as HttpShareServer.Hooks
        return HttpShareServer(ctx, hooks)
    }

    @Test
    fun f_partage() {
        val server = serveur(null)
        val port = server.start(0, "127.0.0.1").getOrThrow()
        fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

        /** Renvoie les octets reçus. */
        fun appel(tete: String, corps: ((java.io.OutputStream) -> Unit)? = null): Long = Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().apply { write("$tete\r\nHost: 127.0.0.1:$port\r\nX-Fm36: 1\r\nConnection: close\r\n\r\n".toByteArray()); corps?.invoke(this); flush() }
            val buf = ByteArray(1 shl 16)
            var n = 0L
            val input = s.getInputStream()
            var first = ""
            while (true) { val r = input.read(buf); if (r < 0) break; if (n == 0L) first = String(buf, 0, minOf(r, 20)); n += r }
            check(" 200 " in first) { first }
            n
        }
        try {
            gros(File(root, "film.bin"), 256)
            petits(File(root, "liste"), 3_000, 10)
            mesure("page web : afficher 3 000 fichiers") { appel("GET /api/list?path=${enc(File(root, "liste").path)} HTTP/1.1") }
            mesure("page web : télécharger 256 Mo (sans Wi-Fi)", mo = 256) {
                check(appel("GET /api/file?path=${enc(File(root, "film.bin").path)} HTTP/1.1") > 256L shl 20)
            }
            val bloc = ByteArray(1 shl 20)
            val debut = "--X\r\nContent-Disposition: form-data; name=\"file\"; filename=\"recu.bin\"\r\n\r\n".toByteArray()
            val fin = "\r\n--X--\r\n".toByteArray()
            val total = debut.size + (256L shl 20) + fin.size
            mesure("page web : envoyer 256 Mo (sans Wi-Fi)", mo = 256, avant = { neuf("recus") }) {
                appel(
                    "POST /api/upload?path=${enc(File(root, "recus").path)}&size=${256L shl 20} HTTP/1.1\r\n" +
                        "Content-Type: multipart/form-data; boundary=X\r\nContent-Length: $total"
                ) { out -> out.write(debut); repeat(256) { out.write(bloc) }; out.write(fin) }
            }
        } finally { server.stop() }
    }

    // ---------- À l'écran ----------

    private fun shell(commande: String): String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(commande)).use { it.readBytes().decodeToString() }

    /**
     * Place d'un texte franchement à l'écran, ou null. Lu par l'accessibilité : rien ne sort du
     * téléphone, l'ordinateur ne voit que les durées.
     */
    private fun visible(texte: String, delai: Long): Rect? {
        val fin = SystemClock.uptimeMillis() + delai
        val haut = ctx.resources.displayMetrics.heightPixels
        do {
            val pile = ArrayDeque(listOfNotNull(ui.rootInActiveWindow))
            while (pile.isNotEmpty()) {
                val n = pile.removeFirst()
                if (n.text?.toString()?.startsWith(texte) == true) {
                    val r = Rect().also(n::getBoundsInScreen)
                    if (r.height() > 8 && r.centerY() in haut / 12..haut * 7 / 8) return r
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { pile.add(it) }
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < fin)
        return null
    }

    private fun touche(texte: String) {
        var r = visible(texte, 3_000)
        repeat(40) { if (r == null) { glisse(0.7f, 0.35f, 250); SystemClock.sleep(800); r = visible(texte, 300) } }
        // La liste glisse encore : toucher maintenant l'arrêterait seulement.
        for (i in 1..15) { val avant = r; SystemClock.sleep(150); r = visible(texte, 300) ?: r; if (r == avant) break }
        checkNotNull(r) { "« $texte » introuvable" }.let { doigt(it.exactCenterX(), it.exactCenterY(), it.exactCenterY(), 40) }
        SystemClock.sleep(700)
    }

    private fun glisse(de: Float, a: Float, ms: Long) = ctx.resources.displayMetrics.let {
        doigt(it.widthPixels * 0.5f, it.heightPixels * de, it.heightPixels * a, ms)
    }

    /** Un doigt posé, déplacé à 120 positions par seconde, levé. */
    private fun doigt(x: Float, y1: Float, y2: Float, ms: Long) {
        val t0 = SystemClock.uptimeMillis()
        fun envoie(action: Int, y: Float) {
            val e = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            ui.injectInputEvent(e, false)
            e.recycle()
        }
        envoie(MotionEvent.ACTION_DOWN, y1)
        while (true) {
            SystemClock.sleep(8)
            val part = (SystemClock.uptimeMillis() - t0).toFloat() / ms
            if (part >= 1f) break
            envoie(MotionEvent.ACTION_MOVE, y1 + (y2 - y1) * part)
        }
        envoie(MotionEvent.ACTION_UP, y2)
    }

    /** Le défilement jugé par Android lui-même (`dumpsys gfxinfo`), en trois séries de huit gestes. */
    private fun defile(nom: String, avant: () -> Unit = {}) {
        val typique = ArrayList<Double>(); val lente = ArrayList<Double>(); val retard = ArrayList<Double>()
        repeat(3) {
            avant()
            shell("dumpsys gfxinfo ${ctx.packageName} reset")
            repeat(5) { glisse(0.8f, 0.25f, 180); SystemClock.sleep(500) }
            repeat(3) { glisse(0.3f, 0.85f, 180); SystemClock.sleep(500) }
            val lu = shell("dumpsys gfxinfo ${ctx.packageName}")
            fun nombre(motif: String) = Regex(motif).find(lu)?.groupValues?.get(1)?.toDouble() ?: error("gfxinfo illisible : $motif")
            check(nombre("Total frames rendered: (\\d+)") > 10) { "L'écran n'a pas défilé" }
            typique += nombre("50th percentile: (\\d+)ms")
            lente += nombre("95th percentile: (\\d+)ms")
            retard += nombre("Janky frames: \\d+ \\(([\\d.]+)%\\)")
        }
        note("$nom : durée d'une image", typique)
        note("$nom : 95 images sur 100 sous", lente)
        note("$nom : images en retard (%)", retard)
    }

    private fun memoire(): Double = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }.totalPss / 1024.0

    @Test
    fun g_fluidite() {
        petits(File(root, "liste"), 3_000, 10)
        val photo = File(root, "photo.jpg")
        val bmp = Bitmap.createBitmap(1_600, 1_200, Bitmap.Config.ARGB_8888)
        bmp.setPixels(IntArray(1_600 * 1_200) { 0xFF000000.toInt() or random.nextInt(0xFFFFFF) }, 0, 1_600, 0, 0, 1_600, 1_200)
        photo.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 60, it) }
        bmp.recycle()
        val album = File(root, "album").also { it.mkdirs() }
        repeat(200) { photo.copyTo(File(album, "photo %03d.jpg".format(it))) }

        val activite = instr.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            // La fenêtre des nouveautés s'ouvre au premier lancement d'une version.
            if (visible("Nouveautés de", 3_000) != null) { shell("input keyevent KEYCODE_BACK"); SystemClock.sleep(800) }
            SystemClock.sleep(3_000)
            System.gc(); SystemClock.sleep(500)
            note("mémoire, accueil ouvert (Mo)", listOf(memoire()))
            shell("dumpsys gfxinfo ${ctx.packageName} reset")
            val cpu = Process.getElapsedCpuTime()
            SystemClock.sleep(10_000)
            note("accueil au repos : processeur utilisé en 10 s", listOf((Process.getElapsedCpuTime() - cpu).toDouble()))
            val lu = shell("dumpsys gfxinfo ${ctx.packageName}")
            note("accueil au repos : images dessinées en 10 s (images)", listOf(Regex("Total frames rendered: (\\d+)").find(lu)!!.groupValues[1].toDouble()))

            touche("Stockage interne")
            touche(root.name)
            touche("liste")
            check(visible("fichier 0000", 8_000) != null) { "La liste ne s'est pas ouverte" }
            defile("défiler 3 000 fichiers")
            shell("input keyevent KEYCODE_BACK"); SystemClock.sleep(1_000)
            touche("album")
            check(visible("photo 0", 8_000) != null) { "L'album ne s'est pas ouvert" }
            defile("défiler 200 photos") { Thumbnails.clear() }
            SystemClock.sleep(1_500)
            note("mémoire, après 200 photos (Mo)", listOf(memoire()))
        } finally {
            instr.runOnMainSync { activite.finish() }
        }
    }

    /**
     * Débit réel vers un ordinateur : lui seul mesure, ce test ne fait que servir. Seulement si une
     * adresse est donnée (`-e adresse <IP du téléphone>`), avec un code neuf, et sur le seul dossier
     * des mesures, rempli de hasard. S'arrête quand l'ordinateur crée le fichier « fin ».
     */
    @Test
    fun h_reseau() {
        val adresse = args.getString("adresse")
        assumeTrue(adresse != null)
        gros(File(root, "film.bin"), 256)
        neuf("recus")
        val code = "%06d".format(java.security.SecureRandom().nextInt(1_000_000))
        val server = serveur(code)
        val port = server.start(0, adresse!!).getOrThrow()
        try {
            instr.sendStatus(36, Bundle().apply { putString("serveur", "$adresse;$port;$code;${root.path}") })
            val fin = SystemClock.uptimeMillis() + 240_000
            while (!File(root, "fin").exists() && SystemClock.uptimeMillis() < fin) SystemClock.sleep(200)
        } finally { server.stop() }
    }
}
