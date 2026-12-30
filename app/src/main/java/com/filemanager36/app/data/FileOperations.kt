package com.filemanager36.app.data

import android.os.Build
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Opérations sur les fichiers et les dossiers : copier, couper (déplacer),
 * supprimer, renommer, compresser (ZIP), extraire, informations.
 *
 * Toutes ces fonctions sont bloquantes : elles doivent être appelées depuis
 * un contexte d'exécution en arrière-plan (Dispatchers.IO).
 */
object FileOperations {

    class OperationResult(
        val succeeded: Int,
        val failed: List<String>
    ) {
        val hasError: Boolean get() = failed.isNotEmpty()
    }

    // ------------------------------------------------------------------
    // Garde-fous de récursion
    // ------------------------------------------------------------------

    /** Comme [TreeScanner] et [TreeDeleter] : à 32, compresser un dossier plus profond échouait. */
    private const val MAX_DEPTH = 256

    /**
     * Vrai si le chemin est un lien symbolique.
     *
     * Indispensable : « / » expose /sdcard, qui pointe vers le stockage interne, et
     * /proc/<pid>/root, qui pointe vers « / ». Suivre ces liens ferait supprimer tout
     * le stockage en croyant effacer un dossier, ou boucler jusqu'au StackOverflow.
     */
    fun isSymlink(file: File): Boolean =
        // L'élément lui-même, et non tout son chemin : comparer le chemin complet prenait pour un
        // lien tout ce qui se trouve **sous** un lien, et un dossier écrit avec d'autres majuscules.
        runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(true)

    private fun traversable(file: File, depth: Int): Boolean =
        depth < MAX_DEPTH && TreeDeleter.isRealDirectory(file)

    // ------------------------------------------------------------------
    // Copier / déplacer
    // ------------------------------------------------------------------

    /**
     * Évite d'écraser : « photo.jpg » → « photo (1).jpg ».
     *
     * @param taken chemins **en minuscules** déjà promis à d'autres fichiers de la même
     *   opération, et pas encore écrits. Sans eux, deux « IMG_0001.jpg » venus de deux
     *   dossiers recevraient la même destination. En minuscules, car le stockage d'Android
     *   et les cartes SD ne distinguent pas la casse.
     */
    fun uniqueTarget(dir: File, name: String, taken: Set<String> = emptySet()): File {
        // La mémoire d'abord : mille « cover.jpg » demandaient 500 000 lectures du disque.
        fun free(f: File) = f.path.lowercase() !in taken && !f.exists()
        var candidate = File(dir, name)
        if (free(candidate)) return candidate
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (!free(candidate)) {
            val newName = if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext"
            candidate = File(dir, newName)
            i++
        }
        return candidate
    }

    /** Caractères que refusent dans un nom les cartes SD et, depuis Android 11, le stockage interne. */
    const val FORBIDDEN = ":*?\"<>|"

    /** [dir] accepte-t-il [FORBIDDEN] ? Essayé pour de vrai : la règle dépend du support et de la version. */
    fun acceptsForbidden(dir: File): Boolean {
        val probe = File(dir, ".36fm?${System.nanoTime()}")
        return try { probe.createNewFile() } catch (e: java.io.IOException) { false } finally { probe.delete() }
    }

    /**
     * [name] tel que [dir] l'accepte, `_` prenant la place d'un caractère refusé. « Réunion
     * 14:30 » est un nom courant sur Google Drive, un Mac ou un ancien téléphone : le fichier
     * ne pouvait pas être reçu.
     */
    fun storableName(dir: File, name: String): String =
        if (name.none { it in FORBIDDEN } || acceptsForbidden(dir)) name
        else name.map { if (it in FORBIDDEN) '_' else it }.joinToString("")

    /** Pourquoi [name] est refusé dans [dir], si c'est à cause d'un caractère. */
    private fun refusal(dir: File?, name: String): String? {
        val found = name.filter { it in FORBIDDEN }.toSet()
        if (dir == null || found.isEmpty() || acceptsForbidden(dir)) return null
        return "Caractère refusé dans un nom : ${found.joinToString(" ")}"
    }

    /**
     * Pourquoi rien ne peut être écrit dans [dir], ou null si l'écriture est possible.
     *
     * Avant Android 11, l'accès direct aux fichiers lit la carte SD mais n'y écrit pas (il faudrait
     * passer par la fenêtre d'autorisation de dossier d'Android). Sans cette phrase, on
     * apprenait seulement « 1 échec(s) : photo.jpg », ou que l'archive était « endommagée ».
     * `canWrite` peut se tromper dans ce sens-là : une vraie écriture tranche.
     */
    fun readOnlyReason(dir: File?): String? {
        if (dir == null || !dir.isDirectory || dir.canWrite()) return null
        val probe = File(dir, ".36fm${System.nanoTime()}")
        if (runCatching { probe.createNewFile() }.getOrDefault(false)) {
            probe.delete()
            return null
        }
        val removable = dir.path.startsWith("/storage/") && !dir.path.startsWith("/storage/emulated/")
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && removable)
            "Avant Android 11, 36FileManager lit les cartes SD et les clés USB, mais ne peut pas y écrire"
        else "Ce dossier est en lecture seule"
    }

    /** Fin de nom de ce qui n'est pas complet : jamais un fichier ou un dossier de l'utilisateur. */
    const val PARTIAL = ".incomplet"

    /**
     * Nom provisoire de [target] tant qu'il n'est pas complet ; un nom peut déjà frôler les 255
     * octets permis. Le nombre évite le reste d'une copie interrompue, qui porterait le même nom.
     */
    fun partialOf(target: File): File {
        val name = target.name
        val short = if (name.toByteArray().size <= 230) name else Integer.toHexString(name.hashCode())
        return uniqueTarget(target.parentFile!!, "$short.${kotlin.random.Random.nextInt(1000, 100_000)}$PARTIAL")
    }

    /**
     * Donne à [part], complet, le nom [target], ou « nom (1) » si un autre l'a pris entre-temps : le
     * travail d'une heure n'est pas à refaire. Renvoie le nom réellement donné.
     */
    fun settle(part: File, target: File): File {
        var wanted = target
        while (true) {
            try {
                // Sans option, `move` refuse d'écraser, contrairement à `renameTo`.
                java.nio.file.Files.move(part.toPath(), wanted.toPath())
                return wanted
            } catch (e: java.nio.file.FileAlreadyExistsException) {
                wanted = uniqueTarget(target.parentFile!!, target.name)
            }
        }
    }

    /**
     * `Android/data` et `Android/obb`, fermés à toute application depuis Android 11 : ils paraissent
     * vides. Les copier « avec succès » laisserait croire que leur contenu est sauvé.
     */
    fun closedByAndroid(dir: File): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
        (dir.name == "data" || dir.name == "obb") && dir.parentFile?.name == "Android"

    /** Transfert réseau ou cloud interrompu par l'utilisateur. */
    class TransferCancelled : java.io.IOException("Transfert annulé")

    /** Recopie [input] dans [out], en laissant interrompre entre deux blocs ; renvoie les octets copiés. */
    fun pump(input: java.io.InputStream, out: java.io.OutputStream, isCancelled: () -> Boolean = { false }): Long {
        val buffer = ByteArray(DEFAULT_BUFFER)
        var copied = 0L
        while (true) {
            if (isCancelled()) throw TransferCancelled()
            val n = input.read(buffer)
            if (n < 0) return copied
            out.write(buffer, 0, n)
            copied += n
        }
    }

    /** « 3 élément(s) manquant(s), dont film.mkv (accès refusé) » ; ne fait rien si tout est passé. */
    fun throwIfMissing(problems: List<String>) {
        if (problems.isNotEmpty()) throw java.io.IOException("${problems.size} élément(s) manquant(s), dont ${problems.first()}")
    }

    /**
     * Écrit [target] d'un bout à l'autre, ou pas du tout. Le fichier porte un nom provisoire tant
     * que [write] n'a pas fini, et disparaît si elle échoue : un transfert coupé ne laisse jamais
     * la moitié d'un film sous le nom du film.
     *
     * @param sync attend que le contenu soit sur le support : à demander quand l'original va
     *   être effacé.
     * @param replace prend la place d'un fichier existant, une fois tout écrit : une coupure
     *   laisse l'ancienne version intacte.
     * @return le fichier écrit : « nom (1) » si [target] a été pris entre-temps.
     */
    fun writeWhole(
        target: File,
        sync: Boolean = false,
        replace: Boolean = false,
        write: (java.io.OutputStream) -> Unit
    ): File {
        val part = partialOf(target)
        try {
            FileOutputStream(part).use {
                write(it)
                if (sync) it.fd.sync()
            }
            if (!replace) return settle(part, target)
            // D'un seul geste. REPLACE_EXISTING effacerait l'ancienne version, puis renommerait : une
            // carte retirée entre les deux perdait l'ancienne et la nouvelle.
            java.nio.file.Files.move(part.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            return target
        } catch (e: Throwable) {
            part.delete()
            throw e
        }
    }

    /**
     * Copier ou déplacer, sans progression : pour le partage web. L'interface passe
     * directement par [TreeCopier] pour la barre, la vitesse et l'annulation.
     */
    fun copyOrMove(
        sources: List<File>,
        destDir: File,
        move: Boolean,
        onProgress: () -> Unit = {}
    ): OperationResult {
        val outcome = TreeCopier.run(sources, destDir, move) { onProgress() }
        return OperationResult(outcome.succeeded, outcome.failed)
    }

    // ------------------------------------------------------------------
    // Supprimer
    // ------------------------------------------------------------------

    /**
     * Supprime un fichier, ou un dossier et tout son contenu — en parallèle, voir
     * [TreeDeleter]. Sur un lien symbolique on efface le lien, jamais sa cible.
     */
    fun deleteRecursive(file: File): Boolean {
        // Fichier ou lien : un seul effacement, inutile de mettre en route les fils.
        if (!TreeDeleter.isRealDirectory(file)) return file.delete()
        return TreeDeleter.delete(listOf(file)).remaining.isEmpty()
    }

    // ------------------------------------------------------------------
    // Renommer
    // ------------------------------------------------------------------

    fun rename(file: File, newName: String): Result<File> {
        val clean = newName.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Nom vide"))
        if (clean.contains('/')) return Result.failure(IllegalArgumentException("Le nom ne peut pas contenir « / »"))
        val target = File(file.parentFile, clean)
        val parent = file.parentFile
        // « photo.JPG » → « photo.jpg » : le stockage d'Android ne distingue pas la casse, le
        // nouveau nom « existe déjà »… c'est le même fichier. On passe par un nom intermédiaire.
        if (parent != null && clean != file.name && clean.equals(file.name, ignoreCase = true) &&
            parent.list()?.contains(clean) == false
        ) {
            val step = uniqueTarget(parent, "$clean.36fm-tmp")
            if (!file.renameTo(step))
                return Result.failure(IllegalStateException(readOnlyReason(parent) ?: "Renommage impossible"))
            if (step.renameTo(target)) return Result.success(target)
            step.renameTo(file)
            return Result.failure(IllegalStateException("Renommage impossible"))
        }
        if (target.exists()) return Result.failure(IllegalStateException("« $clean » existe déjà"))
        return if (file.renameTo(target)) Result.success(target)
        else Result.failure(IllegalStateException(readOnlyReason(parent) ?: refusal(parent, clean) ?: "Renommage impossible"))
    }

    // ------------------------------------------------------------------
    // Compression ZIP
    // ------------------------------------------------------------------

    /** Compression interrompue par l'utilisateur. */
    class ZipCancelled : java.io.IOException("Compression annulée")

    /**
     * Crée [destZip], ou « nom (1).zip » si ce nom a été pris entre-temps. En cas d'échec ou d'annulation il n'en reste rien : une archive à
     * laquelle il manque des fichiers s'ouvre normalement, et rien ne la distinguerait
     * d'une archive complète.
     */
    fun zip(
        sources: List<File>,
        destZip: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (name: String, done: Int, total: Int) -> Unit = { _, _, _ -> }
    ): Result<File> = runCatching {
        readOnlyReason(destZip.parentFile)?.let { throw java.io.IOException(it) }
        // Dit tout de suite, et non au bout d'une heure de compression.
        sources.flatMap { listOf(it, File(it, "data"), File(it, "obb"), File(it, "Android/data"), File(it, "Android/obb")) }
            .firstOrNull { closedByAndroid(it) && it.isDirectory && it.list().isNullOrEmpty() }
            ?.let { throw java.io.IOException("« Android/${it.name} » est fermé aux applications par Android. Compressez le reste sans le dossier « Android »") }
        val content = TreeScanner.measure(sources, isCancelled)
        if (content.cancelled) throw ZipCancelled()
        val total = (content.files + content.folders).toInt() + sources.count { TreeDeleter.isRealDirectory(it) }
        var done = 0
        writeWhole(destZip) { out ->
            zipTo(sources, out, isCancelled) { name ->
                done++
                onProgress(name, done, total)
            }
        }
    }

    /**
     * Comme [zip], vers un flux. Un élément illisible lève une exception.
     *
     * @param tolerant l'élément illisible est passé et nommé dans [MISSING_LIST], à la fin de
     *   l'archive : une photo abîmée ne prive pas des 499 autres, et on sait laquelle manque.
     * @param accept faux pour laisser un élément, et tout ce qu'il contient, hors de l'archive.
     */
    fun zipTo(
        sources: List<File>,
        out: java.io.OutputStream,
        isCancelled: () -> Boolean = { false },
        onBytes: (Int) -> Unit = {},
        tolerant: Boolean = false,
        accept: (File) -> Boolean = { true },
        onEntry: (String) -> Unit = {}
    ) {
        ZipOutputStream(out.buffered(DEFAULT_BUFFER)).use { zos ->
            val missing = mutableListOf<String>()
            val zipper = Zipper(zos, isCancelled, accept, onBytes, onEntry) { problem ->
                if (!tolerant) throw java.io.IOException(problem)
                missing += problem
            }
            for (src in sources) zipper.add(src, src.name)
            if (missing.isNotEmpty()) {
                val names = sources.mapTo(HashSet()) { it.name }
                val label = generateSequence(0) { it + 1 }
                    .map { if (it == 0) "$MISSING_LIST.txt" else "$MISSING_LIST ($it).txt" }
                    .first { it !in names }
                zos.putNextEntry(ZipEntry(label))
                zos.write(missing.joinToString("\r\n").toByteArray())
                zos.closeEntry()
            }
        }
    }

    private class Zipper(
        val zos: ZipOutputStream,
        val isCancelled: () -> Boolean,
        val accept: (File) -> Boolean,
        val onBytes: (Int) -> Unit,
        val onEntry: (String) -> Unit,
        val onProblem: (String) -> Unit
    ) {
        fun add(file: File, name: String, depth: Int = 0) {
            if (isCancelled()) throw ZipCancelled()
            if (!accept(file)) return
            val modified = file.lastModified()
            if (traversable(file, depth)) {
                val children = file.listFiles() ?: return onProblem("$name : dossier illisible")
                zos.putNextEntry(ZipEntry("$name/").apply { if (modified > 0) time = modified })
                zos.closeEntry()
                onEntry(file.name)
                children.forEach { add(it, "$name/${it.name}", depth + 1) }
                return
            }
            // Ouvert avant de créer l'entrée : un fichier illisible n'y laisse pas une coquille vide.
            val input = try { FileInputStream(file) } catch (e: java.io.IOException) {
                return onProblem("$name : illisible")
            }
            input.use {
                zos.putNextEntry(ZipEntry(name).apply { if (modified > 0) time = modified })
                val buffer = ByteArray(DEFAULT_BUFFER)
                while (true) {
                    if (isCancelled()) throw ZipCancelled()
                    val n = try { input.read(buffer) } catch (e: java.io.IOException) {
                        onProblem("$name : lecture interrompue, fichier incomplet")
                        -1
                    }
                    if (n < 0) break
                    zos.write(buffer, 0, n)
                    onBytes(n)
                }
                zos.closeEntry()
                onEntry(file.name)
            }
        }
    }

    // L'extraction d'archives vit dans [Archives] depuis la 2.6.0 : un seul chemin,
    // pour tous les formats, avec les mêmes garde-fous (chemins, liens, place, mémoire).

    // ------------------------------------------------------------------
    // Informations
    // ------------------------------------------------------------------

    // La fiche « Informations » est construite par [FileDetailsReader].

    fun mimeOf(file: File): String {
        if (file.isDirectory) return "dossier"
        val ext = file.extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    fun newFolder(parent: File, name: String): Result<File> {
        val clean = name.trim()
        if (clean.isEmpty()) return Result.failure(IllegalArgumentException("Nom vide"))
        val f = File(parent, clean)
        if (f.exists()) return Result.failure(IllegalStateException("« $clean » existe déjà"))
        readOnlyReason(parent)?.let { return Result.failure(IllegalStateException(it)) }
        // Avant d'essayer : depuis Android 11, le dossier « Réunion 14:30 » se crée très bien, mais
        // aucun fichier ne peut ensuite y entrer.
        refusal(parent, clean)?.let { return Result.failure(IllegalStateException(it)) }
        return if (f.mkdirs()) Result.success(f) else Result.failure(IllegalStateException("Création impossible"))
    }

    private const val DEFAULT_BUFFER = 128 * 1024
    private const val MISSING_LIST = "FICHIERS-NON-INCLUS"

}
