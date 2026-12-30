package com.filemanager36.app.audit

import com.filemanager36.app.data.FileItem
import com.filemanager36.app.ui.ScrollPositions
import com.filemanager36.app.ui.components.describeSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationTest {
    private fun fichier(nom: String) = FileItem("/s/$nom", nom, false, 1L, 0L, false, -1)

    @Test fun confirmation_nomme_ce_que_le_filtre_cache() {
        val texte = describeSelection(setOf("/s/a.txt", "/s/secret.pdf"), listOf(fichier("a.txt")))
        assertTrue(texte, texte.contains("• secret.pdf") && texte.contains("• a.txt"))
        assertTrue(texte, texte.contains("1 élément(s) coché(s) ne sont pas affichés"))
        assertTrue("l'élément caché doit venir en premier", texte.indexOf("secret.pdf") < texte.indexOf("a.txt"))
    }

    @Test fun confirmation_sans_filtre_ne_met_pas_en_garde() {
        val visibles = (1..8).map { fichier("f$it.txt") }
        val texte = describeSelection(visibles.map { it.path }.toSet(), visibles)
        assertFalse(texte, texte.contains("Attention"))
        assertEquals(5, texte.lines().count { it.startsWith("• ") })
        assertTrue(texte, texte.contains("et 3 autre(s)"))
    }

    @Test fun position_oubliee_pour_le_dossier_ouvert_et_lui_seul() {
        val p = ScrollPositions()
        p["/s/a|NAME|true|true"] = 40 to 7
        p["/s/a|NAME|true|true|grille"] = 12 to 0
        p["/s/ab|NAME|true|true"] = 9 to 3
        p.forget("/s/a|")
        assertEquals(0 to 0, p["/s/a|NAME|true|true"])
        assertEquals(0 to 0, p["/s/a|NAME|true|true|grille"])
        assertEquals(9 to 3, p["/s/ab|NAME|true|true"])
    }
}
