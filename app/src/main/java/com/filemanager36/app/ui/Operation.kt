package com.filemanager36.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.filemanager36.app.data.OpProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * L'opération en cours vit aussi longtemps que l'application, pas que son écran.
 *
 * Portée par le ViewModel, elle était oubliée dès que l'écran se fermait (bouton Retour,
 * application balayée) : la copie continuait, mais la fenêtre rouverte ne montrait ni barre ni
 * « Annuler », acceptait une deuxième opération sur les mêmes fichiers — dont la fin arrêtait
 * le service de la première —, et le bilan ne s'affichait jamais.
 */
internal object Operation {

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var job: Job? = null

    /** Empêche deux opérations lourdes de muter les mêmes fichiers simultanément. */
    var running by mutableStateOf(false)

    var progress by mutableStateOf<OpProgress?>(null)

    /** Bandeau du bas. Ici, pour que le bilan d'une copie s'affiche aussi dans l'écran rouvert après elle. */
    var message by mutableStateOf<String?>(null)

    /** Annulation demandée par le bouton « Annuler » (écran ou notification). */
    @Volatile var cancelRequested = false

    fun cancel() {
        cancelRequested = true
        progress = progress?.copy(title = "Annulation…", cancellable = false)
    }
}
