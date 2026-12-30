package com.filemanager36.app.data

import com.filemanager36.app.util.Formatters
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Copier et déplacer des fichiers et des dossiers, avec une progression exacte en octets,
 * le nombre de fichiers restants, et l'annulation.
 *
 * ## Déroulé
 * 1. **Renommage** (déplacement seulement) : sur le même volume, un dossier entier se
 *    déplace d'un coup, quelle que soit sa taille. Rien à copier.
 * 2. **Inventaire**, en parallèle ([TreeScanner]) : la liste des fichiers et le total
 *    d'octets, d'où la barre, la vitesse et le temps restant. La place libre est vérifiée
 *    avant d'écrire le moindre octet.
 * 3. **Copie**, à 4 fils : sur le stockage partagé d'Android, créer un fichier coûte
 *    ~45 ms quelle que soit sa taille ; à 4 en même temps, 6 fois plus de petits fichiers
 *    par seconde (mesures en § 9.7 ter du dossier de projet). Les dossiers sont créés au
 *    fil de l'eau, juste avant leur premier fichier.
 * 4. **Effacement des originaux** (déplacement), en parallèle ([TreeDeleter]) — et
 *    seulement pour un élément copié **sans aucune erreur**, une fois la copie réellement
 *    écrite sur le support. Un fichier arrivé ou modifié pendant la copie n'est pas effacé.
 *    Une copie incomplète ne coûte donc jamais l'original.
 *
 * ## Erreurs
 * Un fichier illisible n'arrête pas les autres : tout ce qui peut être copié l'est, et le
 * bilan dit combien manquent. L'original d'un élément incomplet est toujours conservé.
 *
 * ## Annulation
 * - Déplacement : les copies déjà faites sont retirées, les originaux n'ont pas bougé —
 *   comme si rien ne s'était passé. Seules nos copies : une photo prise pendant ce temps dans
 *   le dossier d'arrivée y reste.
 * - Copie : les fichiers terminés restent, seul le fichier en cours est retiré (jamais de
 *   fichier tronqué).
 *
 * Aucune dépendance Android : couvert par des tests JVM (`TreeCopierTest`).
 */
object TreeCopier {

    private const val WRITERS = 4
    private const val BUFFER = 256 * 1024

    /** Marge gardée libre sur la destination. */
    private const val SPACE_MARGIN = 16L shl 20

    enum class Phase { RENAME, INVENTORY, COPY, CLEANUP }

    class Progress(
        val phase: Phase,
        val name: String,
        val bytesDone: Long,
        val bytesTotal: Long,
        /**
         * Fichiers traités : copiés, ou originaux effacés en phase [Phase.CLEANUP]. Pour
         * [Phase.RENAME], éléments sélectionnés.
         */
        val filesDone: Long,
        /** Fichiers à traiter ; pendant l'inventaire, éléments trouvés jusque-là. */
        val filesTotal: Long
    )

    class Outcome(
        /** Éléments sélectionnés entièrement copiés ou déplacés. */
        val succeeded: Int,
        val failed: List<String>,
        val cancelled: Boolean,
        /** Annulé pendant l'effacement des originaux : la copie, elle, est complète. */
        val cancelledDuringCleanup: Boolean,
        val filesCopied: Long,
        val filesTotal: Long,
        val bytesCopied: Long,
        /** Déplacement annulé : ce qui reste à l'arrivée, parce qu'un autre y a mis des fichiers. */
        val leftBehind: List<String> = emptyList()
    )

    /** Tous les combien d'échecs on vérifie que le support d'arrivée est encore là. */
    private const val CHECK_EVERY = 200

    /** À partir de cette taille, un fichier est écrit sous un nom provisoire. */
    private const val PARTIAL_FROM = 1L shl 20

    private class Job(val src: File, val target: File, val createdTarget: Boolean) {
        /** Première erreur rencontrée : celle que l'on montre. */
        val error = AtomicReference<String?>(null)
        val failures = AtomicInteger()

        fun fail(message: String) {
            error.compareAndSet(null, message)
            failures.incrementAndGet()
        }
    }

    private enum class Kind { DIR, FILE, LINK, OTHER }

    private class Item(val job: Int, val src: Path, val dst: File, val kind: Kind, val size: Long, val modified: Long)

    private class Cancelled : RuntimeException()

    fun run(
        sources: List<File>,
        destDir: File,
        move: Boolean,
        cancelRequest: () -> Boolean = { false },
        /** Faux dans les tests seulement : force la copie, comme entre deux volumes. */
        allowRename: Boolean = true,
        onProgress: (Progress) -> Unit = {}
    ): Outcome {
        // Une annulation vue reste acquise : le nettoyage qui la suit ne doit pas la défaire.
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val isCancelled: () -> Boolean = {
            if (!stopped.get() && cancelRequest()) stopped.set(true)
            stopped.get()
        }
        val failed = Collections.synchronizedList(mutableListOf<String>())
        var ok = 0
        if (!destDir.exists()) destDir.mkdirs()
        // Dit une fois, au lieu d'échouer sur chacun des dix mille fichiers.
        FileOperations.readOnlyReason(destDir)?.let { return Outcome(0, listOf(it), false, false, 0, 0, 0) }

        // 1. Ce qui se règle sans copie : absents, sans effet, interdits, renommés.
        val jobs = ArrayList<Job>()
        // Destinations déjà promises dans cette même opération (voir `uniqueTarget`).
        val planned = HashSet<String>()
        // Dossiers d'où rien ne peut être effacé, donc rien déplacé.
        val locked = HashMap<File?, String?>()
        val throttle = Throttle()
        for ((i, src) in sources.withIndex()) {
            // Quinze mille photos se renomment une par une : « Annuler » doit agir ici aussi.
            if (isCancelled()) break
            if (throttle.ready()) onProgress(
                Progress(if (move) Phase.RENAME else Phase.INVENTORY, src.name, 0, 0, i.toLong(), if (move) sources.size.toLong() else i.toLong())
            )
            if (!Files.exists(src.toPath(), LinkOption.NOFOLLOW_LINKS)) { failed += src.name; continue }
            val sameFolder = runCatching { src.parentFile?.canonicalFile == destDir.canonicalFile }.getOrDefault(false)
            if (move && sameFolder) {
                // Déplacer un élément dans son propre dossier n'a aucun effet :
                // sans ce garde-fou, l'anti-écrasement le renommerait en « nom (1) ».
                ok++
                continue
            }
            if (TreeDeleter.isRealDirectory(src) && isDescendant(src, destDir)) {
                failed += "${src.name} (destination à l'intérieur de la source)"
                continue
            }
            if (move) {
                val from = src.parentFile
                if (from !in locked) locked[from] = FileOperations.readOnlyReason(from)
                val why = locked[from]
                if (why != null) { failed += "$why. Pour garder ${src.name} ailleurs, copiez-le"; continue }
            }
            val target = FileOperations.uniqueTarget(destDir, src.name, planned)
            if (move && allowRename && !target.exists() && runCatching { src.renameTo(target) }.getOrDefault(false)) {
                ok++
                continue
            }
            planned += target.path.lowercase()
            jobs += Job(src, target, createdTarget = !target.exists())
        }
        if (jobs.isEmpty() || isCancelled()) {
            return Outcome(ok, failed.toList(), isCancelled(), false, 0, 0, 0)
        }

        // 2. Inventaire.
        val items = ConcurrentLinkedQueue<Item>()
        val found = AtomicLong()
        val unreadable = TreeScanner.walk(jobs.map { it.src }, isCancelled) { root, path, depth, attrs ->
            val job = jobs[root]
            val dst = if (depth == 0) job.target else File(job.target, job.src.toPath().relativize(path).toString())
            val kind = when {
                attrs.isSymbolicLink -> Kind.LINK
                attrs.isDirectory -> Kind.DIR
                attrs.isRegularFile -> Kind.FILE
                else -> Kind.OTHER
            }
            items.add(Item(root, path, dst, kind, if (kind == Kind.FILE) attrs.size() else 0L, attrs.lastModifiedTime().toMillis()))
            val n = found.incrementAndGet()
            if (throttle.ready()) onProgress(Progress(Phase.INVENTORY, "", 0, 0, 0, n))
        }
        if (isCancelled()) return Outcome(ok, failed.toList(), true, false, 0, 0, 0)
        // Un dossier qu'on n'a pas pu lister ne sera pas copié : l'élément est signalé en
        // échec, et son original n'est donc jamais effacé. Le reste est copié quand même.
        unreadable.forEachIndexed { i, n ->
            if (n > 0) jobs[i].fail("${jobs[i].src.name} : $n élément(s) illisible(s), original conservé")
        }

        val dirs = items.filter { it.kind == Kind.DIR }.sortedBy { it.dst.path.length }
        val files = items.filter { it.kind != Kind.DIR }.sortedBy { it.dst.path }
        val bytesTotal = files.sumOf { it.size }
        val filesTotal = files.size.toLong()

        val free = runCatching { destDir.usableSpace }.getOrDefault(Long.MAX_VALUE)
        // Sans place connue (0 : volume inaccessible), on tente quand même : l'écriture dira.
        if (free in 1 until bytesTotal + SPACE_MARGIN) {
            failed += "Place insuffisante : ${Formatters.size(bytesTotal)} à copier, ${Formatters.size(free)} libres"
            return Outcome(ok, failed.toList(), false, false, 0, filesTotal, 0)
        }

        // 3. Copie.
        val bytesDone = AtomicLong()
        val filesDone = AtomicLong()
        val knownDirs = ConcurrentHashMap.newKeySet<String>()
        val inProgress = ConcurrentHashMap.newKeySet<File>()
        // Ce que nous avons vraiment écrit, et sa taille : cela seul pourra être retiré.
        val written = ConcurrentHashMap<Path, Long>()
        val allFailures = AtomicInteger()
        val destinationLost = java.util.concurrent.atomic.AtomicBoolean(false)
        fun refuse(job: Job, message: String) {
            job.fail(message)
            if (allFailures.incrementAndGet() % CHECK_EVERY == 0 &&
                (!destDir.isDirectory || (free > 0 && destDir.usableSpace < 1L shl 20))
            ) destinationLost.set(true)
        }
        fun report(name: String, force: Boolean = false) {
            if (force || throttle.ready()) {
                onProgress(Progress(Phase.COPY, name, bytesDone.get(), bytesTotal, filesDone.get(), filesTotal))
            }
        }

        fun ensureDir(dir: File) {
            if (knownDirs.contains(dir.path)) return
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                throw IOException("dossier impossible à créer : ${dir.name}")
            }
            knownDirs.add(dir.path)
        }

        fun copyOne(item: Item, buffer: ByteArray) {
            val job = jobs[item.job]
            // Carte retirée ou pleine : inutile d'insister dix mille fois, mais chacun est compté.
            if (destinationLost.get()) { job.fail("${job.src.name} : le support d'arrivée est plein ou retiré"); return }
            try {
                item.dst.parentFile?.let { ensureDir(it) }
                when (item.kind) {
                    Kind.FILE -> {
                        // Un gros fichier porte un nom provisoire tant qu'il n'est pas complet : si
                        // Android ferme l'application au milieu, on ne prend pas la moitié d'un film
                        // pour le film entier.
                        val large = item.size >= PARTIAL_FROM
                        // Inutile de copier 4 Go pour découvrir à la fin que la place est prise.
                        if (large && item.dst.exists()) throw FileAlreadyExistsException(item.dst.path)
                        val writing = if (large) FileOperations.partialOf(item.dst) else item.dst
                        var created = false
                        var size = 0L
                        try {
                            FileInputStream(item.src.toFile()).use { input ->
                                // CREATE_NEW : un fichier arrivé entre-temps (autre application) n'est
                                // jamais écrasé.
                                FileChannel.open(
                                    writing.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
                                ).use { output ->
                                    created = true
                                    inProgress.add(writing)
                                    while (true) {
                                        if (isCancelled()) throw Cancelled()
                                        val n = input.read(buffer)
                                        if (n < 0) break
                                        val chunk = ByteBuffer.wrap(buffer, 0, n)
                                        while (chunk.hasRemaining()) output.write(chunk)
                                        size += n
                                        bytesDone.addAndGet(n.toLong())
                                        report(item.dst.name)
                                    }
                                    // Déplacement : l'original va être effacé. La copie doit être sur
                                    // le support, pas seulement en mémoire — une clé USB retirée dès le
                                    // message « déplacé » perdait les derniers fichiers.
                                    if (move) output.force(true)
                                }
                            }
                            // `File.setLastModified` refuse une date d'avant 1970 (vieille photo numérisée).
                            runCatching { Files.setLastModifiedTime(writing.toPath(), FileTime.fromMillis(item.modified)) }
                            // Sans option, `move` refuse d'écraser, contrairement à `renameTo`.
                            if (large) Files.move(writing.toPath(), item.dst.toPath())
                            written[item.dst.toPath()] = size
                        } catch (e: Throwable) {
                            // Seulement si c'est bien le nôtre.
                            if (created) writing.delete()
                            throw e
                        } finally {
                            inProgress.remove(writing)
                        }
                    }
                    Kind.LINK -> {
                        Files.createSymbolicLink(item.dst.toPath(), Files.readSymbolicLink(item.src))
                        written[item.dst.toPath()] = 0L
                    }
                    Kind.OTHER -> throw IOException("fichier spécial, non copié")
                    Kind.DIR -> Unit
                }
                filesDone.incrementAndGet()
                report(item.dst.name)
            } catch (e: Cancelled) {
                throw e
            } catch (e: FileAlreadyExistsException) {
                refuse(job, "${item.dst.name} : un fichier du même nom est déjà là")
            } catch (e: Exception) {
                val what = if (item.dst == job.target) "" else " : ${item.dst.name}"
                // « Operation not permitted » ne dit rien ; un nom refusé par le support, si. Celui du
                // dossier compte aussi : depuis Android 11 il se crée, mais rien ne peut y entrer.
                val refused = item.dst.path.removePrefix(destDir.path).split(File.separatorChar)
                    .firstOrNull { part -> part.any { it in FileOperations.FORBIDDEN } }
                val why = if (refused != null && !item.dst.exists())
                    "nom refusé par ce support (${FileOperations.FORBIDDEN.filter { it in refused }.toList().joinToString(" ")} interdit)" +
                        if (refused != item.dst.name) ", à changer dans « $refused »" else ""
                else e.message ?: e.javaClass.simpleName
                refuse(job, "${job.src.name}$what : $why")
            }
        }

        val pool = Executors.newFixedThreadPool(WRITERS) { r -> Thread(r, "copie").apply { isDaemon = true } }
        val next = AtomicInteger()
        try {
            val workers = (1..minOf(WRITERS, files.size.coerceAtLeast(1))).map {
                pool.submit(Runnable {
                    val buffer = ByteArray(BUFFER)
                    while (!isCancelled()) {
                        val i = next.getAndIncrement()
                        if (i >= files.size) break
                        copyOne(files[i], buffer)
                    }
                })
            }
            for (w in workers) {
                try {
                    w.get()
                } catch (e: ExecutionException) {
                    if (e.cause !is Cancelled) throw e.cause ?: e
                }
            }
        } finally {
            pool.shutdown()
        }
        inProgress.forEach { it.delete() }

        if (!isCancelled()) {
            // Les dossiers vides, et les racines elles-mêmes.
            for (d in dirs) {
                val job = jobs[d.job]
                if (destinationLost.get()) break
                try {
                    ensureDir(d.dst)
                } catch (e: IOException) {
                    job.fail("${job.src.name} : ${e.message}")
                }
            }
            report("", force = true)
        }

        if (isCancelled()) {
            // Déplacement annulé : on défait la copie, les originaux sont intacts. L'élément
            // n'existait pas au départ, mais un autre a pu y écrire depuis (appareil photo réglé sur
            // la carte, dépôt depuis le PC) : on ne retire que nos copies, telles que nous les avons
            // laissées, et un dossier ne s'efface que vide.
            val created = jobs.filter { move && it.createdTarget }.map { it.target }
            val left = if (created.isEmpty()) emptyList()
            else TreeDeleter.delete(created, accept = { p, a -> a.isDirectory || written[p]?.let { !a.isRegularFile || it == a.size() } == true })
                .remaining.map { it.name }
            return Outcome(ok, failed.toList(), true, false, filesDone.get(), filesTotal, bytesDone.get(), left)
        }

        // 4. Bilan, et effacement des originaux.
        val toDelete = ArrayList<Job>()
        for (job in jobs) {
            val err = job.error.get()
            if (err != null) {
                val others = job.failures.get() - 1
                failed += if (others > 0) "$err (et $others autre(s) élément(s) non copié(s))" else err
            }
            else if (move) toDelete += job
            else ok++
        }
        var cleanupCancelled = false
        if (toDelete.isNotEmpty()) {
            // Seul ce qui a été inventorié, et n'a pas bougé depuis, est effacé.
            val seen = HashMap<Path, Item>(items.size * 2)
            items.forEach { seen[it.src] = it }
            val copied: (Path, java.nio.file.attribute.BasicFileAttributes) -> Boolean = { p, a ->
                val known = seen[p]
                known != null && (known.kind != Kind.FILE ||
                    (a.size() == known.size && a.lastModifiedTime().toMillis() == known.modified))
            }
            val outcome = TreeDeleter.delete(toDelete.map { it.src }, isCancelled, copied) { name, done, total ->
                onProgress(Progress(Phase.CLEANUP, name, bytesTotal, bytesTotal, done.toLong(), total.toLong()))
            }
            cleanupCancelled = outcome.cancelled
            val left = outcome.remaining.map { it.path }.toSet()
            for (job in toDelete) {
                if (job.src.path in left) {
                    if (!outcome.cancelled) failed += "${job.src.name} : copié, mais l'original garde des éléments arrivés ou modifiés entre-temps, ou impossibles à effacer"
                } else ok++
            }
        }
        return Outcome(ok, failed.toList(), cleanupCancelled, cleanupCancelled, filesDone.get(), filesTotal, bytesDone.get())
    }

    private fun isDescendant(parent: File, child: File): Boolean = runCatching {
        val p = parent.canonicalPath
        val c = child.canonicalPath
        c == p || c.startsWith("$p${File.separator}")
    }.getOrDefault(false)

    /** Une mise à jour toutes les 50 ms au plus, quel que soit le nombre de fils. */
    private class Throttle {
        private val last = AtomicLong(0)
        fun ready(): Boolean {
            val now = System.nanoTime()
            val t = last.get()
            return now - t >= 50_000_000L && last.compareAndSet(t, now)
        }
    }
}
