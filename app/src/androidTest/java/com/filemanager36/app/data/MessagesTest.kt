package com.filemanager36.app.data

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.filemanager36.app.ui.FmViewModel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Ce que l'application annonce à la fin d'une opération doit être vrai. */
@RunWith(AndroidJUnit4::class)
class MessagesTest {

    private val instr = InstrumentationRegistry.getInstrumentation()
    private val app = instr.targetContext.applicationContext as Application

    private fun <T> principal(bloc: () -> T): T {
        var r: Result<T>? = null
        instr.runOnMainSync { r = runCatching(bloc) }
        return r!!.getOrThrow()
    }

    private fun attendre(vm: FmViewModel) {
        val fin = System.currentTimeMillis() + 15_000
        Thread.sleep(300)
        while (principal { vm.operationRunning } && System.currentTimeMillis() < fin) Thread.sleep(50)
        instr.waitForIdleSync()
    }

    /** B-04 : une restauration entièrement ratée annonçait « 1 élément(s) restauré(s) ». */
    @Test fun restauration_ratee_est_annoncee_comme_telle() {
        check(app.packageName.endsWith(".audit"))
        val coffreDir = File(app.filesDir, "vault").apply { deleteRecursively() }
        val depot = File(app.cacheDir, "essai-messages").apply { deleteRecursively(); mkdirs() }
        val vm = principal { FmViewModel(app) }
        vm.prefs.clearVault()
        coffreDir.mkdirs()
        vm.vault.setup("1234".toCharArray()).getOrThrow()
        vm.vault.importFiles(listOf(File(depot, "a.txt").apply { writeText("bonjour") }))
        coffreDir.listFiles { f -> f.name.endsWith(".bin") }!!.forEach { it.delete() }
        principal { vm.reloadVault(); vm.selectAllVault(); vm.restoreVaultSelection(depot.path) }
        attendre(vm)
        val message = principal { vm.message }.orEmpty()
        assertFalse("rien n'a été restauré", File(depot, "a.txt").exists())
        assertTrue("message affiché : « $message »", message.contains("chec"))
        vm.prefs.clearVault(); coffreDir.deleteRecursively(); depot.deleteRecursively()
    }
}
