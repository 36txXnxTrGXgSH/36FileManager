package com.filemanager36.app.data

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.filemanager36.app.util.SafeName
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.SecretKey

/**
 * Coffre-fort : les fichiers déplacés ici sont chiffrés en AES-256 dans le stockage
 * privé de l'application. Ils sont invisibles depuis les autres applications et
 * depuis un ordinateur relié en USB.
 *
 * ## Ne jamais perdre un fichier
 * Un fichier du coffre n'existe plus qu'ici, et sans la liste (`index.enc`) il n'a plus ni nom
 * ni place à l'écran. D'où l'ordre, le même partout :
 * 1. le contenu chiffré est écrit sous un nom provisoire ([PART]) et attendu sur le support ;
 * 2. sous le même verrou, il reçoit son nom définitif et la liste est enregistrée — ancienne
 *    version gardée dans `index.bak` ;
 * 3. l'original est effacé, et seulement s'il n'a pas changé depuis.
 *
 * Tué net à n'importe quelle étape, il reste toujours une copie lisible et une liste complète.
 * Un contenu chiffré que la liste ne connaît pas est montré quand même, sans son nom ([lost]).
 */
class VaultRepository(context: Context, private val prefs: Prefs) {

    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val vaultDir: File = File(appContext.filesDir, "vault").apply { mkdirs() }
    private val indexFile: File = File(vaultDir, "index.enc")
    /** Nouvelle liste, complète mais pas encore à sa place. */
    private val indexTmp: File = File(vaultDir, "index.tmp")
    /** Liste précédente. */
    private val indexOld: File = File(vaultDir, "index.bak")

    /** Clé de données en mémoire, non nulle uniquement quand le coffre est déverrouillé. */
    @Volatile
    var dataKey: SecretKey? = null
        private set

    val isUnlocked: Boolean get() = dataKey != null
    val isConfigured: Boolean get() = prefs.isVaultConfigured

    private class Interrupted : IOException("Annulé")

    // ------------------------------------------------------------------
    // Configuration / déverrouillage
    // ------------------------------------------------------------------

    /** Première configuration : crée le sel, la DEK et l'emballe avec le code choisi. */
    @Synchronized
    fun setup(password: CharArray): Result<Unit> = runCatching {
        // Recréer remplacerait la clé de fichiers déjà chiffrés, dont l'original est effacé.
        check(!isConfigured) { "Le coffre-fort existe déjà" }
        // Des fichiers chiffrés sans code enregistré : leurs réglages ont été perdus. Ce n'est
        // pas une raison pour écrire par-dessus — ils sont mis de côté, pas effacés.
        val found = vaultDir.listFiles().orEmpty()
        if (found.none { it.name.endsWith(BLOB) }) {
            // Rien d'autre que la liste vide d'une création interrompue.
            found.forEach { it.delete() }
        } else {
            val aside = File(appContext.filesDir, "vault-ancien-${System.currentTimeMillis()}")
            check(vaultDir.renameTo(aside)) { "Un ancien coffre est présent et ne peut pas être mis de côté" }
        }
        vaultDir.mkdirs()
        val salt = VaultCrypto.randomBytes(16)
        val kek = VaultCrypto.deriveKey(password, salt)
        val dek = VaultCrypto.newDataKey()
        // La liste avant le code : dans l'autre ordre, l'application tuée entre les deux laissait un
        // coffre où plus rien ne pouvait entrer, et impossible à recréer.
        saveIndex(emptyList(), dek)
        check(prefs.saveVaultKey(VaultCrypto.encode(salt), VaultCrypto.wrapDataKey(kek, dek))) {
            "Enregistrement du code impossible"
        }
        dataKey = dek
    }

    fun unlockWithPassword(password: CharArray): Boolean {
        val saltB64 = prefs.vaultSalt ?: return false
        val wrapped = prefs.vaultWrappedKey ?: return false
        return runCatching {
            val kek = VaultCrypto.deriveKey(password, VaultCrypto.decode(saltB64))
            dataKey = VaultCrypto.unwrapDataKey(kek, wrapped)
            true
        }.getOrDefault(false)
    }

    fun unlockWithKey(key: SecretKey) { dataKey = key }

    fun lock() { dataKey = null }

    /** Change le code. Les fichiers ne sont pas rechiffrés : seule leur clé est remballée. */
    fun changePassword(oldPassword: CharArray, newPassword: CharArray): Result<Unit> = runCatching {
        check(unlockWithPassword(oldPassword)) { "Code actuel incorrect" }
        val dek = dataKey!!
        val salt = VaultCrypto.randomBytes(16)
        val kek = VaultCrypto.deriveKey(newPassword, salt)
        check(prefs.saveVaultKey(VaultCrypto.encode(salt), VaultCrypto.wrapDataKey(kek, dek))) {
            "Enregistrement du nouveau code impossible : l'ancien reste valable"
        }
    }

    // ------------------------------------------------------------------
    // Index chiffré
    // ------------------------------------------------------------------

    /** Contenu du coffre ; vide s'il est verrouillé. */
    fun loadIndex(): List<VaultEntry> = dataKey?.let { synchronized(LOCK) { readIndex(it) } } ?: emptyList()

    private fun readIndex(dek: SecretKey): List<VaultEntry> {
        val known = decodeIndex(indexFile, dek)
            // Tué entre les deux renommages de `saveIndex` : la nouvelle liste est complète, il ne
            // lui manque que son nom.
            ?: decodeIndex(indexTmp, dek)?.also { if (!indexFile.exists()) indexTmp.renameTo(indexFile) }
            // La liste précédente ne connaît pas les derniers ajouts.
            ?: decodeIndex(indexOld, dek)
            ?: emptyList()
        return known + lost(known)
    }

    private fun decodeIndex(file: File, dek: SecretKey): List<VaultEntry>? {
        if (!file.exists()) return null
        return runCatching {
            json.decodeFromString<List<VaultEntry>>(
                VaultCrypto.gcmDecrypt(dek, file.readText()).toString(Charsets.UTF_8)
            )
        }.getOrNull()
    }

    /**
     * Contenus chiffrés que la liste ne connaît pas : liste abîmée, ou écrasée par une version
     * d'avant la 2.7.0. Seul leur nom est perdu, la clé les ouvre toujours. Les taire ferait croire
     * qu'ils n'existent plus.
     */
    private fun lost(known: List<VaultEntry>): List<VaultEntry> {
        val ids = known.mapTo(HashSet()) { it.id }
        val before = known.count { it.nameLost }
        return vaultDir.listFiles { f -> f.name.endsWith(BLOB) && f.name.removeSuffix(BLOB) !in ids }
            .orEmpty()
            .sortedBy { it.lastModified() }
            .mapIndexed { i, f ->
                VaultEntry(
                    id = f.name.removeSuffix(BLOB),
                    name = "Fichier retrouvé ${before + i + 1} (nom perdu)",
                    originalPath = "",
                    size = 0,
                    addedAt = f.lastModified(),
                    format = VaultEntry.FORMAT_UNKNOWN
                )
            }
    }

    /**
     * Toute modification part de la liste du disque, une à la fois : deux opérations menées
     * par deux fenêtres de l'application ne s'effacent pas l'une l'autre.
     */
    private fun updateIndex(change: (List<VaultEntry>) -> List<VaultEntry>) {
        // Échouer bruyamment : un enregistrement silencieusement ignoré alors que le
        // coffre vient d'être verrouillé orphelinerait des fichiers déjà chiffrés.
        val dek = dataKey ?: error("Coffre verrouillé")
        synchronized(LOCK) { saveIndex(change(readIndex(dek)), dek) }
    }

    /** À tout instant, une liste complète existe sous l'un des trois noms. */
    private fun saveIndex(entries: List<VaultEntry>, dek: SecretKey) {
        val plain = json.encodeToString(entries).toByteArray(Charsets.UTF_8)
        FileOutputStream(indexTmp).use {
            it.write(VaultCrypto.gcmEncrypt(dek, plain).toByteArray(Charsets.US_ASCII))
            it.fd.sync()
        }
        if (indexFile.exists()) {
            // Une liste illisible n'est pas une bonne copie de secours : gardée à part.
            val keep = if (decodeIndex(indexFile, dek) != null) indexOld
            else File(vaultDir, "index.illisible-${System.currentTimeMillis()}")
            indexFile.renameTo(keep)
        }
        if (!indexTmp.renameTo(indexFile)) throw IOException("Enregistrement de la liste du coffre impossible")
        // Les renommages eux-mêmes, sur le support.
        runCatching { FileChannel.open(vaultDir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
    }

    // ------------------------------------------------------------------
    // Ajouter / restaurer / supprimer
    // ------------------------------------------------------------------

    private fun blobFile(id: String) = File(vaultDir, "$id$BLOB")

    /** Contenu chiffré que la liste ne connaît pas encore : effacé au lancement s'il en reste. */
    private fun partFile(id: String) = File(vaultDir, "$id$PART")

    /** Un élément déjà chiffré, dont l'original n'est pas encore effacé. */
    private class Stored(val src: File, val entry: VaultEntry, val before: Map<Path, Pair<Long, Long>>)

    /**
     * Déplace des fichiers vers le coffre : chiffrement puis suppression de l'original.
     * Un dossier est compressé en ZIP **pendant** le chiffrement : aucune copie en clair n'est
     * écrite, même un instant.
     *
     * La liste est enregistrée par lots. À chaque fichier, 5 000 photos auraient fait écrire
     * plusieurs gigaoctets de listes successives.
     *
     * @param onProgress nom de l'élément, octets traités, total.
     */
    fun importFiles(
        sources: List<File>,
        isCancelled: () -> Boolean = { false },
        onProgress: (String, Long, Long) -> Unit = { _, _, _ -> }
    ): FileOperations.OperationResult {
        val dek = dataKey ?: return FileOperations.OperationResult(0, listOf("Coffre verrouillé"))
        val failed = mutableListOf<String>()
        val waiting = ArrayList<Stored>()
        var ok = 0
        val total = sources.sumOf { sizeOf(it) }
        var done = 0L

        fun commit() {
            if (waiting.isEmpty()) return
            try {
                updateIndex { known ->
                    waiting.forEach {
                        if (!partFile(it.entry.id).renameTo(blobFile(it.entry.id))) throw IOException("enregistrement impossible")
                    }
                    known + waiting.map { it.entry }
                }
            } catch (e: Exception) {
                waiting.forEach {
                    partFile(it.entry.id).delete()
                    blobFile(it.entry.id).delete()
                    failed += "${it.src.name} : ${e.message ?: "erreur"}"
                }
                waiting.clear()
                return
            }
            for (s in waiting) {
                if (removeOriginal(s)) ok++
                else failed += "${s.src.name} : chiffré, mais l'original est toujours dans son dossier, à effacer vous-même"
            }
            waiting.clear()
        }

        for (src in sources) {
            if (isCancelled()) break
            onProgress(src.name, done, total)
            val id = UUID.randomUUID().toString()
            val part = partFile(id)
            try {
                val isDir = src.isDirectory
                val modified = src.lastModified()
                val before = snapshot(src)
                val needed = before.values.sumOf { it.first.coerceAtLeast(0) }
                // Les originaux du lot en attente occupent encore la place : les effacer en rend.
                if (tight(vaultDir, needed)) commit()
                if (tight(vaultDir, needed)) throw IOException("place insuffisante pour la copie chiffrée")
                val tick: (Int) -> Unit = { done += it; onProgress(src.name, done, total) }
                val size = encryptTo(part, dek) { out ->
                    if (isDir) FileOperations.zipTo(listOf(src), out, isCancelled, tick)
                    else FileInputStream(src).use { input ->
                        val buffer = ByteArray(BUFFER)
                        while (true) {
                            if (isCancelled()) throw Interrupted()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            tick(n)
                        }
                    }
                }
                waiting += Stored(
                    src,
                    VaultEntry(
                        id = id,
                        name = if (isDir) "${src.name}.zip" else src.name,
                        originalPath = src.absolutePath,
                        size = size,
                        addedAt = System.currentTimeMillis(),
                        isDirectory = isDir,
                        format = VaultEntry.FORMAT_AUTHENTICATED,
                        modified = modified
                    ),
                    before
                )
                if (waiting.size >= BATCH || waiting.sumOf { it.entry.size } >= BATCH_BYTES) commit()
            } catch (e: Exception) {
                part.delete()
                if (e is Interrupted || e is FileOperations.ZipCancelled) break
                failed += "${src.name} : ${e.message ?: "erreur"}"
            }
        }
        // Annulé ou non, ce qui est chiffré en entier est enregistré.
        commit()
        onProgress("", total, total)
        return FileOperations.OperationResult(ok, failed)
    }

    /** Moins de [needed] octets libres. Une place inconnue (0) n'est pas une place nulle : l'écriture dira. */
    private fun tight(dir: File, needed: Long): Boolean = dir.usableSpace in 1 until needed + SPACE_MARGIN

    private fun sizeOf(file: File): Long =
        if (file.isDirectory) TreeScanner.measure(listOf(file)).bytes else file.length()

    /** Taille et date de tout ce que contient [src] : cela seul pourra être effacé. */
    private fun snapshot(src: File): Map<Path, Pair<Long, Long>> {
        if (!src.exists()) throw IOException("introuvable")
        val seen = ConcurrentHashMap<Path, Pair<Long, Long>>()
        val unreadable = TreeScanner.walk(listOf(src)) { _, path, _, a ->
            seen[path] = (if (a.isRegularFile) a.size() else -1L) to a.lastModifiedTime().toMillis()
        }
        if (unreadable[0] > 0) throw IOException("${unreadable[0]} élément(s) illisible(s)")
        return seen
    }

    /** Une photo arrivée dans le dossier pendant le chiffrement n'est pas dans le coffre : elle reste. */
    private fun removeOriginal(s: Stored): Boolean =
        TreeDeleter.delete(listOf(s.src), accept = { path, a ->
            val known = s.before[path]
            known != null && (!a.isRegularFile || (a.size() == known.first && a.lastModifiedTime().toMillis() == known.second))
        }).remaining.isEmpty()

    /** Restaure une entrée vers un dossier du stockage, puis la retire du coffre. */
    fun exportEntry(entry: VaultEntry, destDir: File, removeFromVault: Boolean): Result<File> = runCatching {
        restore(entry, destDir).also { if (removeFromVault) deleteEntries(setOf(entry.id)) }
    }

    /** Restaure plusieurs entrées et les retire du coffre, par lots. */
    fun restoreEntries(
        entries: List<VaultEntry>,
        destDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (String, Long, Long) -> Unit = { _, _, _ -> }
    ): FileOperations.OperationResult {
        val failed = mutableListOf<String>()
        val restored = LinkedHashSet<String>()
        var pending = 0L
        var ok = 0
        val total = entries.sumOf { it.size }
        var done = 0L
        fun commit() {
            runCatching { deleteEntries(restored.toSet()) }
                .onFailure { failed += "${restored.size} fichier(s) restauré(s), mais toujours dans le coffre : ${it.message}" }
            restored.clear()
            pending = 0L
        }
        for (entry in entries) {
            if (isCancelled()) break
            // Un fichier restauré existe deux fois tant que sa copie chiffrée est là : trente vidéos
            // de 1 Go ne tenaient pas dans 10 Go libres.
            if (restored.size >= BATCH || pending >= BATCH_BYTES || (restored.isNotEmpty() && tight(destDir, entry.size))) commit()
            try {
                onProgress(entry.name, done, total)
                restore(entry, destDir, isCancelled) { done += it; onProgress(entry.name, done, total) }
                ok++
                restored += entry.id
                pending += entry.size
            } catch (e: Interrupted) {
                break
            } catch (e: Exception) {
                failed += "${entry.name} : ${e.message ?: "erreur"}"
            }
        }
        commit()
        return FileOperations.OperationResult(ok, failed)
    }

    private fun restore(
        entry: VaultEntry,
        destDir: File,
        isCancelled: () -> Boolean = { false },
        onBytes: (Int) -> Unit = {}
    ): File {
        val dek = dataKey ?: error("Coffre verrouillé")
        if (!destDir.isDirectory && !destDir.mkdirs()) error("Dossier de destination introuvable")
        // Le dossier « Réunion 14:30 » est devenu « Réunion 14:30.zip », un nom de *fichier*, que le
        // stockage refuse alors qu'il l'acceptait pour un dossier.
        val target = FileOperations.uniqueTarget(destDir, FileOperations.storableName(destDir, shortName(entry)))
        // Vérifié avant de recevoir son nom : ni tronqué, ni altéré. Attendu sur le support, car
        // la copie chiffrée va être détruite.
        val written = FileOperations.writeWhole(target, sync = true) { out ->
            val counted = CountingOutput(out)
            decryptTo(entry, counted, dek, isCancelled, onBytes)
            if (entry.size > 0 && counted.count != entry.size) error("Restauration incomplète de « ${entry.name} »")
        }
        if (entry.modified > 0) written.setLastModified(entry.modified)
        return written
    }

    /** « .zip » ajouté au nom d'un dossier peut dépasser les 255 octets permis. */
    private fun shortName(entry: VaultEntry): String =
        if (entry.name.toByteArray().size <= 245) entry.name else SafeName.orDefault(entry.name, "sans-nom")

    private class CountingOutput(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    }

    /** Déchiffre temporairement dans le cache pour ouverture / aperçu. */
    fun decryptToCache(
        entry: VaultEntry,
        isCancelled: () -> Boolean = { false },
        onBytes: (Int) -> Unit = {}
    ): Result<File> = runCatching {
        val dek = dataKey ?: error("Coffre verrouillé")
        val dir = File(appContext.cacheDir, "vault_open").apply { mkdirs() }
        if (dir.usableSpace in 1 until entry.size + SPACE_MARGIN) error("place insuffisante")
        val target = File(dir, shortName(entry))
        if (target.exists()) target.delete()
        FileOperations.writeWhole(target) { decryptTo(entry, it, dek, isCancelled, onBytes) }
    }

    /**
     * Chiffre vers [target] ce que [write] envoie, au format authentifié (voir
     * [VaultEntry.format]).
     *
     * Disposition : `IV(16) || AES-256-CBC(contenu) || HMAC-SHA256(32)`, le HMAC
     * couvrant l'IV **et** le texte chiffré — « chiffrer puis authentifier », le seul
     * ordre qui interdise à un attaquant de faire travailler le déchiffrement sur des
     * données de son choix.
     *
     * @return nombre d'octets en clair.
     */
    private fun encryptTo(target: File, dek: SecretKey, write: (OutputStream) -> Unit): Long {
        val iv = VaultCrypto.newFileIv()
        val cipher = VaultCrypto.fileCipher(dek, true, iv)
        val mac = VaultCrypto.newMac(dek)
        mac.update(iv)
        var clear = 0L
        FileOutputStream(target).use { fos ->
            fos.write(iv)
            write(object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    clear += len
                    cipher.update(b, off, len)?.let { mac.update(it); fos.write(it) }
                }
            })
            cipher.doFinal()?.let { mac.update(it); fos.write(it) }
            fos.write(mac.doFinal())
            // L'original va être effacé : la copie chiffrée doit être sur le support, pas
            // seulement en mémoire.
            fos.fd.sync()
        }
        return clear
    }

    /**
     * Déchiffrement explicite (sans CipherInputStream, qui avale silencieusement les
     * erreurs de remplissage et produirait un fichier tronqué présenté comme valide).
     *
     * Sur une entrée au format 2, le HMAC est recalculé pendant la lecture et vérifié à
     * la fin : une altération du fichier chiffré fait échouer la restauration au lieu de
     * livrer un contenu silencieusement modifié. L'appelant efface alors ce qu'il a écrit — un
     * demi-fichier présenté comme valide serait pire que pas de fichier du tout.
     *
     * Le format 1 (coffres créés avant la 2.1.0) est lu comme avant, sans vérification :
     * il n'y a rien à vérifier. Ces entrées passent au format 2 dès qu'elles sont
     * restaurées puis replacées dans le coffre.
     */
    private fun decryptTo(
        entry: VaultEntry,
        out: OutputStream,
        dek: SecretKey,
        isCancelled: () -> Boolean = { false },
        onBytes: (Int) -> Unit = {}
    ) {
        val blob = blobFile(entry.id)
        if (!blob.exists()) error("Fichier chiffré introuvable")
        val authenticated = entry.format >= VaultEntry.FORMAT_AUTHENTICATED ||
            (entry.format == VaultEntry.FORMAT_UNKNOWN && hasValidMac(blob, dek))
        val macLength = if (authenticated) VaultCrypto.MAC_BYTES else 0
        var payload = blob.length() - 16 - macLength
        if (payload < 0) error("Fichier chiffré incomplet : « ${entry.name} »")

        java.io.DataInputStream(FileInputStream(blob).buffered()).use { input ->
            val iv = ByteArray(16)
            input.readFully(iv)
            val cipher = VaultCrypto.fileCipher(dek, false, iv)
            val mac = if (authenticated) VaultCrypto.newMac(dek).apply { update(iv) } else null
            val buffer = ByteArray(BUFFER)
            while (payload > 0) {
                if (isCancelled()) throw Interrupted()
                val want = minOf(buffer.size.toLong(), payload).toInt()
                val r = input.read(buffer, 0, want)
                if (r <= 0) break
                payload -= r
                mac?.update(buffer, 0, r)
                cipher.update(buffer, 0, r)?.let { out.write(it) }
                onBytes(r)
            }
            val end = try { cipher.doFinal() } catch (e: java.security.GeneralSecurityException) {
                error("« ${entry.name} » est incomplet ou abîmé")
            }
            end?.let { out.write(it) }
            if (mac != null) {
                val expected = ByteArray(VaultCrypto.MAC_BYTES)
                input.readFully(expected)
                if (!VaultCrypto.macEquals(expected, mac.doFinal())) {
                    error("« ${entry.name} » a été altéré depuis son chiffrement")
                }
            }
        }
    }

    /**
     * Fichier retrouvé sans la liste : rien ne dit son format, sauf son empreinte. Sans cet essai, un
     * contenu d'avant la 2.1.0, intact mais sans empreinte, serait annoncé « altéré ».
     */
    private fun hasValidMac(blob: File, dek: SecretKey): Boolean {
        var left = blob.length() - VaultCrypto.MAC_BYTES
        if (left < 16) return false
        val mac = VaultCrypto.newMac(dek)
        java.io.DataInputStream(FileInputStream(blob).buffered(BUFFER)).use { input ->
            val buffer = ByteArray(BUFFER)
            while (left > 0) {
                val r = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (r <= 0) return false
                mac.update(buffer, 0, r)
                left -= r
            }
            val expected = ByteArray(VaultCrypto.MAC_BYTES)
            input.readFully(expected)
            return VaultCrypto.macEquals(expected, mac.doFinal())
        }
    }

    /**
     * Retirés de la liste d'abord : tué entre les deux, il ne reste pas d'entrée sans fichier. Le
     * verrou est gardé jusqu'au bout, sinon une autre fenêtre les prendrait pour des fichiers perdus.
     */
    fun deleteEntries(ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(LOCK) {
            val without: (List<VaultEntry>) -> List<VaultEntry> = { list -> list.filterNot { it.id in ids } }
            try {
                updateIndex(without)
                ids.forEach { blobFile(it).delete() }
            } catch (e: IOException) {
                // Plus un octet libre, même pour réécrire la liste : effacer d'abord en rend.
                ids.forEach { blobFile(it).delete() }
                updateIndex(without)
            }
        }
    }

    /**
     * Efface les copies en clair : fichiers ouverts depuis le coffre, et archives provisoires
     * qu'écrivaient les versions d'avant la 2.7.0.
     */
    fun clearOpenCache() {
        // Une fois par lancement : ces restes viennent d'une application tuée en plein chiffrement.
        // L'original n'avait pas été touché.
        if (LEFTOVERS_CLEANED.compareAndSet(false, true)) {
            vaultDir.listFiles { f -> f.name.endsWith(PART) }?.forEach { it.delete() }
        }
        File(appContext.cacheDir, "vault_open").listFiles()?.forEach { it.delete() }
        appContext.cacheDir.listFiles { f -> f.name.startsWith("vault_") && f.name.endsWith(".zip") }?.forEach { it.delete() }
    }

    private companion object {
        /** Une seule modification de la liste à la fois, toutes fenêtres confondues. */
        val LOCK = Any()
        val LEFTOVERS_CLEANED = java.util.concurrent.atomic.AtomicBoolean(false)
        const val BUFFER = 128 * 1024
        /** Contenu chiffré d'une entrée du coffre. */
        const val BLOB = ".bin"
        /** Contenu chiffré pas encore dans la liste : son original est toujours à sa place. */
        const val PART = ".part"
        const val BATCH = 50
        const val BATCH_BYTES = 64L shl 20
        const val SPACE_MARGIN = 16L shl 20
    }
}
