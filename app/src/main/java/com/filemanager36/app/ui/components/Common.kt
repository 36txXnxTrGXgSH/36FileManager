package com.filemanager36.app.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.filemanager36.app.data.FileItem
import com.filemanager36.app.data.OpProgress
import com.filemanager36.app.data.SortField
import com.filemanager36.app.ui.FmViewModel
import com.filemanager36.app.util.FileKinds
import com.filemanager36.app.util.Formatters
import com.filemanager36.app.util.Thumbnails
import java.io.File

/** Vignette d'aperçu (image, vidéo, PDF, pochette audio, icône d'APK) ou icône de type. */
@Composable
fun FilePreviewIcon(
    file: File,
    isDirectory: Boolean,
    enableThumbnails: Boolean,
    size: Dp = 42.dp,
    /** Date connue du fichier : modifié, sa vignette se refait. */
    stamp: Long = 0L
) {
    val context = LocalContext.current
    val kind = remember(file.path, isDirectory) { FileKinds.of(file.name, isDirectory) }
    // Rien ici ne touche au disque : une clé USB en veille arrêtait le défilement à chaque ligne.
    var bitmap by remember(file.path) { mutableStateOf<Bitmap?>(Thumbnails.peek(file)) }

    LaunchedEffect(file.path, enableThumbnails, stamp) {
        if (!enableThumbnails) bitmap = null
        else if (FileKinds.previewable(kind)) Thumbnails.load(context, file, kind)?.let { bitmap = it }
    }

    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (bitmap == null) FileKinds.color(kind).copy(alpha = 0.15f) else Color.Transparent
            ),
        contentAlignment = Alignment.Center
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = FileKinds.icon(kind),
                contentDescription = null,
                tint = FileKinds.color(kind),
                modifier = Modifier.size(size * 0.58f)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileRow(
    item: FileItem,
    selected: Boolean,
    isFavorite: Boolean,
    showThumbnails: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    // Placé AVANT `trailing` : un paramètre ajouté après une lambda finale détournerait
    // la lambda des appelants existants vers ce nouveau paramètre (voir le dossier de
    // projet, « Pièges », section Compilation).
    detail: String? = null,
    trailing: @Composable (() -> Unit)? = null
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .checkedRow(selected)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box {
                FilePreviewIcon(item.file, item.isDirectory, showThumbnails, stamp = item.lastModified)
                if (selected) {
                    CheckedMark(Modifier.align(Alignment.BottomEnd))
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isFavorite) {
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            Icons.Filled.Star,
                            contentDescription = "Favori",
                            tint = starColor(),
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                Text(
                    text = buildString {
                        append(Formatters.dateShort(item.lastModified))
                        append(" · ")
                        append(
                            if (item.isDirectory) {
                                if (item.childCount >= 0) "${item.childCount} élément(s)" else "dossier"
                            } else Formatters.size(item.size)
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                if (detail != null) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            trailing?.invoke()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileGridCell(
    item: FileItem,
    selected: Boolean,
    isFavorite: Boolean,
    showThumbnails: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .checkedRow(selected)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        colors = androidx.compose.material3.CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        )
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box {
                FilePreviewIcon(item.file, item.isDirectory, showThumbnails, size = 64.dp, stamp = item.lastModified)
                if (isFavorite) {
                    Icon(
                        Icons.Filled.Star, "Favori", tint = starColor(),
                        modifier = Modifier.align(Alignment.TopEnd).size(14.dp)
                    )
                }
                // Le fond seul changeait, à peine : on supprimait sans être sûr de ce qui était coché.
                if (selected) CheckedMark(Modifier.align(Alignment.BottomEnd))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                item.name,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            Text(
                if (!item.isDirectory) Formatters.size(item.size) else if (item.childCount >= 0) "${item.childCount} élt." else "dossier",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Dit « coché » aux lecteurs d'écran ; rien pour les autres lignes, qu'il faudrait sinon toutes annoncer. */
fun Modifier.checkedRow(checked: Boolean): Modifier = if (checked) semantics { selected = true } else this

@Composable
fun CheckedMark(modifier: Modifier = Modifier) = Icon(
    Icons.Filled.CheckCircle, null,
    tint = MaterialTheme.colorScheme.primary,
    modifier = modifier.size(20.dp).background(MaterialTheme.colorScheme.surface, CircleShape)
)

/** En thème clair, le jaune ne se détachait ni du fond, ni de l'étoile éteinte. */
@Composable
fun starColor(onDark: Boolean = isSystemInDarkTheme()) = if (onDark) Color(0xFFF5B301) else Color(0xFF9A6700)

/** Étoile pleine ou vide, nommée d'après ce que l'appui va faire. */
@Composable
fun FavoriteIcon(
    favorite: Boolean,
    size: Dp = 20.dp,
    onDark: Boolean = isSystemInDarkTheme(),
    off: Color = MaterialTheme.colorScheme.onSurfaceVariant
) = Icon(
    if (favorite) Icons.Filled.Star else Icons.Filled.StarBorder,
    if (favorite) "Retirer des favoris" else "Ajouter aux favoris",
    tint = if (favorite) starColor(onDark) else off,
    modifier = Modifier.size(size)
)

/** Critères de tri ; celui en cours se voit, et se dit. */
@Composable
fun SortMenuItems(vm: FmViewModel, close: () -> Unit) {
    SortField.entries.forEach { field ->
        val current = vm.sortField == field
        DropdownMenuItem(
            text = { Text(field.label) },
            leadingIcon = {
                if (current) Icon(Icons.Filled.Check, "Tri actuel") else Spacer(Modifier.size(24.dp))
            },
            trailingIcon = {
                if (current) Icon(
                    if (vm.sortAscending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                    if (vm.sortAscending) "croissant" else "décroissant",
                    Modifier.size(18.dp)
                )
            },
            onClick = { vm.setSort(field); close() }
        )
    }
}

/** Barre à deux lignes, ou à champ de saisie : au-delà d'une police à 130 %, elle grandit avec le texte au lieu de le couper. */
@Composable
fun titleBarHeight(): Dp = maxOf(64.dp, with(LocalDensity.current) { 28.sp.toDp() + 16.sp.toDp() } * 1.25f)

/** Amène la fin du chemin à l'écran : dans un dossier profond, on ne voyait que le début. */
@Composable
fun rememberPathScroll(): ScrollState {
    val scroll = rememberScrollState()
    LaunchedEffect(scroll.maxValue) { if (scroll.maxValue != Int.MAX_VALUE) scroll.scrollTo(scroll.maxValue) }
    return scroll
}

@Composable
fun SectionTitle(text: String, action: (@Composable () -> Unit)? = null) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // Le bouton prend sa place d'abord, le titre passe à la ligne : en grande police,
            // « Connecter » n'avait plus un seul pixel de large.
            modifier = Modifier.weight(1f).semantics { heading() }
        )
        action?.invoke()
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, subtitle: String = "") {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            icon, null,
            modifier = Modifier.size(64.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        )
        Spacer(Modifier.height(12.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (subtitle.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

@Composable
fun ProgressOverlay(progress: OpProgress, onCancel: (() -> Unit)? = null) {
    // Une vraie fenêtre : ni « Retour », ni un lecteur d'écran, ni un clavier n'atteignent la liste
    // derrière, où l'on pouvait lancer une seconde opération sur les mêmes fichiers.
    Dialog(
        onDismissRequest = { },
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)
    ) {
        Card {
            Column(
                modifier = Modifier.padding(22.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(progress.title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                if (progress.indeterminate) {
                    CircularProgressIndicator()
                } else {
                    val animated by animateFloatAsState(progress.fraction, label = "progress")
                    LinearProgressIndicator(
                        progress = { animated },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (progress.inBytes)
                            "${Formatters.size(progress.bytesDone)} / ${Formatters.size(progress.bytesTotal)} · " +
                                "${(progress.fraction * 100).toInt()} %"
                        else "${Formatters.count(progress.done)} / ${Formatters.count(progress.total)}",
                        style = MaterialTheme.typography.labelMedium
                    )
                    // « 42 Mo/s · 1 234 fichiers restants · ~3 min »
                    val pace = buildList {
                        if (progress.speed > 0) add("${Formatters.size(progress.speed)}/s")
                        if (progress.filesTotal > 0) {
                            val left = (progress.filesTotal - progress.filesDone).coerceAtLeast(0)
                            add("${Formatters.count(left)} fichier${if (left > 1) "s" else ""} restant${if (left > 1) "s" else ""}")
                        }
                        if (progress.etaSeconds >= 0) add(Formatters.remaining(progress.etaSeconds))
                    }
                    if (pace.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            pace.joinToString(" · "),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                if (progress.currentName.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        progress.currentName,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (onCancel != null) {
                    Spacer(Modifier.height(10.dp))
                    androidx.compose.material3.TextButton(onClick = onCancel) { Text("Annuler") }
                }
            }
        }
    }
}

/** Nombre d'éléments cochés, au bout du champ d'un filtre : en toutes lettres, il n'y restait plus la place d'écrire. */
@Composable
fun CheckedCount(n: Int) {
    Text("✓ $n", Modifier.semantics { contentDescription = "$n coché(s)" }, maxLines = 1)
}
