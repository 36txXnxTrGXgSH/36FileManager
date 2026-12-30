package com.filemanager36.app.data

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.ui.FmViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Fermer l'écran pendant une copie ne doit ni l'arrêter, ni la faire oublier. */
@RunWith(AndroidJUnit4::class)
class OperationTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val app = instr.targetContext.applicationContext as Application

    private fun ouvrir(store: ViewModelStore): FmViewModel {
        lateinit var vm: FmViewModel
        instr.runOnMainSync {
            vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = FmViewModel(app) as T
            })[FmViewModel::class.java]
        }
        return vm
    }

    @Test fun ecran_ferme_pendant_une_copie() {
        val racine = File(app.cacheDir, "essai-operation").apply { deleteRecursively(); mkdirs() }
        val source = File(racine, "source").apply { mkdirs() }
        repeat(1500) { n -> File(source, "f$n.bin").writeBytes(ByteArray(20_000) { (it * n).toByte() }) }
        val cible = File(racine, "cible").apply { mkdirs() }

        val premier = ViewModelStore()
        val vm1 = ouvrir(premier)
        instr.runOnMainSync {
            vm1.openPath(racine.path)
            vm1.toggleSelect(source.path)
            vm1.copySelection()
            vm1.paste(cible.path)
            assertTrue("la copie n'a pas démarré", vm1.operationRunning)
            premier.clear() // l'utilisateur quitte l'application par « Retour »
        }

        // Il la rouvre aussitôt.
        val vm2 = ouvrir(ViewModelStore())
        instr.runOnMainSync {
            assertTrue("la copie en cours est oubliée", vm2.operationRunning)
            vm2.openPath(cible.path)
        }
        val fin = System.currentTimeMillis() + 60_000
        while (vm2.operationRunning && System.currentTimeMillis() < fin) Thread.sleep(20)
        assertFalse("la copie n'a pas fini", vm2.operationRunning)
        assertEquals(1500, File(cible, "source").list()?.size)
        assertTrue("bilan : ${vm2.message}", vm2.message.orEmpty().contains("copié"))
        Thread.sleep(500)
        instr.runOnMainSync { assertEquals(listOf("source"), vm2.entries.map { it.name }) }
        racine.deleteRecursively()
    }

    /**
     * Le service démarre et s'arrête à chaque opération. L'arrêter avant qu'il ait affiché sa
     * notification fait fermer l'application par Android : si cela arrive, tout l'essai tombe.
     */
    @Test fun rafale_d_operations_tres_courtes() {
        val racine = File(app.cacheDir, "essai-rafale").apply { deleteRecursively(); mkdirs() }
        val vm = ouvrir(ViewModelStore())
        repeat(300) { n ->
            val f = File(racine, "f$n.txt").apply { writeText("x") }
            instr.runOnMainSync { vm.openPath(racine.path); vm.toggleSelect(f.path); vm.deleteSelection() }
            val fin = System.currentTimeMillis() + 5_000
            while (vm.operationRunning && System.currentTimeMillis() < fin) Thread.sleep(1)
            assertFalse("suppression $n bloquée", vm.operationRunning)
            assertFalse("fichier $n encore là", f.exists())
        }
        Thread.sleep(1500) // Android réclame la notification un peu après coup.
        racine.deleteRecursively()
    }

    private fun attendre(quoi: String, condition: () -> Boolean) {
        val fin = System.currentTimeMillis() + 30_000
        var vrai = false
        while (!vrai) {
            instr.runOnMainSync { vrai = condition() }
            assertTrue("jamais arrivé : $quoi", vrai || System.currentTimeMillis() < fin)
            if (!vrai) Thread.sleep(10)
        }
    }

    /** Remplace le coffre de la version d'essai par un coffre neuf qui contient un fichier de [mo] Mo. */
    private fun coffre(mo: Int) {
        check(app.packageName.endsWith(".audit")) { "Refus : ce n'est pas la version d'essai" }
        ranger()
        val gros = File(app.cacheDir, "gros.bin").apply { outputStream().use { s -> val b = ByteArray(1 shl 20); repeat(mo) { s.write(b) } } }
        VaultRepository(app, Prefs(app)).run {
            setup("1234".toCharArray()).getOrThrow()
            assertEquals(1, importFiles(listOf(gros)).succeeded)
        }
    }

    private fun ranger() {
        File(app.filesDir, "vault").deleteRecursively()
        Prefs(app).clearVault()
    }

    /** N-D-01 : la fenêtre d'attente, sans bouton, restait à l'écran une fois l'application rouverte. */
    @Test fun ecran_ferme_pendant_un_dechiffrement() {
        coffre(250)
        val premier = ViewModelStore()
        val vm1 = ouvrir(premier)
        instr.runOnMainSync { vm1.unlockVault("1234") {} }
        attendre("coffre ouvert") { vm1.vaultUnlocked }
        instr.runOnMainSync {
            vm1.openVaultEntry(app, vm1.vaultEntries.single())
            assertTrue("rien n'attend : l'essai ne prouve rien", vm1.progress != null)
            premier.clear()
        }
        // L'application rouverte montre la même attente, et permet d'en sortir.
        val vm2 = ouvrir(ViewModelStore())
        instr.runOnMainSync {
            assertTrue("attente sans bouton : ${vm2.progress}", vm2.progress?.cancellable == true)
            vm2.cancelOperation()
        }
        attendre("fin de l'attente") { vm2.progress == null && !vm2.operationRunning }
        assertEquals("copie en clair oubliée", 0, File(app.cacheDir, "vault_open").list().orEmpty().size)
        ranger()
    }

    /** N-B-07 : parti pendant une longue copie, on retrouvait le coffre ouvert des heures plus tard. */
    @Test fun le_coffre_se_ferme_meme_pendant_une_operation() {
        coffre(1)
        val racine = File(app.cacheDir, "essai-verrou").apply { deleteRecursively(); mkdirs() }
        val source = File(racine, "source").apply { mkdirs() }
        repeat(1500) { n -> File(source, "f$n.bin").writeBytes(ByteArray(20_000)) }
        val cible = File(racine, "cible").apply { mkdirs() }
        val vm = ouvrir(ViewModelStore())
        instr.runOnMainSync { vm.unlockVault("1234") {} }
        attendre("coffre ouvert") { vm.vaultUnlocked }
        instr.runOnMainSync {
            vm.openPath(racine.path); vm.toggleSelect(source.path); vm.copySelection(); vm.paste(cible.path)
            assertTrue("la copie n'a pas démarré", vm.operationRunning)
            vm.onAppHidden()
            // Une minute plus tard.
            FmViewModel::class.java.getDeclaredField("hiddenSince").apply { isAccessible = true }
                .setLong(vm, android.os.SystemClock.elapsedRealtime() - 61_000)
            vm.onAppShown()
            assertFalse("le coffre est resté ouvert", vm.vaultUnlocked)
            assertTrue(vm.vaultEntries.isEmpty())
        }
        attendre("fin de la copie") { !vm.operationRunning }
        attendre("clé oubliée") { !vm.vault.isUnlocked }
        assertEquals(1500, File(cible, "source").list()?.size)
        racine.deleteRecursively(); ranger()
    }
}
