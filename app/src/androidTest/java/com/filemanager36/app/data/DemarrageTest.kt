package com.filemanager36.app.data

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.ui.FmViewModel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * L'application s'ouvre à chaque fois.
 *
 * Le bloc `init` de FmViewModel lance des calculs (`refreshFavoriteStats`, `refreshDownloads`)
 * dont le résultat va dans des propriétés déclarées plus bas, donc pas encore construites. Si le
 * calcul finit avant que la coroutine ait été suspendue, l'affectation se fait dans le
 * constructeur : NullPointerException, l'application se ferme au lancement, au hasard.
 */
@RunWith(AndroidJUnit4::class)
class DemarrageTest {
    @Test fun ouvrir_mille_fois() {
        val instr = InstrumentationRegistry.getInstrumentation()
        val app = instr.targetContext.applicationContext as Application
        val pannes = mutableListOf<String>()
        repeat(1000) {
            instr.runOnMainSync {
                try { FmViewModel(app) } catch (e: Throwable) {
                    pannes += e.stackTrace.first { it.className.contains("filemanager36") }.methodName
                }
            }
        }
        assertEquals("ouvertures ratées sur 1000 : ${pannes.groupingBy { it }.eachCount()}", 0, pannes.size)
    }
}
