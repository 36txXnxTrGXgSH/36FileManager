package com.filemanager36.app.data

import android.os.Build
import android.system.Os
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Empêche Android 8 de vider le coffre en croyant vider le cache.
 *
 * Android 8.0 et 8.1 reconnaissent les dossiers `cache` et `code_cache` d'une application à leur
 * numéro d'emplacement (inode), noté sur le dossier de l'application. « Effacer les données »
 * supprime ces dossiers sans effacer le numéro noté. Un dossier créé ensuite peut le recevoir, et
 * c'est parfois `files`, qui contient le coffre : la mise à jour suivante de l'application le vide.
 * Constaté le 28/12/2026 ; Android 9 et plus effacent le numéro avec les données.
 *
 * Sans numéro noté, Android revient au nom du dossier, toujours juste.
 */
object CacheMarkers {

    /** Dossiers dont Android note le numéro. */
    private val CLEARED = listOf("cache", "code_cache")

    fun attribute(name: String) = "user.inode_$name"

    /**
     * Oublie les numéros qui ne désignent plus le bon dossier. À appeler à chaque démarrage :
     * « Effacer les données » ferme l'application, un numéro périmé est donc vu avant de servir.
     */
    fun dropStale(dataDir: File) {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.O_MR1) return
        for (name in CLEARED) runCatching {
            val noted = number(Os.getxattr(dataDir.path, attribute(name)))
            val actual = runCatching { Os.stat(File(dataDir, name).path).st_ino }.getOrNull()
            if (noted != actual) Os.removexattr(dataDir.path, attribute(name))
        }
    }

    /** Android l'écrit sur 8 octets, ou 4 quand il est en 32 bits. */
    private fun number(raw: ByteArray): Long {
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.nativeOrder())
        return if (raw.size >= Long.SIZE_BYTES) buffer.long else buffer.int.toLong() and 0xFFFFFFFFL
    }
}
