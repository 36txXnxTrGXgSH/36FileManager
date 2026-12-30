package com.filemanager36.app.data

import android.app.Application
import android.os.Build
import android.os.Environment
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.FmApplication
import com.filemanager36.app.ui.FmViewModel
import com.filemanager36.app.ui.Screen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Ce que l'écran montre doit toujours être le dossier dont il porte le nom. */
@RunWith(AndroidJUnit4::class)
class NavigationTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val app = instr.targetContext.applicationContext as Application
    private val stores = mutableListOf<ViewModelStore>()
    private val racine = File(Environment.getExternalStorageDirectory(), "essai-navigation")
    private lateinit var favorisAvant: List<FavoriteEntry>

    @Before fun preparer() {
        favorisAvant = Prefs(app).loadFavorites()
        racine.deleteRecursively()
        File(racine, "a").mkdirs(); File(racine, "b").mkdirs()
        repeat(30) { File(racine, "a/a$it.txt").writeText("$it") }
        repeat(3) { File(racine, "b/b$it.txt").writeText("$it") }
    }

    @After fun ranger() {
        principal { stores.forEach { it.clear() } }
        racine.deleteRecursively()
        Prefs(app).saveFavorites(favorisAvant)
    }

    private fun <T> principal(f: () -> T): T {
        var r: Result<T>? = null
        instr.runOnMainSync { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    private fun ouvrir(etat: Map<String, Any?> = emptyMap(), store: ViewModelStore = ViewModelStore()): FmViewModel {
        stores += store
        return principal {
            ViewModelProvider(store, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = FmViewModel(app, SavedStateHandle(etat)) as T
            })[FmViewModel::class.java]
        }
    }

    private fun attendre(quoi: String, condition: () -> Boolean) {
        val fin = System.currentTimeMillis() + 10_000
        while (!principal(condition)) {
            assertTrue("jamais arrivé : $quoi", System.currentTimeMillis() < fin)
            Thread.sleep(10)
        }
    }

    private fun aller(vm: FmViewModel, dossier: File) {
        principal { vm.openPath(dossier.path) }
        attendre("affichage de ${dossier.name}") { !vm.loading }
    }

    @Test fun changer_de_dossier_n_affiche_ni_ne_coche_le_precedent() {
        val vm = ouvrir()
        aller(vm, File(racine, "a"))
        assertEquals(30, principal { vm.visibleEntries.size })
        principal {
            vm.openPath(File(racine, "b").path)
            // Le contenu de « b » n'est pas encore lu : tout cocher ne doit rien viser dans « a ».
            vm.selectAll()
            assertTrue("fichiers de « a » cochés dans « b » : ${vm.selected}", vm.selected.none { it.contains("/a/") })
        }
        attendre("affichage de b") { !vm.loading }
        assertEquals(3, principal { vm.visibleEntries.size })
    }

    @Test fun dossier_disparu_ou_ferme_par_android() {
        val vm = ouvrir()
        aller(vm, File(racine, "a"))
        aller(vm, File(racine, "jamais-existe"))
        assertTrue("l'ancien contenu reste affiché", principal { vm.visibleEntries.isEmpty() })
        assertNotNull("rien ne dit que le dossier a disparu", principal { vm.folderProblem })

        val android = File(Environment.getExternalStorageDirectory(), "Android/data")
        aller(vm, android)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            assertNotNull("« Android/data » passe pour vide", principal { vm.folderProblem })
        aller(vm, File(racine, "b"))
        assertNull(principal { vm.folderProblem })
    }

    @Test fun fichier_disparu_ne_reste_pas_coche() {
        val vm = ouvrir()
        val dossier = File(racine, "a")
        aller(vm, dossier)
        principal { vm.toggleSelect("${dossier.path}/a1.txt"); vm.toggleSelect("${dossier.path}/a2.txt") }
        File(dossier, "a1.txt").delete()
        principal { vm.refreshFromDisk() }
        attendre("relecture au retour") { vm.entries.size == 29 }
        assertEquals(setOf("${dossier.path}/a2.txt"), principal { vm.selected })
    }

    @Test fun le_dossier_ouvert_revient_apres_une_fermeture_par_android() {
        val etat = SavedStateHandle()
        val dossier = File(racine, "b").path
        principal { FmViewModel(app, etat).openPath(dossier) }
        val vm = ouvrir(etat.keys().associateWith { etat.get<Any>(it) })
        attendre("dossier retrouvé") { vm.screen == Screen.BROWSER && !vm.loading }
        assertEquals(dossier, principal { vm.currentPath })
        assertEquals(3, principal { vm.entries.size })
        principal { vm.goHome() }
    }

    @Test fun etat_inattendu_transmis_par_une_autre_application() {
        assertEquals(Screen.HOME, principal { ouvrirBrut(mapOf("dossier" to 36)).screen })
    }

    private fun ouvrirBrut(etat: Map<String, Any?>) = FmViewModel(app, SavedStateHandle(etat))

    @Test fun recherche_fermee_ramene_au_dossier_de_depart() {
        val vm = ouvrir()
        val depart = File(racine, "a")
        aller(vm, depart)
        principal { vm.openSearch(depart.path) }
        principal { vm.openSearchFolder(FileItem.from(File(racine, "b"))) }
        attendre("dossier trouvé ouvert") { vm.screen == Screen.BROWSER && !vm.loading }
        principal { vm.navigateUp() }
        assertEquals(Screen.SEARCH, principal { vm.screen })
        principal { vm.closeSearch() }
        attendre("retour au départ") { vm.screen == Screen.BROWSER && !vm.loading }
        assertEquals(depart.path, principal { vm.currentPath })
    }

    /** N-D-04 : l'application rouvrait dans le dossier du résultat, alors qu'on l'avait quittée sur l'accueil. */
    @Test fun recherche_lancee_de_l_accueil_oublie_le_dossier_du_resultat() {
        val etat = SavedStateHandle()
        val vm = principal { FmViewModel(app, etat) }
        principal { vm.goHome(); vm.openSearch(null) }
        principal { vm.openSearchFolder(FileItem.from(File(racine, "b"))) }
        attendre("dossier trouvé ouvert") { vm.screen == Screen.BROWSER && !vm.loading }
        principal { vm.navigateUp(); vm.closeSearch() }
        assertEquals(Screen.HOME, principal { vm.screen })
        assertEquals(Screen.HOME, principal { ouvrirBrut(etat.keys().associateWith { etat.get<Any>(it) }).screen })
    }

    /** N-D-02 : l'index d'Android garde un moment les fichiers supprimés, et l'analyse les remettait dans la liste. */
    @Test fun photo_supprimee_ne_revient_pas_a_l_analyse() {
        val photo = File(racine, "a/photo.jpg")
        photo.outputStream().use {
            android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
                .compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it)
        }
        val indexe = java.util.concurrent.CountDownLatch(1)
        android.media.MediaScannerConnection.scanFile(app, arrayOf(photo.path), arrayOf("image/jpeg")) { _, _ -> indexe.countDown() }
        assertTrue("index d'Android muet", indexe.await(20, java.util.concurrent.TimeUnit.SECONDS))
        val vm = ouvrir()
        fun chemins() = vm.categoryEntries.map { it.path }
        principal { vm.openCategory(MediaCategory.IMAGES) }
        attendre("première analyse") { !vm.categoriesLoading && photo.path in chemins() }
        photo.delete()
        principal { vm.scanCategories(force = true) }
        attendre("photo effacée retirée de la liste") { !vm.categoriesLoading && photo.path !in chemins() }
    }

    @Test fun les_favoris_suivent_un_renommage() {
        val vm = ouvrir()
        aller(vm, racine)
        val dossier = File(racine, "a"); val dedans = File(dossier, "a3.txt")
        principal { vm.toggleFavorite(FileItem.from(dossier)); vm.toggleFavorite(FileItem.from(dedans)); vm.rename(dossier.path, "renommé") }
        attendre("renommage") { File(racine, "renommé").isDirectory && vm.favorites.none { it.path == dossier.path } }
        val chemins = principal { vm.favorites.map { it.path } }
        assertTrue("$chemins", File(racine, "renommé").path in chemins && File(racine, "renommé/a3.txt").path in chemins)
        assertEquals(chemins, Prefs(app).loadFavorites().map { it.path })
    }

    @Test fun le_favori_est_montre_dans_son_dossier() {
        val vm = ouvrir()
        val cible = File(racine, "a/a17.txt")
        principal { vm.openFavoriteLocation(FavoriteEntry(cible.path, cible.name, false, 0L)) }
        attendre("dossier du favori") { !vm.loading && vm.currentPath == cible.parent }
        assertEquals(setOf(cible.path), principal { vm.selected })
        assertEquals(cible.path, principal { vm.revealPath })
    }

    @Test fun un_ancien_ecran_ne_debranche_pas_le_nouveau() {
        val partage = (app as FmApplication).share
        val premier = ViewModelStore()
        ouvrir(store = premier)
        val nouveau = ouvrir()
        principal { premier.clear() }
        assertSame("le nouvel écran ne reçoit plus rien du partage", nouveau, partage.listener)
    }
}
