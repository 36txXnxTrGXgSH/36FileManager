package com.filemanager36.app.audit

import com.filemanager36.app.ui.components.paragraphesDeLicence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** L'application contient les textes de licence de toutes les bibliothèques qu'elle embarque. */
class LicencesTest {

    private val textes = File("src/main/assets/licences.txt").readText()

    @Test fun `chaque composant de NOTICE est dans la fenetre des licences`() {
        val lignes = File("../NOTICE.md").readLines().filter { it.startsWith("| ") && "http" in it }
        assertTrue(lignes.size > 10)
        // « Commons Compress 1.28.0, IO 2.20.0 » : le premier mot de chaque nom suffit.
        val absents = lignes.map { it.split("|")[1].trim() }.filter { it.split(" ").first() !in textes }
        assertEquals(emptyList<String>(), absents)
    }

    @Test fun `le texte de la licence Apache est entier`() {
        assertTrue("TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION" in textes)
        assertTrue("END OF TERMS AND CONDITIONS" in textes)
    }

    @Test fun `les paragraphes se separent quelles que soient les fins de ligne`() {
        val unix = textes.replace("\r\n", "\n")
        val lus = paragraphesDeLicence(unix)
        assertTrue(lus.size > 50 && lus.none { it.length > 2_000 } && "■ MBassador" in lus)
        assertEquals(lus, paragraphesDeLicence(unix.replace("\n", "\r\n")))
    }
}
