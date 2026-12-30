package com.filemanager36.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Verrou partagé autour de pdfium : avant l'API 28, AOSP ne sérialise pas les appels
 * natifs de PdfRenderer, et deux rendus simultanés font planter le processus.
 */
object PdfLock { val lock = Any() }

/**
 * Génération des mini-aperçus affichés à côté du nom des fichiers :
 * images, vidéos, PDF, pochettes audio et icônes d'APK.
 * Résultats mis en cache mémoire (LRU) pour un défilement fluide.
 */
object Thumbnails {

    private const val TARGET = 128

    /** Taille maximale de la liste des échecs. */
    private const val MAX_FAILED = 4096

    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * Fichiers dont la vignette a déjà échoué, pour ne pas retenter à chaque défilement.
     *
     * Ensemble **borné** : un `HashSet` ordinaire n'était jamais purgé, et parcourir un
     * dossier de dizaines de milliers d'images illisibles le faisait grossir pour toute
     * la durée de vie du processus. `LinkedHashSet` en mode accès + éviction de la plus
     * ancienne entrée : le comportement d'un cache LRU, comme celui des vignettes.
     */
    private val failed = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(
            object : LinkedHashMap<String, Boolean>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>) =
                    size > MAX_FAILED
            }
        )
    )

    private fun key(file: File) = "${file.absolutePath}|${file.lastModified()}|${file.length()}"

    /** Dernière clé connue de chaque fichier : retrouver sa vignette sans toucher au disque. */
    private val keys = LruCache<String, String>(4096)

    /** Vignette déjà faite, ou rien. Sans accès au disque : appelable pendant l'affichage. */
    fun peek(file: File): Bitmap? = keys.get(file.path)?.let { cache.get(it) }

    /** Quatre décodages au plus : parcourir 200 vidéos d'un geste prenait tous les fils d'accès au disque. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val decoders = Dispatchers.IO.limitedParallelism(4)

    suspend fun load(context: Context, file: File, kind: FileKind): Bitmap? = withContext(decoders) {
        if (!file.isFile) return@withContext null
        val k = key(file).also { keys.put(file.path, it) }
        cache.get(k)?.let { return@withContext it }
        if (failed.contains(k)) return@withContext null
        val bmp = runCatching {
            when (kind) {
                FileKind.IMAGE -> decodeImage(file)
                FileKind.VIDEO -> decodeVideo(file)
                FileKind.AUDIO -> decodeAudioArt(file)
                FileKind.PDF -> decodePdf(file)
                FileKind.APK -> decodeApkIcon(context, file)
                else -> null
            }
        }.getOrNull()
        if (bmp == null) failed.add(k) else cache.put(k, bmp)
        bmp
    }

    /** Image d'une vidéo ou pochette d'un morceau pour la visionneuse, plus fine qu'une vignette. */
    suspend fun preview(file: File, kind: FileKind): Bitmap? = withContext(decoders) {
        when (kind) {
            FileKind.VIDEO -> decodeVideo(file, 512)
            FileKind.AUDIO -> decodeAudioArt(file, 512)
            else -> null
        }
    }

    private fun decodeImage(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)?.let { upright(file, square(it)) }
    }

    /** Formats où l'appareil photo note l'orientation à côté de l'image. */
    private val ORIENTED = setOf("jpg", "jpeg", "heic", "heif", "webp")

    /** `BitmapFactory` ignore cette note : une photo prise debout s'affichait couchée. */
    fun upright(file: File, bmp: Bitmap): Bitmap {
        if (file.extension.lowercase() !in ORIENTED) return bmp
        val orientation = runCatching {
            ExifInterface(file.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            else -> return bmp
        }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    private fun sampleSize(w: Int, h: Int): Int {
        var sample = 1
        var width = w
        var height = h
        while (width / 2 >= TARGET && height / 2 >= TARGET) {
            width /= 2; height /= 2; sample *= 2
        }
        return sample
    }

    private fun decodeVideo(file: File, side: Int = TARGET): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            // Réduite dès la lecture quand Android le permet : une image 4K entière pèse 33 Mo.
            val frame = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1)
                mmr.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 2 * side, 2 * side)
            else mmr.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC))
                ?: mmr.frameAtTime
            frame?.let { square(it, side) }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun decodeAudioArt(file: File, side: Int = TARGET): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val art = mmr.embeddedPicture ?: return null
            BitmapFactory.decodeByteArray(art, 0, art.size)?.let { square(it, side) }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun decodePdf(file: File): Bitmap? = synchronized(PdfLock.lock) {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        return try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            if (renderer.pageCount == 0) return null
            renderer.openPage(0).use { page ->
                val ratio = page.height.toFloat() / page.width.toFloat()
                val w = TARGET
                val h = (TARGET * ratio).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                square(bmp)
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { renderer?.close() }
            runCatching { pfd?.close() }
        }
    }

    private fun decodeApkIcon(context: Context, file: File): Bitmap? {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(file.absolutePath, 0) ?: return null
        info.applicationInfo?.let {
            it.sourceDir = file.absolutePath
            it.publicSourceDir = file.absolutePath
            return drawableToBitmap(it.loadIcon(pm))
        }
        return null
    }

    // Le recadrage carré reste ici : c'est ce qui distingue une vignette de liste d'une
    // simple conversion d'icône.
    private fun drawableToBitmap(d: Drawable): Bitmap =
        if (d is BitmapDrawable && d.bitmap != null) square(d.bitmap)
        else Drawables.toBitmap(d, TARGET)

    /** Recadre au centre en carré pour un rendu homogène dans la liste. */
    private fun square(src: Bitmap, max: Int = TARGET): Bitmap {
        val side = minOf(src.width, src.height)
        if (side <= 0) return src
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val cropped = runCatching { Bitmap.createBitmap(src, x, y, side, side) }.getOrDefault(src)
        return if (cropped.width > max) {
            Bitmap.createScaledBitmap(cropped, max, max, true)
        } else cropped
    }

    /**
     * Décodage plein écran pour la visionneuse, borné en surface : une photo de 108 mégapixels
     * décodée telle quelle dépasserait la mémoire allouée. Borner le côté rendait illisible une
     * capture d'écran défilante, réduite à 135 pixels de large pour tenir en hauteur.
     * Non mis en cache, contrairement aux vignettes.
     */
    fun loadFull(
        file: File,
        // Android 8 n'affiche pas une image plus grande que la texture maximale de la puce graphique.
        maxSide: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) 8192 else 4096,
        maxPixels: Long = 8_000_000
    ): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // Condition sur la taille obtenue, et non sur la moitié suivante : sinon on
        // acceptait jusqu'au double du côté demandé, soit quatre fois la mémoire.
        var sample = 1
        while (bounds.outWidth / sample > maxSide || bounds.outHeight / sample > maxSide ||
            (bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > maxPixels
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeFile(file.absolutePath, opts)?.let { upright(file, it) }
    }.getOrNull()

    fun clear() {
        cache.evictAll()
        failed.clear()
    }
}
