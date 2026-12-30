package com.filemanager36.app.data

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.filemanager36.app.util.SafeName
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Accès aux lecteurs réseau LAN via SMB / CIFS (partages Windows, NAS, Samba…).
 *
 * La connexion se fait en deux temps :
 *  1. `connect()` ouvre une session authentifiée sur la machine (adresse IP + identifiants) ;
 *  2. `listShares()` demande au serveur la liste de ses dossiers partagés, puis
 *     `openShare()` en ouvre un pour la navigation.
 *
 * L'énumération passe par le service MS-SRVS (`NetrShareEnum`) sur le tube nommé `IPC$` :
 * c'est exactement ce que fait l'Explorateur Windows quand on saisit `\\192.168.1.20`.
 *
 * Toutes les méthodes sont bloquantes et doivent être appelées depuis Dispatchers.IO.
 */
class SmbRepository {

    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var diskShare: DiskShare? = null

    /**
     * Numéro de la dernière tentative de connexion. Une tentative abandonnée finit par échouer,
     * douze secondes plus tard : elle ne doit pas fermer la session ouverte entre-temps ailleurs.
     */
    private val attempts = AtomicInteger()
    /** De même pour les partages : voir [openShare]. */
    private var openings = 0

    /** Session ouverte sur la machine, avec ou sans partage sélectionné. */
    val isSessionOpen: Boolean get() = session != null && connection?.isConnected == true

    /** Un partage est ouvert : la navigation dans les fichiers est possible. */
    val isConnected: Boolean get() = diskShare?.isConnected == true

    private fun buildConfig(): SmbConfig {
        val builder = SmbConfig.builder()
            .withTimeout(20, TimeUnit.SECONDS)
            .withSoTimeout(45, TimeUnit.SECONDS)
            .withMultiProtocolNegotiate(true)
        // Le délai d'établissement TCP de smbj est de 5 s par défaut : trop court sur un
        // Wi-Fi encombré ou quand la machine sort de veille.
        runCatching {
            builder.withSocketFactory(
                com.hierynomus.protocol.commons.socket.ProxySocketFactory(CONNECT_TIMEOUT_MS)
            )
        }
        // BouncyCastle fournit AES-CMAC / AES-GCM nécessaires à SMB 3.x sur Android.
        runCatching {
            val provider = Class.forName("com.hierynomus.security.bc.BCSecurityProvider")
                .getDeclaredConstructor().newInstance() as com.hierynomus.security.SecurityProvider
            builder.withSecurityProvider(provider)
        }
        return builder.build()
    }

    /** Ouvre une session sur la machine : aucun partage n'est encore sélectionné. */
    fun connect(server: SmbServer): Result<Unit> = runCatching {
        disconnect()
        val mine = attempts.incrementAndGet()
        val c = SMBClient(buildConfig())
        try {
            val conn = c.connect(server.host, server.port)
            val auth = if (server.username.isBlank()) {
                AuthenticationContext.anonymous()
            } else {
                AuthenticationContext(
                    server.username,
                    server.password.toCharArray(),
                    server.domain.ifBlank { null }
                )
            }
            val sess = conn.authenticate(auth)
            synchronized(this) {
                check(mine == attempts.get()) { "Connexion abandonnée" }
                client = c; connection = conn; session = sess
            }
        } catch (e: Throwable) {
            // La sienne, jamais celle d'une autre tentative.
            runCatching { c.close() }
            throw e
        }
    }

    /**
     * Dossiers partagés publiés par la machine.
     *
     * Les partages d'impression et le tube IPC$ sont écartés ; les partages
     * administratifs (C$, ADMIN$…) sont conservés mais signalés comme tels.
     */
    fun listShares(): Result<List<SmbShare>> = runCatching {
        val sess = session ?: error("Session non ouverte")
        val transport = SMBTransportFactories.SRVSVC.getTransport(sess)
        val service = ServerService(transport)
        service.shares1
            .asSequence()
            .mapNotNull { info ->
                // Les chaînes NDR sont terminées par un caractère nul : le laisser
                // dans le nom ferait échouer l'ouverture en STATUS_BAD_NETWORK_NAME.
                val name = info.netName?.trim { it <= ' ' || it == '\u0000' }
                    ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                // Les 2 bits de poids fort portent les indicateurs (temporaire / spécial) ;
                // le type réel tient dans les bits de poids faible.
                val type = info.type and 0x0F
                if (type != STYPE_DISKTREE) return@mapNotNull null
                SmbShare(
                    name = name,
                    comment = info.remark.orEmpty(),
                    isAdmin = name.endsWith("$")
                )
            }
            .sortedWith(compareBy({ it.isAdmin }, { it.name.lowercase() }))
            .toList()
    }

    /** Ouvre un partage pour naviguer dedans. */
    fun openShare(name: String): Result<Unit> = runCatching {
        val sess = session ?: error("Session non ouverte")
        val mine = closeShare()
        val clean = name.trim { it <= ' ' || it == '\u0000' }.trim('\\', '/')
        val found = sess.connectShare(clean)
        // Abandonnée sur une machine lente, puis arrivée après coup : elle prenait la place du
        // partage ouvert entre-temps, ou le fermait.
        val kept = found is DiskShare && synchronized(this) {
            (mine == openings).also { if (it) diskShare = found }
        }
        if (!kept) {
            runCatching { found.close() }
            error(if (found is DiskShare) "Ouverture abandonnée" else "« $clean » n'est pas un partage de fichiers")
        }
    }

    /** @return le numéro de l'ouverture qui peut suivre : voir [openShare]. */
    fun closeShare(): Int {
        // Oublié avant d'être fermé : la fermeture est un échange réseau, pendant lequel un autre
        // partage peut s'ouvrir.
        val (old, next) = synchronized(this) { (diskShare to ++openings).also { diskShare = null } }
        runCatching { old?.close() }
        return next
    }

    fun disconnect() {
        closeShare()
        val (s, conn, c) = synchronized(this) {
            attempts.incrementAndGet()
            Triple(session, connection, client).also { session = null; connection = null; client = null }
        }
        runCatching { s?.close() }
        runCatching { conn?.close() }
        runCatching { c?.close() }
    }

    private fun norm(path: String): String =
        path.trim().trim('/', '\\').replace('/', '\\')

    fun list(path: String, showHidden: Boolean, sortField: SortField, ascending: Boolean): List<RemoteItem> {
        val share = diskShare ?: error("Aucun partage ouvert")
        val items = share.list(norm(path))
            .asSequence()
            .filter { it.fileName != "." && it.fileName != ".." }
            .map { info ->
                val attrs = info.fileAttributes
                RemoteItem(
                    name = info.fileName,
                    isDirectory = (attrs and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L,
                    size = info.endOfFile,
                    lastModified = runCatching { info.lastWriteTime.toEpochMillis() }.getOrDefault(0L)
                )
            }
            .filter { showHidden || !it.name.startsWith(".") }
            .toMutableList()

        val cmp = when (sortField) {
            SortField.NAME -> compareBy<RemoteItem> { it.name.lowercase() }
            SortField.SIZE -> compareBy<RemoteItem> { it.size }
            SortField.DATE -> compareBy<RemoteItem> { it.lastModified }
        }
        val comparator = compareByDescending<RemoteItem> { it.isDirectory }
            .then(if (ascending) cmp else cmp.reversed())
        items.sortWith(comparator)
        return items
    }

    private fun join(dir: String, name: String) = if (dir.isBlank()) name else "$dir\\$name"

    /**
     * Récupère un fichier ou un dossier entier depuis le serveur, sous un nom libre : rien de ce
     * qui est déjà sur le téléphone n'est remplacé.
     *
     * Les noms renvoyés par la machine distante sont **assainis avant d'être écrits sur
     * le disque** : `File(dossier, nom)` interprète les séparateurs, et un serveur
     * hostile — ou simplement une entrée corrompue — répondant `..` ou `../../fichier`
     * faisait écrire hors du dossier choisi par l'utilisateur. La profondeur est bornée
     * pour la même raison qu'ailleurs dans le projet : un partage qui se contient
     * lui-même produirait une descente infinie.
     *
     * Un fichier refusé n'arrête pas les autres : le résultat dit combien il en manque.
     */
    fun downloadRecursive(
        remotePath: String,
        isDirectory: Boolean,
        targetDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): Result<Unit> = runCatching {
        val share = diskShare ?: error("Aucun partage ouvert")
        val problems = mutableListOf<String>()
        fetch(share, norm(remotePath), isDirectory, targetDir, 0, problems, isCancelled, onProgress)
        FileOperations.throwIfMissing(problems)
    }

    private fun fetch(
        share: DiskShare,
        path: String,
        isDirectory: Boolean,
        targetDir: File,
        depth: Int,
        problems: MutableList<String>,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ) {
        if (isCancelled()) throw FileOperations.TransferCancelled()
        if (depth > MAX_REMOTE_DEPTH) throw IOException("arborescence distante trop profonde")
        val leaf = FileOperations.storableName(targetDir, SafeName.orDefault(path.substringAfterLast('\\'), "sans-nom"))
        val target = FileOperations.uniqueTarget(targetDir, leaf)
        if (!isDirectory) {
            onProgress(leaf)
            download(share, path, target, isCancelled)
            return
        }
        if (!target.mkdirs()) throw IOException("dossier impossible à créer : $leaf")
        for (info in share.list(path)) {
            if (info.fileName == "." || info.fileName == "..") continue
            val isDir = (info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            try {
                fetch(share, join(path, info.fileName), isDir, target, depth + 1, problems, isCancelled, onProgress)
            } catch (e: FileOperations.TransferCancelled) {
                throw e
            } catch (e: Exception) {
                // Connexion perdue : chaque fichier restant attendrait son délai, pour rien.
                if (!share.isConnected) throw e
                problems += "${info.fileName} (${e.message})"
            }
        }
    }

    private fun download(share: DiskShare, path: String, target: File, isCancelled: () -> Boolean) {
        share.openFile(
            path,
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null
        ).use { remote ->
            val info = runCatching { remote.fileInformation }.getOrNull()
            val written = FileOperations.writeWhole(target) { out ->
                val copied = remote.inputStream.use { FileOperations.pump(it, out, isCancelled) }
                if (copied < (info?.standardInformation?.endOfFile ?: 0L)) throw IOException("transfert incomplet")
            }
            val date = runCatching { info?.basicInformation?.lastWriteTime?.toEpochMillis() }.getOrNull() ?: 0L
            if (date > 0) written.setLastModified(date)
        }
    }

    /**
     * Envoie un fichier ou un dossier entier, sous un nom libre : « photo.jpg » déjà présent sur
     * le serveur n'est pas remplacé, l'envoi s'appelle « photo (1).jpg ».
     */
    fun uploadRecursive(
        local: File,
        remoteDir: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): Result<Unit> = runCatching {
        val share = diskShare ?: error("Aucun partage ouvert")
        val dir = norm(remoteDir)
        val name = freeName(local.name) { n -> join(dir, n).let { share.fileExists(it) || share.folderExists(it) } }
        val problems = mutableListOf<String>()
        send(share, local, dir, name, problems, isCancelled, onProgress)
        FileOperations.throwIfMissing(problems)
    }

    /** Sous la racine, les dossiers viennent d'être créés : aucun nom n'y est pris. */
    private fun send(
        share: DiskShare,
        local: File,
        dir: String,
        name: String,
        problems: MutableList<String>,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ) {
        if (isCancelled()) throw FileOperations.TransferCancelled()
        if (!local.isDirectory) {
            onProgress(local.name)
            upload(share, local, dir, name, isCancelled)
            return
        }
        val newDir = join(dir, name)
        share.mkdir(newDir)
        val children = local.listFiles() ?: throw IOException("dossier illisible : ${local.name}")
        for (child in children) {
            try {
                send(share, child, newDir, child.name, problems, isCancelled, onProgress)
            } catch (e: FileOperations.TransferCancelled) {
                throw e
            } catch (e: Exception) {
                if (!share.isConnected) throw e
                problems += "${child.name} (${e.message})"
            }
        }
    }

    private fun upload(share: DiskShare, local: File, dir: String, name: String, isCancelled: () -> Boolean) {
        // Nom provisoire jusqu'au dernier octet : coupé en route, le fichier ne passe pas pour
        // complet sur le serveur.
        val part = if (name.length <= 240) "$name.incomplet" else "${Integer.toHexString(name.hashCode())}.incomplet"
        share.openFile(
            join(dir, part),
            EnumSet.of(AccessMask.GENERIC_WRITE, AccessMask.DELETE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OVERWRITE_IF,
            null
        ).use { remote ->
            var complete = false
            try {
                remote.outputStream.use { out ->
                    FileInputStream(local).use { FileOperations.pump(it, out, isCancelled) }
                }
                runCatching {
                    val keep = FileBasicInformation.DONT_SET
                    remote.setFileInformation(
                        FileBasicInformation(keep, keep, FileTime.ofEpochMillis(local.lastModified()), keep, 0)
                    )
                }
                // Sans second argument, `rename` refuse d'écraser.
                remote.rename(join(dir, name))
                complete = true
            } finally {
                if (!complete) runCatching { remote.deleteOnClose() }
            }
        }
    }

    fun mkdir(remotePath: String): Result<Unit> = runCatching {
        val share = diskShare ?: error("Aucun partage ouvert")
        val p = norm(remotePath)
        if (!share.folderExists(p)) share.mkdir(p)
    }

    fun delete(remotePath: String, isDirectory: Boolean): Result<Unit> = runCatching {
        val share = diskShare ?: error("Aucun partage ouvert")
        val p = norm(remotePath)
        if (isDirectory) share.rmdir(p, true) else share.rm(p)
    }

    fun rename(remotePath: String, newName: String, isDirectory: Boolean): Result<Unit> = runCatching {
        val share = diskShare ?: error("Aucun partage ouvert")
        val p = norm(remotePath)
        val parent = p.substringBeforeLast('\\', "")
        val target = if (parent.isBlank()) newName else "$parent\\$newName"
        if (isDirectory) {
            share.openDirectory(
                p,
                EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            ).use { it.rename(target) }
        } else {
            share.openFile(
                p,
                EnumSet.of(AccessMask.DELETE, AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null
            ).use { it.rename(target) }
        }
    }

    internal companion object {
        /** « photo.jpg » → « photo (1).jpg », jusqu'à un nom que [taken] ne connaît pas. */
        fun freeName(name: String, taken: (String) -> Boolean): String {
            val base = name.substringBeforeLast('.', name)
            val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            return generateSequence(0) { it + 1 }
                .map { if (it == 0) name else "$base ($it)$ext" }
                .first { !taken(it) }
        }

        /** MS-SRVS : partage de fichiers ordinaire (les autres sont imprimante, IPC…). */
        const val STYPE_DISKTREE = 0x00

        /** Établissement de la connexion TCP, en millisecondes. */
        const val CONNECT_TIMEOUT_MS = 12_000

        /** Descente maximale dans l'arborescence distante lors d'un téléchargement. */
        const val MAX_REMOTE_DEPTH = 24
    }
}
