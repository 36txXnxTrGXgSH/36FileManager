package com.filemanager36.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.filemanager36.app.ui.FmViewModel
import com.filemanager36.app.ui.Screen
import com.filemanager36.app.ui.components.ApkInstallDialog
import com.filemanager36.app.ui.components.ArchiveActionDialog
import com.filemanager36.app.ui.components.DetailsDialog
import com.filemanager36.app.ui.components.OpenAsDialog
import com.filemanager36.app.ui.components.ProgressOverlay
import com.filemanager36.app.ui.components.NouveautesDialog
import com.filemanager36.app.ui.screens.BrowserScreen
import com.filemanager36.app.ui.screens.CategoryScreen
import com.filemanager36.app.ui.screens.CloudScreen
import com.filemanager36.app.ui.screens.FavoritesScreen
import com.filemanager36.app.ui.screens.HomeScreen
import com.filemanager36.app.ui.screens.NetworkScreen
import com.filemanager36.app.ui.screens.ShareOfferDialog
import com.filemanager36.app.ui.screens.SearchScreen
import com.filemanager36.app.ui.screens.ShareScreen
import com.filemanager36.app.ui.screens.VaultScreen
import com.filemanager36.app.ui.screens.ViewerOverlay
import com.filemanager36.app.ui.theme.FileManager36Theme

class MainActivity : FragmentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            FileManager36Theme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    AppRoot()
                }
            }
        }
    }

    /** Thème sombre automatique, le soir : l'heure et la batterie restaient noires sur noir. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge()
    }
}

@Composable
private fun AppRoot() {
    val vm: FmViewModel = viewModel()
    val snackbar = remember { SnackbarHostState() }
    val lifecycleOwner = LocalLifecycleOwner.current

    // Rafraîchit les autorisations et les volumes au retour au premier plan.
    // DisposableEffect : sans retrait de l'observateur, ils s'accumuleraient.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> vm.onAppShown()
                Lifecycle.Event.ON_RESUME -> {
                    vm.refreshFromDisk()
                    // Adresse IP, propositions reçues en arrière-plan, état du service.
                    vm.refreshShare()
                }
                Lifecycle.Event.ON_STOP -> vm.onAppHidden()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val context = androidx.compose.ui.platform.LocalContext.current

    // Clé USB branchée ou carte retirée pendant que l'application est ouverte.
    DisposableEffect(Unit) {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context, i: android.content.Intent) = vm.refreshFromDisk()
        }
        val filter = android.content.IntentFilter(android.content.Intent.ACTION_MEDIA_MOUNTED).apply {
            addAction(android.content.Intent.ACTION_MEDIA_UNMOUNTED)
            addAction(android.content.Intent.ACTION_MEDIA_BAD_REMOVAL)
            addDataScheme("file")
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context, receiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose { context.unregisterReceiver(receiver) }
    }

    // ---- Nouveautés de la version installée ----
    val application = context.applicationContext as FmApplication
    val prefs = remember { com.filemanager36.app.data.Prefs(context) }
    val nouveautes = remember {
        com.filemanager36.app.data.Changelog.aAnnoncer(
            versionActuelle = BuildConfig.VERSION_CODE,
            derniereVue = prefs.derniereVersionVue,
            premiereInstallation = application.premiereInstallation
        )
    }
    var nouveautesVues by androidx.compose.runtime.saveable.rememberSaveable {
        androidx.compose.runtime.mutableStateOf(false)
    }
    // À la première installation, rien n'est présenté — mais la version est tout de même
    // enregistrée. Sans cela, la mise à jour suivante croirait avoir affaire à quelqu'un
    // venu d'avant cette fenêtre, et n'annoncerait que sa propre version.
    LaunchedEffect(Unit) {
        if (nouveautes.isEmpty()) prefs.derniereVersionVue = BuildConfig.VERSION_CODE
    }

    // Sans l'autorisation, ni progression ni « Annuler » une fois l'application quittée. Demandée
    // seulement pour une opération qui dure.
    val askNotifications = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(vm.operationRunning) {
        if (!vm.operationRunning || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return@LaunchedEffect
        kotlinx.coroutines.delay(3000)
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, permission) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) askNotifications.launch(permission)
    }

    LaunchedEffect(vm.message) {
        vm.message?.let {
            // Quatre secondes suffisent à une ligne, pas à une explication.
            val duration = when {
                it.length > 140 -> SnackbarDuration.Indefinite
                it.length > 50 -> SnackbarDuration.Long
                else -> SnackbarDuration.Short
            }
            snackbar.showSnackbar(it, withDismissAction = duration != SnackbarDuration.Short, duration = duration)
            vm.message = null
        }
    }

    Scaffold(
        // Au-dessus des boutons du système, du clavier et de « Coller ».
        snackbarHost = {
            SnackbarHost(
                snackbar,
                Modifier.navigationBarsPadding().imePadding().padding(bottom = if (vm.pasteOffered) 72.dp else 0.dp)
            )
        },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0)
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner)) {
            when (vm.screen) {
                Screen.HOME -> HomeScreen(vm)
                Screen.BROWSER -> BrowserScreen(vm)
                Screen.VAULT -> VaultScreen(vm)
                Screen.NETWORK -> NetworkScreen(vm)
                Screen.FAVORITES -> FavoritesScreen(vm)
                Screen.CLOUD -> CloudScreen(vm)
                Screen.CATEGORY -> CategoryScreen(vm)
                Screen.SHARE -> ShareScreen(vm)
                Screen.SEARCH -> SearchScreen(vm)
            }

            // La visionneuse se superpose à l'écran courant : la pile de navigation
            // reste intacte, on revient exactement d'où l'on vient.
            // Toujours noire, donc toujours en thème sombre : ses boutons s'y lisent.
            if (vm.viewerOpen) FileManager36Theme(darkTheme = true) { ViewerOverlay(vm) }

            vm.detailsTarget?.let { details ->
                DetailsDialog(details) { vm.closeDetails() }
            }

            // Fichiers à traitement particulier : APK (installation), archive ZIP
            // (extraction intégrée), format qu'aucune application ne gère.
            vm.apkTarget?.let { item ->
                ApkInstallDialog(
                    item = item,
                    onMessage = { vm.message = it },
                    onDismiss = { vm.apkTarget = null }
                )
            }

            vm.archiveTarget?.let { item ->
                ArchiveActionDialog(
                    item = item,
                    volumes = vm.volumes,
                    onExtract = { password, destination -> vm.extractArchive(item, password, destination) },
                    onMessage = { vm.message = it },
                    onDismiss = { vm.archiveTarget = null }
                )
            }

            vm.openAsTarget?.let { item ->
                OpenAsDialog(
                    item = item,
                    onMessage = { vm.message = it },
                    onDismiss = { vm.openAsTarget = null }
                )
            }

            // Proposition de transfert : elle doit apparaître quel que soit l'écran
            // affiché, y compris par-dessus la visionneuse.
            ShareOfferDialog(vm)

            vm.progress?.let { ProgressOverlay(it, onCancel = if (it.cancellable) vm::cancelOperation else null) }

            // Par-dessus tout le reste, une seule fois : fermer enregistre la version.
            if (nouveautes.isNotEmpty() && !nouveautesVues) {
                NouveautesDialog(
                    versions = nouveautes,
                    onFermer = {
                        nouveautesVues = true
                        prefs.derniereVersionVue = BuildConfig.VERSION_CODE
                    }
                )
            }
        }
    }
}
