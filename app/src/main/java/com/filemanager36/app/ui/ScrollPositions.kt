package com.filemanager36.app.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember

/**
 * Position de chaque liste, retenue quand elle quitte l'écran : revenir d'un sous-dossier ou d'un
 * résultat de recherche ramène où l'on était. Deux nombres par liste, et non l'état de Compose,
 * qui retiendrait l'écran entier.
 *
 * La clé d'une liste comprend son tri : le changer repart du haut, au lieu de suivre le premier
 * élément visible jusqu'à sa nouvelle place.
 */
class ScrollPositions {
    private val saved = HashMap<String, Pair<Int, Int>>()

    operator fun get(key: String): Pair<Int, Int> = saved[key] ?: (0 to 0)
    operator fun set(key: String, position: Pair<Int, Int>) { saved[key] = position }

    /** Liste ouverte de nouveau, et non retrouvée par Retour : elle repart du haut. */
    fun forget(prefix: String) { saved.keys.removeAll { it.startsWith(prefix) } }
}

@Composable
fun rememberListState(positions: ScrollPositions, key: String): LazyListState {
    val state = remember(key) { positions[key].let { (index, offset) -> LazyListState(index, offset) } }
    DisposableEffect(state) {
        onDispose { positions[key] = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
    }
    return state
}

@Composable
fun rememberGridState(positions: ScrollPositions, key: String): LazyGridState {
    val state = remember(key) { positions[key].let { (index, offset) -> LazyGridState(index, offset) } }
    DisposableEffect(state) {
        onDispose { positions[key] = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
    }
    return state
}
