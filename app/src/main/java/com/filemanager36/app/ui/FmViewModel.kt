package com.filemanager36.app.ui

import android.app.Application
import android.content.Context
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import android.net.Uri
import com.filemanager36.app.data.Clipboard
import com.filemanager36.app.data.CloudItem
import com.filemanager36.app.data.CloudRepository
import com.filemanager36.app.data.CloudRoot
import com.filemanager36.app.data.FavStat
import com.filemanager36.app.data.FavoriteEntry
import com.filemanager36.app.data.FileDetails
import com.filemanager36.app.data.FileItem
import com.filemanager36.app.data.FileOperations
import com.filemanager36.app.util.Formatters
import com.filemanager36.app.OperationService
import com.filemanager36.app.data.ArchiveCancelled
import com.filemanager36.app.data.Archives
import com.filemanager36.app.data.TreeDeleter
import com.filemanager36.app.data.TreeCopier
import com.filemanager36.app.data.TreeScanner
import com.filemanager36.app.data.FileDetailsReader
import java.util.concurrent.atomic.AtomicBoolean
import com.filemanager36.app.data.FileSearch
import com.filemanager36.app.data.CategoryFolder
import com.filemanager36.app.data.MediaCategory
import com.filemanager36.app.data.MediaRepository
import com.filemanager36.app.data.OpProgress
import com.filemanager36.app.data.Prefs
import com.filemanager36.app.data.RemoteItem
import com.filemanager36.app.data.SmbRepository
import com.filemanager36.app.data.SmbServer
import com.filemanager36.app.data.SmbShare
import com.filemanager36.app.data.ShareConfig
import com.filemanager36.app.data.ShareOffer
import com.filemanager36.app.data.SharePeer
import com.filemanager36.app.data.ShareRepository
import com.filemanager36.app.data.ShareState
import com.filemanager36.app.data.ShareTransfer
import com.filemanager36.app.data.SortField
import com.filemanager36.app.data.StorageRepo
import com.filemanager36.app.data.StorageVolumeInfo
import com.filemanager36.app.data.VaultEntry
import com.filemanager36.app.data.VaultRepository
import com.filemanager36.app.data.ViewMode
import com.filemanager36.app.util.FileKind
import com.filemanager36.app.util.FileKinds
import com.filemanager36.app.FmApplication
import com.filemanager36.app.ShareService
import com.filemanager36.app.util.Permissions
import com.filemanager36.app.util.QrCode
import com.filemanager36.app.util.ShareUtil
import com.filemanager36.app.util.Thumbnails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

enum class Screen { HOME, BROWSER, VAULT, NETWORK, FAVORITES, CLOUD, CATEGORY, SHARE, SEARCH }

/** Résultats affichés au plus par une recherche ; au-delà, l'écran invite à préciser. */
private const val MAX_SEARCH_RESULTS = 1000

/** Pause après la dernière frappe avant de lancer le parcours. */
private const val SEARCH_DEBOUNCE_MS = 350L

/** Reprise d'une extraction interrompue déjà examinée dans ce processus ? Voir recoverInterruptedExtraction. */
@Volatile private var extractionRecoveryDone = false

/** Temps passé hors de l'application au bout duquel le coffre se referme. */
private const val VAULT_LOCK_DELAY = 60_000L

/**
 * Copie en clair d'un fichier du coffre ouvert dans une autre application : gardée le temps d'un
 * film. Effacée au verrouillage, elle arrêtait la vidéo à la première avance rapide.
 */
private const val VAULT_COPY_DELAY = 3 * 3600_000L

/** Âge au-delà duquel une catégorie est analysée de nouveau à l'ouverture. */
private const val SCAN_MAX_AGE = 2 * 60_000L

private const val SAVED_FOLDER = "dossier"

class FmViewModel @JvmOverloads constructor(
    app: Application,
    /** Ce qu'Android rend quand il a fermé l'application pour libérer de la mémoire : le dossier ouvert. */
    private val saved: SavedStateHandle = SavedStateHandle()
) : AndroidViewModel(app) {

    private val ctx: Context get() = getApplication()
    val prefs = Prefs(app)
    val vault = VaultRepository(app, prefs)
    val smb = SmbRepository()
    val cloud = CloudRepository(app)

    // ------------------------------------------------------------------
    // État général
    // ------------------------------------------------------------------

    var screen by mutableStateOf(Screen.HOME)
        private set

    var hasStorageAccess by mutableStateOf(false)
        private set

    var volumes by mutableStateOf<List<StorageVolumeInfo>>(emptyList())
        private set

    var favorites by mutableStateOf<List<FavoriteEntry>>(emptyList())
        private set

    var servers by mutableStateOf<List<SmbServer>>(emptyList())
        private set

    /** Opération en cours et bandeau : voir [Operation], qui survit à la fermeture de l'écran. */
    var progress: OpProgress?
        get() = Operation.progress
        private set(v) { Operation.progress = v }

    var message: String?
        get() = Operation.message
        set(v) { Operation.message = v }

    var detailsTarget by mutableStateOf<FileDetails?>(null)
        private set

    // ------------------------------------------------------------------
    // Réglages
    // ------------------------------------------------------------------

    var sortField by mutableStateOf(prefs.sortField)
        private set
    var sortAscending by mutableStateOf(prefs.sortAscending)
        private set
    var showHidden by mutableStateOf(prefs.showHidden)
        private set
    var viewMode by mutableStateOf(prefs.viewMode)
        private set
    var foldersFirst by mutableStateOf(prefs.foldersFirst)
        private set
    var showThumbnails by mutableStateOf(prefs.showThumbnails)
        private set

    // ------------------------------------------------------------------
    // Navigateur local
    // ------------------------------------------------------------------

    var currentPath by mutableStateOf("")
        private set
    var entries by mutableStateOf<List<FileItem>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    /** Pourquoi le dossier ouvert ne montre rien, quand il n'est pas réellement vide. */
    var folderProblem by mutableStateOf<String?>(null)
        private set
    /** Dossier et tri dont [entries] montre réellement le contenu : change en même temps, jamais avant. */
    var listedKey by mutableStateOf("")
        private set
    /** Élément à amener à l'écran dès que son dossier est affiché. */
    var revealPath by mutableStateOf<String?>(null)
        private set
    val positions = ScrollPositions()
    var selected by mutableStateOf<Set<String>>(emptySet())
        private set
    var clipboard by mutableStateOf(Clipboard())
        private set
    var searchQuery by mutableStateOf("")
    var searchActive by mutableStateOf(false)

    val selectionMode: Boolean get() = selected.isNotEmpty()

    /** Le bouton « Coller » est affiché ; les messages lui laissent sa place. */
    val pasteOffered: Boolean get() = screen == Screen.BROWSER && !clipboard.isEmpty && !selectionMode

    val visibleEntries: List<FileItem>
        get() = if (searchQuery.isBlank()) entries
        else entries.filter { it.name.contains(searchQuery, ignoreCase = true) }

    // ------------------------------------------------------------------
    // Coffre-fort
    // ------------------------------------------------------------------

    var vaultEntries by mutableStateOf<List<VaultEntry>>(emptyList())
        private set
    var vaultSelected by mutableStateOf<Set<String>>(emptySet())
        private set
    var pendingVaultImport by mutableStateOf<List<String>>(emptyList())
        private set

    // État observable par Compose : `vault.isUnlocked` est un champ ordinaire,
    // le lire directement ne déclencherait aucune recomposition.
    var vaultUnlocked by mutableStateOf(false)
        private set
    var vaultConfigured by mutableStateOf(false)
        private set

    // ------------------------------------------------------------------
    // Lecteurs réseau
    // ------------------------------------------------------------------

    var smbServerInUse by mutableStateOf<SmbServer?>(null)
        private set
    var smbPath by mutableStateOf("")
        private set
    var smbEntries by mutableStateOf<List<RemoteItem>>(emptyList())
        private set
    var smbLoading by mutableStateOf(false)
        private set
    var smbSelected by mutableStateOf<Set<String>>(emptySet())
        private set
    var smbError by mutableStateOf<String?>(null)

    /** Dernier serveur pour lequel une connexion a été tentée, même en cas d'échec :
     *  permet de proposer « Réessayer » et l'aide correspondant à son système. */
    var smbLastAttempt by mutableStateOf<SmbServer?>(null)
        private set

    /** Dossiers partagés publiés par la machine ; null tant qu'on n'a pas interrogé. */
    var smbShares by mutableStateOf<List<SmbShare>>(emptyList())
        private set

    /** Partage actuellement ouvert ; null = on affiche la liste des partages. */
    var smbShareOpen by mutableStateOf<String?>(null)
        private set

    // Les champs de SmbRepository sont de simples propriétés : Compose ne peut pas les
    // observer. On les reflète ici pour que l'interface se recompose vraiment.
    var smbSessionOpen by mutableStateOf(false)
        private set
    var smbShareConnected by mutableStateOf(false)
        private set

    /** Incrémenté à chaque connexion ou déconnexion : invalide les réponses tardives. */
    private var smbGeneration = 0
    private var smbJob: Job? = null
    /** Dossier dont [smbEntries] montre réellement le contenu. */
    private var smbListedPlace = ""

    private fun syncSmbFlags() {
        smbSessionOpen = smb.isSessionOpen
        smbShareConnected = smb.isConnected
    }

    // ------------------------------------------------------------------
    // Catégories transversales (Images, Vidéos, Documents)
    // ------------------------------------------------------------------

    var categoryInUse by mutableStateOf<MediaCategory?>(null)
        private set
    var categoryCache by mutableStateOf<Map<MediaCategory, List<FileItem>>>(emptyMap())
        private set
    var categoriesLoading by mutableStateOf(false)
        private set
    var categoriesScanned by mutableStateOf(false)
        private set

    /** Vrai : la catégorie montre ses dossiers ; faux : tous les fichiers en vrac. */
    var categoryGrouped by mutableStateOf(prefs.categoryGrouped)
        private set

    /** Dossier ouvert à l'intérieur d'une catégorie, en mode « par dossier ». */
    var categoryFolder by mutableStateOf<String?>(null)
        private set

    private fun categoryPool(): List<FileItem> {
        val cat = categoryInUse ?: return emptyList()
        val all = categoryCache[cat].orEmpty()
        val folder = categoryFolder
        return if (folder == null) all
        else all.filter { it.path.substringBeforeLast('/', "/") == folder }
    }

    // derivedStateOf : trier des dizaines de milliers de fichiers à chaque recomposition
    // bloquerait le fil principal.
    /** Contenu trié de la catégorie ouverte, avant le filtre : il ne dépend pas de ce qu'on y tape. */
    private val categorySorted: List<FileItem> by derivedStateOf {
        MediaRepository.sort(categoryPool(), sortField, sortAscending)
    }

    /** Contenu de la catégorie ouverte, trié et filtré par la recherche. */
    val categoryEntries: List<FileItem> by derivedStateOf {
        if (searchQuery.isBlank()) categorySorted
        else categorySorted.filter { it.name.contains(searchQuery, ignoreCase = true) }
    }

    private val categorySortedFolders: List<CategoryFolder> by derivedStateOf {
        MediaRepository.foldersOf(categoryCache[categoryInUse].orEmpty(), sortField, sortAscending)
    }

    /** Dossiers de la catégorie ouverte, en mode « par dossier ». */
    val categoryFolders: List<CategoryFolder> by derivedStateOf {
        if (!categoryGrouped) emptyList()
        else if (searchQuery.isBlank()) categorySortedFolders
        else categorySortedFolders.filter { it.name.contains(searchQuery, ignoreCase = true) }
    }

    fun categoryCount(cat: MediaCategory): Int = categoryCache[cat]?.size ?: 0

    fun toggleCategoryGrouped() {
        categoryGrouped = !categoryGrouped
        prefs.categoryGrouped = categoryGrouped
        categoryFolder = null
        clearSelection()
    }

    fun openCategoryFolder(folder: CategoryFolder) {
        categoryFolder = folder.path
        positions.forget("cat|$categoryInUse|${folder.path}|")
        clearSelection()
        searchQuery = ""
        searchActive = false
    }

    /** Referme le dossier ouvert ; renvoie faux si l'on était déjà au niveau supérieur. */
    fun closeCategoryFolder(): Boolean {
        if (categoryFolder == null) return false
        categoryFolder = null
        clearSelection()
        return true
    }

    // ------------------------------------------------------------------
    // Visionneuse à balayage
    // ------------------------------------------------------------------

    var viewerItems by mutableStateOf<List<FileItem>>(emptyList())
        private set
    var viewerIndex by mutableIntStateOf(0)
        private set
    var viewerOpen by mutableStateOf(false)
        private set

    /**
     * Ouvre la visionneuse interne sur un fichier, avec ses voisins du même dossier
     * pour permettre le balayage. Les types non affichables restent dans la liste :
     * ils proposent simplement « Ouvrir avec une autre application ».
     */
    fun openViewer(siblings: List<FileItem>, item: FileItem) {
        val files = siblings.filterNot { it.isDirectory }
        val index = files.indexOfFirst { it.path == item.path }
        if (index < 0) return
        viewerItems = files
        viewerIndex = index
        viewerOpen = true
    }

    fun updateViewerIndex(index: Int) {
        if (index in viewerItems.indices) viewerIndex = index
    }

    fun closeViewer() {
        viewerOpen = false
        viewerItems = emptyList()
        viewerIndex = 0
    }

    // ------------------------------------------------------------------
    // Espaces cloud (Google Drive, OneDrive… via le système de documents)
    // ------------------------------------------------------------------

    var cloudRoots by mutableStateOf<List<CloudRoot>>(emptyList())
        private set
    var cloudRootInUse by mutableStateOf<CloudRoot?>(null)
        private set

    /** Pile de navigation : (identifiant du document, nom affiché). */
    var cloudStack by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set
    var cloudEntries by mutableStateOf<List<CloudItem>>(emptyList())
        private set
    var cloudLoading by mutableStateOf(false)
        private set
    var cloudSelected by mutableStateOf<Set<String>>(emptySet())
        private set
    var cloudError by mutableStateOf<String?>(null)

    // ==================================================================
    // Permissions / accueil
    // ==================================================================

    fun refreshAccess() {
        hasStorageAccess = Permissions.hasFullStorageAccess(ctx)
        if (!hasStorageAccess) return
        recoverInterruptedExtraction()
        // Le balayage des points de montage et les StatFs peuvent bloquer plusieurs
        // centaines de millisecondes sur un volume OTG capricieux : jamais sur l'UI.
        viewModelScope.launch {
            val v = withContext(Dispatchers.IO) { StorageRepo.volumes(ctx) }
            volumes = v
        }
        refreshDownloads()
    }

    /** Au retour dans l'application, ou quand un support apparaît ou disparaît : le disque a pu changer. */
    fun refreshFromDisk() {
        refreshAccess()
        if (screen == Screen.BROWSER || screen == Screen.CATEGORY || screen == Screen.FAVORITES) refreshCurrentView()
    }

    fun goHome() {
        saved.remove<String>(SAVED_FOLDER)
        screen = Screen.HOME
        searchEntryPath = null
        clearSelection()
        searchActive = false
        searchQuery = ""
        refreshAccess()
        refreshFavoriteStats()
    }

    fun goToScreen(s: Screen) {
        screen = s
        if (s == Screen.VAULT) reloadVault()
        if (s == Screen.FAVORITES || s == Screen.HOME) refreshFavoriteStats()
        if (s == Screen.SHARE) refreshShare()
    }

    // ==================================================================
    // Téléchargements (tuile de l'accueil)
    // ==================================================================

    /**
     * Le dossier Download du stockage interne. Ce n'est pas une catégorie par type —
     * il mélange APK, PDF, images et archives — mais c'est le dossier que l'on ouvre le
     * plus souvent : tout ce qui vient d'un navigateur, d'une messagerie ou du partage
     * réseau y arrive.
     */
    val downloadsDir: File
        get() = android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS
        )

    /** Éléments visibles dans Téléchargements ; -1 tant que le comptage n'a pas eu lieu. */
    var downloadsCount by mutableIntStateOf(-1)
        private set

    fun refreshDownloads() {
        if (!hasStorageAccess) return
        viewModelScope.launch {
            downloadsCount = withContext(Dispatchers.IO) {
                // `list()` plutôt que `listFiles()` : on ne veut qu'un nombre, inutile de
                // fabriquer un objet File par entrée.
                downloadsDir.list()?.count { showHidden || !it.startsWith(".") } ?: 0
            }
        }
    }

    fun openDownloads() {
        val dir = downloadsDir
        if (!dir.isDirectory && !dir.mkdirs()) {
            message = "Dossier Téléchargements introuvable"
            return
        }
        openPath(dir.absolutePath)
    }

    // ==================================================================
    // Recherche dans l'arborescence
    // ==================================================================
    //
    // À ne pas confondre avec `searchQuery`, le filtre instantané du dossier ouvert :
    // celui-ci ne regarde que les enfants directs. La recherche descend dans tous les
    // sous-dossiers, d'un dossier ou de tout le téléphone, avec le même moteur que la
    // page web du partage réseau (FileSearch).

    var searchText by mutableStateOf("")
        private set
    /** Dossier où chercher ; null = tous les volumes. */
    var searchScope by mutableStateOf<String?>(null)
        private set
    var searchResults by mutableStateOf<List<FileItem>>(emptyList())
        private set
    var searchRunning by mutableStateOf(false)
        private set
    /** Bilan de la dernière recherche terminée ; null pendant la saisie. */
    var searchOutcome by mutableStateOf<FileSearch.Outcome?>(null)
        private set

    /** Dossier depuis lequel la recherche a été ouverte, pour pouvoir y revenir. */
    var searchOrigin by mutableStateOf<String?>(null)
        private set

    private var searchJob: Job? = null
    private var searchReturn: Screen = Screen.HOME

    /**
     * Dossier ouvert depuis un résultat. Un retour arrière depuis ce dossier ramène
     * aux résultats au lieu de remonter l'arborescence : sans cela, ouvrir un résultat
     * faisait perdre la recherche, et il fallait tout retaper pour voir le suivant.
     */
    private var searchEntryPath: String? = null

    /**
     * @param scopePath dossier de départ, ou null pour tout le téléphone.
     * @param initial saisie déjà tapée — celle du filtre du navigateur, pour ne pas la
     * faire retaper en passant aux sous-dossiers.
     */
    fun openSearch(scopePath: String?, initial: String = "") {
        if (screen != Screen.SEARCH) searchReturn = screen
        searchScope = scopePath
        searchOrigin = scopePath
        searchEntryPath = null
        searchText = initial
        searchResults = emptyList()
        searchOutcome = null
        clearSelection()
        positions.forget("rech|")
        screen = Screen.SEARCH
        runSearch(immediate = true)
    }

    fun updateSearchText(text: String) {
        searchText = text
        runSearch(immediate = false)
    }

    // « change » et non « set » : `setSearchScope` entre en collision avec le mutateur
    // JVM de la propriété `searchScope` (piège déjà rencontré, voir le dossier de projet).
    fun changeSearchScope(path: String?) {
        searchScope = path
        runSearch(immediate = true)
    }

    fun closeSearch() {
        searchJob?.cancel()
        searchRunning = false
        // Un résultat ouvert entre-temps a changé de dossier : on revient à celui du départ.
        val origin = searchOrigin
        if (searchReturn == Screen.BROWSER && origin != null && origin != currentPath) openPath(origin, back = true)
        // Et non un simple changement d'écran : il faut aussi oublier le dossier du résultat, où
        // l'application rouvrait après avoir été fermée par Android.
        else if (searchReturn == Screen.HOME) goHome()
        else screen = searchReturn
    }

    /** Ouvre le dossier qui contient [item], avec l'élément déjà sélectionné. */
    fun revealInFolder(item: FileItem) {
        val parent = File(item.path).parentFile ?: return
        openPath(parent.absolutePath)
        searchEntryPath = parent.absolutePath
        // openPath vide la sélection : on la pose ensuite, pour que l'élément cherché
        // saute aux yeux au milieu de son dossier.
        selected = setOf(item.path)
        revealPath = item.path
    }

    /** L'élément cherché est à l'écran, ou n'est plus dans son dossier. */
    fun revealed() { revealPath = null }

    /** Ouvre un dossier trouvé par la recherche, en gardant le chemin du retour. */
    fun openSearchFolder(item: FileItem) {
        openPath(item.path)
        searchEntryPath = item.path
    }

    private fun runSearch(immediate: Boolean) {
        searchJob?.cancel()
        val query = searchText
        if (FileSearch.terms(query).isEmpty()) {
            searchResults = emptyList()
            searchRunning = false
            searchOutcome = null
            return
        }
        val roots = searchScope?.let { listOf(File(it)) }
            // La racine « / » n'est pas un volume de données : la parcourir ferait
            // repasser par /sdcard, /storage et /mnt — trois fois les mêmes fichiers.
            ?: volumes.filter { it.path != "/" }.map { File(it.path) }
        val hidden = showHidden

        searchJob = viewModelScope.launch {
            // Laisser finir la frappe : sans ce délai, chaque lettre relancerait un
            // parcours complet du stockage.
            if (!immediate) delay(SEARCH_DEBOUNCE_MS)
            searchRunning = true
            searchOutcome = null
            searchResults = emptyList()

            val found = java.util.Collections.synchronizedList(ArrayList<FileItem>())
            // Les résultats s'affichent au fil du parcours, par paquets : un parcours du
            // stockage entier prend plusieurs secondes, et un écran vide pendant ce
            // temps ressemble à une recherche qui n'a rien trouvé.
            val ticker = launch {
                while (isActive) {
                    delay(200)
                    searchResults = synchronized(found) { found.toList() }
                }
            }
            val outcome = withContext(Dispatchers.IO) {
                FileSearch.search(roots, query, hidden, MAX_SEARCH_RESULTS, shouldStop = { !isActive }) {
                    found += FileItem.from(it)
                }
            }
            ticker.cancel()
            searchResults = synchronized(found) { found.toList() }
            searchOutcome = outcome
            searchRunning = false
        }
    }

    // ==================================================================
    // Navigation locale
    // ==================================================================

    /** @param back retour à un dossier déjà parcouru : sa liste reprend où on l'avait laissée. */
    fun openPath(path: String, back: Boolean = currentPath.startsWith("$path/")) {
        if (!back) positions.forget("$path|")
        saved[SAVED_FOLDER] = path
        currentPath = path
        screen = Screen.BROWSER
        clearSelection()
        revealPath = null
        searchQuery = ""
        searchActive = false
        reload()
    }

    private var listJob: Job? = null
    /** Dossier dont [entries] montre réellement le contenu. */
    private var listedPath: String? = null

    fun reload() {
        val requested = currentPath
        if (requested.isBlank()) return
        // Un listage lent ne doit jamais écraser le contenu d'un dossier ouvert depuis.
        listJob?.cancel()
        // Même dossier relu : la liste reste en place, avec sa position. Autre dossier : l'ancienne
        // liste part tout de suite, « Tout sélectionner » viserait sinon les fichiers du précédent.
        if (requested != listedPath) { loading = true; entries = emptyList() }
        val key = "$requested|$sortField|$sortAscending|$foldersFirst"
        listJob = viewModelScope.launch {
            val dir = File(requested)
            val (list, problem) = withContext(Dispatchers.IO) {
                val items = StorageRepo.list(dir, showHidden, sortField, sortAscending, foldersFirst)
                items to when {
                    items != null -> null
                    dir.isDirectory -> "Android n'autorise aucune application à lire ce dossier."
                    else -> "Dossier supprimé, ou support retiré."
                }
            }
            if (requested != currentPath) return@launch
            entries = list.orEmpty()
            folderProblem = problem
            listedPath = requested
            listedKey = key
            loading = false
            // Cherché, mais absent de la liste toute fraîche : inutile de l'attendre encore.
            if (entries.none { it.path == revealPath }) revealPath = null
            // Un fichier disparu, ou masqué depuis, ne reste pas coché sans se voir.
            if (selected.isNotEmpty() && screen == Screen.BROWSER) {
                val present = entries.mapTo(HashSet()) { it.path }
                selected = selected.filterTo(HashSet()) { it in present }
            }
        }
    }

    fun navigateUp() {
        if (selectionMode) { clearSelection(); return }
        if (searchActive) { searchActive = false; searchQuery = ""; return }
        if (searchEntryPath != null && currentPath == searchEntryPath) {
            searchEntryPath = null
            screen = Screen.SEARCH
            return
        }
        val parent = File(currentPath).parentFile
        val isVolumeRoot = volumes.any { it.path == currentPath }
        if (!isVolumeRoot && parent != null && parent.absolutePath != "/") openPath(parent.absolutePath) else goHome()
    }

    // ==================================================================
    // Sélection
    // ==================================================================

    fun toggleSelect(path: String) {
        selected = if (selected.contains(path)) selected - path else selected + path
    }

    fun selectAll() {
        selected = if (screen == Screen.CATEGORY) categoryEntries.map { it.path }.toSet()
        else visibleEntries.map { it.path }.toSet()
    }

    fun clearSelection() { selected = emptySet() }

    // ==================================================================
    // Réglages
    // ==================================================================

    fun setSort(field: SortField) {
        if (sortField == field) sortAscending = !sortAscending else { sortField = field; sortAscending = true }
        prefs.sortField = sortField
        prefs.sortAscending = sortAscending
        reload()
        if (smbServerInUse != null) reloadSmb()
    }

    fun toggleHidden() {
        showHidden = !showHidden
        prefs.showHidden = showHidden
        reload()
        if (smbServerInUse != null) reloadSmb()
    }

    fun toggleViewMode() {
        viewMode = if (viewMode == ViewMode.LIST) ViewMode.GRID else ViewMode.LIST
        prefs.viewMode = viewMode
    }

    fun toggleFoldersFirst() {
        foldersFirst = !foldersFirst
        prefs.foldersFirst = foldersFirst
        reload()
    }

    fun toggleThumbnails() {
        showThumbnails = !showThumbnails
        prefs.showThumbnails = showThumbnails
        if (!showThumbnails) Thumbnails.clear()
    }

    // ==================================================================
    // Opérations sur les fichiers
    // ==================================================================

    fun copySelection() {
        clipboard = Clipboard(selected.toList(), isMove = false)
        message = "${selected.size} élément(s) à coller : ouvrez la destination"
        clearSelection()
    }

    fun cutSelection() {
        clipboard = Clipboard(selected.toList(), isMove = true)
        message = "${selected.size} élément(s) à déplacer : ouvrez la destination"
        clearSelection()
    }

    /** « Copier vers… » et « Déplacer vers… » : la destination est déjà choisie. */
    fun transferSelection(destination: String, move: Boolean) {
        clipboard = Clipboard(selected.toList(), move)
        clearSelection()
        paste(destination)
    }

    fun clearClipboard() {
        clipboard = Clipboard()
        message = "Presse-papiers vidé"
    }

    fun paste(destination: String = currentPath) {
        val cb = clipboard
        if (cb.isEmpty) return
        val dest = File(destination)
        val title = if (cb.isMove) "Déplacement" else "Copie"
        // Service de premier plan et annulation, comme l'extraction : 40 Go vers une carte
        // SD durent des heures, écran éteint compris. La barre avance en octets, avec la
        // vitesse, les fichiers restants et le temps restant.
        runByteOperation(title) { report, cancelled ->
            val out = TreeCopier.run(cb.paths.map { File(it) }, dest, cb.isMove, cancelRequest = cancelled) { p ->
                when (p.phase) {
                    TreeCopier.Phase.RENAME ->
                        report("${Formatters.count(p.filesDone)} élément(s) déplacé(s) sur ${Formatters.count(p.filesTotal)}", 0, 0)
                    TreeCopier.Phase.INVENTORY ->
                        report("Inventaire : ${Formatters.count(p.filesTotal)} éléments", 0, 0)
                    TreeCopier.Phase.COPY -> {
                        opFilesDone = p.filesDone
                        opFilesTotal = p.filesTotal
                        report(p.name, p.bytesDone, p.bytesTotal)
                    }
                    TreeCopier.Phase.CLEANUP -> {
                        opFilesDone = -1
                        opFilesTotal = -1
                        report(
                            if (p.filesTotal > 0) "Effacement des originaux : ${Formatters.count(p.filesDone)} / ${Formatters.count(p.filesTotal)}"
                            else "Effacement des originaux…",
                            p.bytesTotal, p.bytesTotal
                        )
                    }
                }
            }
            if (out.cancelled) {
                // On peut relancer, avec ce qui reste à déplacer. Copie complète : recoller les
                // originaux restants en ferait un second exemplaire.
                clipboard = when {
                    out.cancelledDuringCleanup -> Clipboard()
                    cb.isMove -> cb.copy(paths = cb.paths.filter { File(it).exists() })
                    else -> cb
                }
                message = when {
                    // « La copie est complète » ferait effacer à la main l'original d'un film refusé.
                    out.cancelledDuringCleanup && out.failed.isNotEmpty() ->
                        "Déplacement interrompu. Gardez les originaux restants, tout n'a pas été copié : ${out.failed.first()}"
                    out.cancelledDuringCleanup ->
                        "Déplacement interrompu : la copie est complète, une partie des originaux est restée en place"
                    out.leftBehind.isNotEmpty() ->
                        "Déplacement annulé : vos originaux n'ont pas bougé. « ${out.leftBehind.first()} » reste à l'arrivée, avec des fichiers ajoutés entre-temps"
                    cb.isMove && out.succeeded > 0 ->
                        "Déplacement interrompu : ${out.succeeded} élément(s) déjà déplacé(s), les autres n'ont pas bougé"
                    cb.isMove -> "Déplacement annulé : rien n'a bougé"
                    else -> "Copie interrompue : ${Formatters.count(out.filesCopied)} fichier(s) copié(s) sur ${Formatters.count(out.filesTotal)}"
                }
            } else {
                clipboard = Clipboard()
                resultMessage(FileOperations.OperationResult(out.succeeded, out.failed), if (cb.isMove) "déplacé(s)" else "copié(s)")
            }
        }
    }

    fun deleteSelection() {
        val paths = selected.toList()
        if (paths.isEmpty()) return
        // Service de premier plan, comme l'extraction : un dossier de 80 000 éléments
        // prend quelques minutes, écran éteint compris, et doit pouvoir s'interrompre.
        runByteOperation("Suppression", items = true) { report, cancelled ->
            // Ici et non avant : interroger le disque pour 15 000 photos figeait l'écran 5 secondes.
            val files = paths.map { File(it) }.filter { it.exists() }
            val out = TreeDeleter.delete(files, cancelled) { name, done, total ->
                report(name, done.toLong(), total.toLong())
            }
            val why = FileOperations.readOnlyReason(out.remaining.firstOrNull()?.parentFile)
            val failed = out.remaining.map { if (why == null) it.name else "${it.name}. $why" }
            if (out.cancelled) {
                message = "Suppression interrompue : ${out.deleted} élément(s) supprimé(s) sur ${out.total}"
            } else {
                resultMessage(FileOperations.OperationResult(files.size - failed.size, failed), "supprimé(s)")
            }
        }
    }

    fun rename(path: String, newName: String) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { FileOperations.rename(File(path), newName) }
            res.onSuccess { renamed ->
                replaceInCategoryCache(path, renamed)
                // Les raccourcis suivent, celui de l'élément comme ceux de ce qu'il contient.
                favorites = favorites.map {
                    when {
                        it.path == path -> it.copy(path = renamed.absolutePath, name = renamed.name)
                        it.path.startsWith("$path/") -> it.copy(path = renamed.absolutePath + it.path.removePrefix(path))
                        else -> it
                    }
                }
                prefs.saveFavorites(favorites)
            }
            message = res.fold({ "Renommé en « ${it.name} »" }, { it.message ?: "Renommage impossible" })
            clearSelection()
            refreshCurrentView()
        }
    }

    /** Met à jour l'entrée correspondante dans les catégories après un renommage. */
    private fun replaceInCategoryCache(oldPath: String, renamed: File) {
        if (categoryCache.isEmpty()) return
        categoryCache = categoryCache.mapValues { (_, list) ->
            list.map { item ->
                if (item.path == oldPath) item.copy(path = renamed.absolutePath, name = renamed.name)
                else item
            }
        }
    }

    fun createFolder(name: String) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { FileOperations.newFolder(File(currentPath), name) }
            message = res.fold({ "Dossier « ${it.name} » créé" }, { it.message ?: "Création impossible" })
            reload()
        }
    }

    fun compressSelection(archiveName: String) {
        val paths = selected.toList()
        if (paths.isEmpty()) return
        val name = if (archiveName.endsWith(".zip", true)) archiveName else "$archiveName.zip"
        val dir = File(currentPath)
        runByteOperation("Compression", items = true) { report, cancelled ->
            val files = paths.map { File(it) }.filter { it.exists() }
            val dest = FileOperations.uniqueTarget(dir, name)
            val res = FileOperations.zip(files, dest, cancelled) { n, d, t -> report(n, d.toLong(), t.toLong()) }
            message = res.fold(
                { "Archive « ${it.name} » créée" },
                { if (it is FileOperations.ZipCancelled) "Compression annulée" else "Compression impossible : ${it.message}" }
            )
        }
    }

    /**
     * « Extraire ici » sur une sélection : chaque archive dans un dossier à son nom.
     * Une archive protégée est signalée et passée — on ne peut pas demander un mot de
     * passe par archive au milieu d'un lot ; la toucher seule l'ouvre avec la question.
     */
    fun extractSelection(destination: File? = null) {
        val paths = selected.filter { Archives.isArchiveName(it.substringAfterLast('/')) }
        val noArchive = "Sélectionnez une archive (zip, 7z, rar, tar…)"
        if (paths.isEmpty()) { message = noArchive; return }
        val parent = destination ?: File(currentPath)
        runByteOperation("Extraction") { report, cancelled ->
            // Tous les volumes d'une même archive cochés : une seule extraction, pas une par volume.
            val files = paths.map { File(it) }.filter { it.isFile }.distinctBy { Archives.firstVolume(it).path }
            if (files.isEmpty()) { message = noArchive; return@runByteOperation }
            var ok = 0
            var links = 0
            val problems = mutableListOf<String>()
            for (f in files) {
                if (cancelled()) break
                try {
                    links += Archives.extract(
                        f, parent, null, isCancelled = cancelled,
                        onOutputCreated = { prefs.extractionEnCours = it.absolutePath }
                    ) { n, d, t -> report(n, d, t) }.skipped
                    ok++
                } catch (e: ArchiveCancelled) {
                    throw e
                } catch (e: Exception) {
                    problems += "${f.name} : ${Archives.describe(e)}"
                } finally {
                    // Finie ou rangée. Sinon, l'application tuée pendant l'archive suivante, son
                    // dossier pourtant complet passerait pour un reste au prochain lancement.
                    prefs.extractionEnCours = null
                }
            }
            message = when {
                problems.isEmpty() -> if (ok == 1) "Archive extraite" else "$ok archives extraites"
                ok == 0 -> problems.first()
                else -> "$ok extraite(s) · ${problems.size} en échec — ${problems.first()}"
            } + if (links > 0) " · $links lien(s) ignoré(s)" else ""
            // « Extraire vers… » : on emmène l'utilisateur là où sont ses fichiers.
            if (destination != null && ok > 0) withContext(Dispatchers.Main) { openPath(parent.absolutePath) }
        }
    }

    private var detailsJob: Job? = null
    private var detailsStop: AtomicBoolean? = null

    fun showDetails(path: String) = showDetails(listOf(path))

    /**
     * Fiche « Informations » d'un ou plusieurs éléments. Elle s'ouvre aussitôt ; le contenu
     * d'un dossier se compte ensuite en direct, en parallèle — 245 000 éléments laissaient
     * l'ancienne fiche muette plusieurs minutes. Fermer la fiche arrête le comptage.
     */
    fun showDetails(paths: List<String>) {
        closeDetails()
        if (paths.isEmpty()) return
        val files = paths.map { File(it) }
        val stop = AtomicBoolean(false)
        detailsStop = stop
        val app = getApplication<Application>()
        detailsJob = viewModelScope.launch {
            // Un dossier système pathologique (/proc, montage figé) ne doit pas
            // remonter une exception jusqu'au gestionnaire par défaut.
            val first = withContext(Dispatchers.IO) { runCatching { FileDetailsReader.basic(files) } }
                .getOrElse {
                    message = "Informations indisponibles : ${it.message}"
                    return@launch
                }
            if (detailsStop !== stop) return@launch
            detailsTarget = first
            if (first.extrasLoading) launch {
                val extras = withContext(Dispatchers.IO) {
                    runCatching { FileDetailsReader.extras(app, files.single()) }.getOrDefault(emptyList())
                }
                if (detailsStop === stop) detailsTarget = detailsTarget?.copy(extras = extras, extrasLoading = false)
            }
            if (first.scanning) {
                val totals = withContext(Dispatchers.IO) {
                    TreeScanner.measure(files, { stop.get() }) { f, d, b ->
                        viewModelScope.launch(Dispatchers.Main) {
                            if (detailsStop === stop && detailsTarget?.scanning == true) {
                                detailsTarget = detailsTarget?.copy(fileCount = f, folderCount = d, sizeBytes = b)
                            }
                        }
                    }
                }
                if (detailsStop === stop) {
                    detailsTarget = detailsTarget?.copy(
                        fileCount = totals.files, folderCount = totals.folders, sizeBytes = totals.bytes,
                        unreadable = totals.unreadable, scanning = false
                    )
                }
            }
        }
    }

    fun closeDetails() {
        detailsStop?.set(true)
        detailsStop = null
        detailsJob?.cancel()
        detailsJob = null
        detailsTarget = null
    }

    fun shareSelection(context: Context) {
        val paths = selected.toList()
        if (paths.isEmpty()) return
        viewModelScope.launch {
            val (files, folder) = withContext(Dispatchers.IO) {
                paths.map { File(it) }.filter { it.exists() }.let { l -> l to l.any { it.isDirectory } }
            }
            if (folder) shareAsZip(context, files) else {
                ShareUtil.share(context, files)
                clearSelection()
            }
        }
    }

    /** Un dossier ne peut pas être partagé tel quel : on le compresse d'abord. */
    private fun shareAsZip(context: Context, files: List<File>) {
        runByteOperation("Préparation du partage", items = true) { report, cancelled ->
            val cacheDir = File(context.cacheDir, "share").apply { mkdirs() }
            // Les archives des partages précédents, que rien n'effaçait : dix partages d'un
            // dossier de 1 Go laissaient 10 Go. Un jour de délai : l'application qui reçoit
            // peut lire tard.
            cacheDir.listFiles()
                ?.filter { System.currentTimeMillis() - it.lastModified() > 24L * 3600 * 1000 }
                ?.forEach { it.delete() }
            val zipName = if (files.size == 1) "${files.first().name}.zip" else "partage.zip"
            val zip = FileOperations.uniqueTarget(cacheDir, zipName)
            val res = FileOperations.zip(files, zip, cancelled) { n, d, t -> report(n, d.toLong(), t.toLong()) }
            // Le résultat était ignoré : une archive incomplète partait chez le destinataire.
            res.onFailure {
                message = if (it is FileOperations.ZipCancelled) "Partage annulé" else "Partage impossible : ${it.message}"
            }.onSuccess { withContext(Dispatchers.Main) { ShareUtil.share(context, listOf(it)) } }
        }
    }

    /**
     * Types affichés par la visionneuse interne.
     *
     * Vidéo et musique en sont volontairement exclues : la lecture est confiée à une
     * application dédiée du téléphone (VLC, MX Player, le lecteur du constructeur),
     * bien plus complète et sans risque pour la stabilité de l'application.
     */
    private fun isViewable(item: FileItem): Boolean = when (FileKinds.of(item.name, false)) {
        FileKind.IMAGE, FileKind.PDF -> true
        // Texte brut, code, sous-titres, journaux… : beaucoup de téléphones n'ont
        // aucune application pour ces formats, la visionneuse intégrée les affiche.
        else -> FileKinds.isText(item.name)
    }

    // ------------------------------------------------------------------
    // Fichiers à traitement particulier : APK et archives
    // ------------------------------------------------------------------

    /** APK dont la fiche d'installation est affichée. */
    var apkTarget by mutableStateOf<FileItem?>(null)

    /** Archive pour laquelle on propose l'extraction. */
    var archiveTarget by mutableStateOf<FileItem?>(null)

    /** Fichier qu'aucune application ne sait ouvrir : on propose « Ouvrir en tant que… ». */
    var openAsTarget by mutableStateOf<FileItem?>(null)

    fun openFile(context: Context, item: FileItem, siblings: List<FileItem> = emptyList()) {
        when {
            item.isDirectory -> openPath(item.path)
            // Un APK n'est pas « ouvert » mais installé : fiche détaillée d'abord.
            FileKinds.of(item.name, false) == FileKind.APK -> apkTarget = item
            // HTML, CSV, Markdown, bandes dessinées : une application dédiée du
            // téléphone les rend bien mieux. La visionneuse et l'extraction intégrées ne
            // les reprennent que si rien sur l'appareil ne sait les ouvrir.
            FileKinds.prefersExternalApp(item.name) &&
                ShareUtil.hasHandler(context, item.file) -> openExternally(context, item)
            // ZIP, 7z, RAR, TAR… : extraits par l'application elle-même, sans dépendre
            // d'un décompresseur tiers qui n'est souvent pas installé.
            FileKinds.isArchive(item.name) -> archiveTarget = item
            isViewable(item) ->
                openViewer(if (siblings.isEmpty()) listOf(item) else siblings, item)
            else -> openExternally(context, item)
        }
    }

    /**
     * Confie le fichier à une application du téléphone. En cas d'échec, propose
     * « Ouvrir en tant que… » au lieu de laisser l'utilisateur devant un écran inerte.
     */
    fun openExternally(context: Context, item: FileItem) {
        // Un fichier disparu doit donner un message clair, pas la proposition
        // « Ouvrir en tant que… » dont aucune option ne pourrait fonctionner.
        if (!item.file.exists()) { message = "Ce fichier n'existe plus"; return }
        // allowGenericFallback = false : ici, et seulement ici, il y a « Ouvrir en
        // tant que… » derrière l'échec.
        val error = ShareUtil.openOrExplain(context, item.file, allowGenericFallback = false)
        if (error != null) openAsTarget = item
    }

    /**
     * Extrait une archive dans un dossier neuf à son nom, à côté d'elle ou dans
     * [destination]. Tout le contrôle (chemins, liens, place, mémoire) est dans [Archives].
     */
    fun extractArchive(item: FileItem, password: CharArray? = null, destination: File? = null) {
        val source = item.file
        val parent = destination ?: source.parentFile ?: File(currentPath)
        runByteOperation("Extraction") { report, cancelled ->
            try {
                val r = Archives.extract(
                    source, parent, password, isCancelled = cancelled,
                    onOutputCreated = { prefs.extractionEnCours = it.absolutePath }
                ) { n, d, t -> report(n, d, t) }
                message = buildString {
                    append("Extrait dans « ${r.output.name} »")
                    append(" · ${r.files} fichier${if (r.files > 1) "s" else ""}")
                    // Dit, sans cacher : un lien ignoré est un fichier qui manque.
                    if (r.skipped > 0) append(" · ${r.skipped} lien(s) ignoré(s)")
                }
                // Extraite ailleurs : on y emmène l'utilisateur, sinon il la chercherait.
                if (destination != null) withContext(Dispatchers.Main) { openPath(parent.absolutePath) }
            } catch (e: Exception) {
                message = Archives.describe(e)
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    // ==================================================================
    // Favoris
    // ==================================================================

    fun isFavorite(path: String) = favorites.any { it.path == path }

    fun toggleFavorite(item: FileItem) {
        favorites = if (isFavorite(item.path)) {
            favorites.filterNot { it.path == item.path }
        } else {
            favorites + FavoriteEntry(item.path, item.name, item.isDirectory, System.currentTimeMillis())
        }
        prefs.saveFavorites(favorites)
        refreshFavoriteStats()
        message = if (isFavorite(item.path)) "Ajouté aux favoris" else "Retiré des favoris"
    }

    fun addSelectionToFavorites() {
        val paths = selected.toList()
        clearSelection()
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                paths.map { File(it) }.filter { it.exists() }
                    .map { FavoriteEntry(it.absolutePath, it.name, it.isDirectory, System.currentTimeMillis()) }
            }
            val known = favorites.mapTo(HashSet()) { it.path }
            val add = found.filterNot { it.path in known }
            favorites = favorites + add
            prefs.saveFavorites(favorites)
            refreshFavoriteStats()
            message = "${add.size} favori(s) ajouté(s)"
        }
    }

    fun removeFavorite(path: String) {
        favorites = favorites.filterNot { it.path == path }
        prefs.saveFavorites(favorites)
        refreshFavoriteStats()
    }

    fun openFavorite(context: Context, fav: FavoriteEntry) {
        val f = File(fav.path)
        if (!f.exists()) { message = "Ce raccourci ne pointe plus vers rien"; return }
        // Passe par openFile pour bénéficier des traitements particuliers (APK,
        // archive, texte) au lieu d'envoyer directement au sélecteur système.
        if (f.isDirectory) openPath(f.absolutePath) else openFile(context, FileItem.from(f))
    }

    // ==================================================================
    // Coffre-fort
    // ==================================================================

    fun reloadVault() {
        vaultUnlocked = vault.isUnlocked && !vaultClosing
        vaultConfigured = vault.isConfigured
        vaultEntries = if (vaultUnlocked) vault.loadIndex() else emptyList()
    }

    fun changeVaultCode(old: String, new: String, onDone: (String?) -> Unit) {
        vaultWork {
            val res = withContext(Dispatchers.IO) { vault.changePassword(old.toCharArray(), new.toCharArray()) }
            if (res.isSuccess) message = "Code du coffre changé"
            onDone(res.exceptionOrNull()?.message)
        }
    }

    // ---- Verrouillage automatique ----
    //
    // Le coffre restait ouvert jusqu'à la fermeture de l'application, qu'Android peut garder
    // des jours en mémoire. Il se referme après une minute hors de l'application : le temps
    // d'aller coller un texte ou de regarder une photo, pas celui de prêter son téléphone.

    private var vaultLockJob: Job? = null
    private var hiddenSince = 0L

    /** Fermé à l'écran, mais l'opération en cours a encore besoin de la clé : oubliée dès sa fin. */
    private var vaultClosing = false

    fun onAppHidden() {
        // Noté même coffre fermé : on peut partir pendant le calcul de la clé, il s'ouvrira derrière.
        hiddenSince = android.os.SystemClock.elapsedRealtime()
        vaultLockJob?.cancel()
        vaultLockJob = viewModelScope.launch {
            delay(VAULT_LOCK_DELAY)
            closeVaultAfterAbsence()
            delay(VAULT_COPY_DELAY)
            withContext(Dispatchers.IO) { vault.clearOpenCache() }
        }
    }

    fun onAppShown() {
        vaultLockJob?.cancel()
        vaultLockJob = null
        // Android fige les applications en arrière-plan, minuteurs compris : le temps passé
        // dehors est recompté au retour.
        val away = android.os.SystemClock.elapsedRealtime() - hiddenSince
        if (hiddenSince > 0 && away >= VAULT_LOCK_DELAY) {
            closeVaultAfterAbsence()
            viewModelScope.launch(Dispatchers.IO) { vault.clearOpenCache() }
        }
        hiddenSince = 0L
    }

    private fun closeVaultAfterAbsence() {
        if (!vault.isUnlocked) return
        vaultSelected = emptySet()
        if (!operationRunning) { vault.lock(); reloadVault(); return }
        vaultClosing = true
        reloadVault()
        viewModelScope.launch {
            Operation.job?.join()
            // Rouvert entre-temps avec le code : on n'y touche plus.
            if (vaultClosing) { vaultClosing = false; vault.lock(); reloadVault() }
        }
    }

    fun setupVault(password: String, onDone: (Boolean) -> Unit) = vaultWork {
        if (vault.isConfigured) return@vaultWork
        val ok = withContext(Dispatchers.IO) { vault.setup(password.toCharArray()).isSuccess }
        reloadVault()
        message = if (ok) "Coffre-fort créé" else "Création impossible"
        if (ok) consumePendingImport()
        onDone(ok)
    }

    fun unlockVault(password: String, onDone: (Boolean) -> Unit) = vaultWork {
        val ok = withContext(Dispatchers.IO) { vault.unlockWithPassword(password.toCharArray()) }
        if (ok) vaultClosing = false
        reloadVault()
        if (ok) consumePendingImport()
        onDone(ok)
    }

    /**
     * Le calcul de la clé dure un moment, sans rien montrer : on appuyait une seconde fois. À la
     * création, ce second appui fabriquait une nouvelle clé, et ce qui venait d'être chiffré avec
     * la première ne s'ouvrait plus jamais.
     */
    var vaultBusy by mutableStateOf(false)
        private set

    private fun vaultWork(block: suspend () -> Unit) {
        if (vaultBusy) return
        vaultBusy = true
        viewModelScope.launch { try { block() } finally { vaultBusy = false } }
    }

    fun onVaultUnlockedByBiometrics() {
        vaultClosing = false
        reloadVault()
        consumePendingImport()
    }

    fun lockVault() {
        if (operationRunning) {
            message = "Impossible de verrouiller pendant une opération"
            return
        }
        vault.lock()
        vault.clearOpenCache()
        reloadVault()
        vaultSelected = emptySet()
    }

    fun toggleVaultSelect(id: String) {
        vaultSelected = if (vaultSelected.contains(id)) vaultSelected - id else vaultSelected + id
    }

    fun clearVaultSelection() { vaultSelected = emptySet() }

    fun selectAllVault() { vaultSelected = vaultEntries.map { it.id }.toSet() }

    /** Depuis le navigateur : déplace la sélection vers le coffre. */
    fun moveSelectionToVault() {
        val paths = selected.toList()
        if (paths.isEmpty()) return
        clearSelection()
        if (!vault.isUnlocked) {
            pendingVaultImport = paths
            screen = Screen.VAULT
            message = "Déverrouillez le coffre pour terminer le transfert"
            return
        }
        importToVault(paths)
    }

    private fun consumePendingImport() {
        val paths = pendingVaultImport
        if (paths.isNotEmpty()) {
            pendingVaultImport = emptyList()
            importToVault(paths)
        }
    }

    fun cancelPendingImport() { pendingVaultImport = emptyList() }

    private fun importToVault(paths: List<String>) {
        // Au premier plan et annulable, comme une copie : un film de 4 Go prend des minutes.
        runByteOperation("Chiffrement vers le coffre") { report, cancelled ->
            // Sans les noms : la notification s'affiche aussi sur l'écran verrouillé.
            val res = vault.importFiles(paths.map { File(it) }, cancelled) { _, d, t -> report("", d, t) }
            reloadVault()
            reload()
            if (cancelled()) message = "Annulé : ${res.succeeded} élément(s) protégé(s), les autres n'ont pas bougé" + firstOf(res.failed)
            else resultMessage(res, "protégé(s)")
        }
    }

    fun restoreVaultSelection(destination: String) {
        val ids = vaultSelected
        if (ids.isEmpty()) return
        val dest = File(destination)
        runByteOperation("Restauration depuis le coffre") { report, cancelled ->
            val list = vaultEntries.filter { ids.contains(it.id) }
            val res = vault.restoreEntries(list, dest, cancelled) { _, d, t -> report("", d, t) }
            reloadVault()
            clearVaultSelection()
            if (cancelled()) message = "Annulé : ${res.succeeded} élément(s) restauré(s), les autres sont restés dans le coffre" + firstOf(res.failed)
            else resultMessage(res, "restauré(s) dans ${StorageRepo.labelOf(dest.path, volumes)}")
        }
    }

    fun deleteVaultSelection() {
        val ids = vaultSelected
        if (ids.isEmpty()) return
        runOperation("Suppression") { _ ->
            vault.deleteEntries(ids)
            reloadVault()
            clearVaultSelection()
            message = "${ids.size} élément(s) supprimé(s) définitivement"
        }
    }

    fun openVaultEntry(context: Context, entry: VaultEntry) {
        runByteOperation("Déchiffrement") { report, cancelled ->
            var done = 0L
            openCopy(context, cancelled) { vault.decryptToCache(entry, cancelled) { done += it; report("", done, entry.size) } }
        }
    }

    /**
     * Fait une copie pour une autre application, puis l'ouvre. C'est une opération comme une autre :
     * l'attente qui la précédait n'avait pas de bouton, et un film de 4 Go touché par erreur bloquait
     * l'écran jusqu'au bout.
     */
    private suspend fun openCopy(context: Context, cancelled: () -> Boolean, copy: () -> Result<File>) {
        val res = copy()
        if (cancelled()) { res.onSuccess { it.delete() }; return }
        res.fold(
            { withContext(Dispatchers.Main) { ShareUtil.open(context, it) } },
            { message = "Ouverture impossible : ${it.message}" }
        )
    }

    // ==================================================================
    // Lecteurs réseau
    // ==================================================================

    /** Enregistre puis se connecte : c'est ce que promet le bouton « Se connecter ». */
    fun saveAndConnect(server: SmbServer) {
        val s = if (server.id.isBlank()) server.copy(id = UUID.randomUUID().toString()) else server
        saveServer(s, quiet = false)
        connectServer(s)
    }

    fun saveServer(server: SmbServer, quiet: Boolean = false) {
        val id = server.id.ifBlank { UUID.randomUUID().toString() }
        // Un enregistrement silencieux ne doit jamais recréer un serveur supprimé.
        if (quiet && servers.none { it.id == id }) return
        val s = server.copy(id = id)
        servers = if (servers.any { it.id == id }) servers.map { if (it.id == id) s else it } else servers + s
        prefs.saveServers(servers)
        if (smbServerInUse?.id == id) smbServerInUse = s
        if (!quiet) message = "Lecteur réseau « ${s.label} » enregistré"
    }

    fun deleteServer(id: String) {
        if (smbServerInUse?.id == id) disconnectSmb()
        servers = servers.filterNot { it.id == id }
        prefs.saveServers(servers)
    }

    /** Étape 1 : ouvre la session sur la machine, puis demande la liste des partages. */
    fun connectServer(server: SmbServer) {
        // Sans ce garde-fou, un second appui reconnecterait par-dessus la session
        // qu'un téléchargement en cours est en train d'utiliser.
        if (smbLoading || operationRunning) {
            message = "Connexion déjà en cours"
            return
        }
        val generation = ++smbGeneration
        smbLoading = true
        smbError = null
        smbShares = emptyList()
        smbShareOpen = null
        smbEntries = emptyList()
        smbSelected = emptySet()
        smbPath = ""
        screen = Screen.NETWORK
        smbLastAttempt = server
        smbJob?.cancel()
        smbJob = viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                smb.connect(server).mapCatching { smb.listShares().getOrThrow() }
            }
            if (generation != smbGeneration) return@launch
            smbLoading = false
            syncSmbFlags()
            res.fold(
                { shares ->
                    smbServerInUse = server
                    smbShares = shares
                    if (shares.isEmpty()) {
                        smbError = "Connexion réussie, mais aucun dossier partagé n'est publié " +
                            "par ${server.host}. Partagez un dossier sur la machine, puis réessayez."
                    }
                },
                {
                    smbError = friendlySmbError(it)
                    smbServerInUse = null
                }
            )
        }
    }

    /** Traduit les échecs SMB les plus courants en langage compréhensible. */
    private fun friendlySmbError(e: Throwable): String {
        val raw = (e.message ?: e.toString())
        val lower = raw.lowercase()
        return when {
            lower.contains("logon_failure") || lower.contains("access_denied") ||
                lower.contains("password") ->
                "Identifiant ou mot de passe refusé par la machine. Avec un compte Microsoft, " +
                    "saisissez l'adresse e-mail complète."
            lower.contains("failed to connect") || lower.contains("timed out") ||
                lower.contains("timeout") || lower.contains("ehostunreach") ||
                lower.contains("enetunreach") || lower.contains("no route to host") ->
                "Aucune réponse de la machine sur le port du partage. Rien n'écoute à cette " +
                    "adresse : le pare-feu bloque, le partage de fichiers est désactivé, " +
                    "la machine est en veille, ou l'adresse IP n'est pas la bonne."
            lower.contains("connection refused") || lower.contains("econnrefused") ->
                "Connexion refusée : la machine est joignable, mais le service de partage de " +
                    "fichiers n'est pas démarré."
            lower.contains("econnreset") || lower.contains("connection reset") ->
                "La machine a coupé la connexion. Version de SMB trop ancienne, ou " +
                    "restriction de sécurité côté serveur."
            lower.contains("unknown host") || lower.contains("unresolved") ->
                "Adresse introuvable sur le réseau."
            lower.contains("account_restriction") || lower.contains("account_disabled") ->
                "Ce compte n'a pas le droit de se connecter au partage (compte sans mot de passe ?)."
            lower.contains("bad_network_name") ->
                "Ce nom de partage n'existe pas sur la machine. Revenez à la liste et " +
                    "choisissez un partage réellement publié par le serveur."
            else -> raw
        }
    }

    /** Étape 2 : ouvre un des partages listés. */
    fun openSmbShare(share: SmbShare) {
        if (smbLoading) return
        val generation = smbGeneration
        smbLoading = true
        smbJob?.cancel()
        smbJob = viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { smb.openShare(share.name) }
            if (generation != smbGeneration) return@launch
            smbLoading = false
            syncSmbFlags()
            res.fold(
                {
                    smbShareOpen = share.name
                    smbPath = ""
                    smbSelected = emptySet()
                    smbError = null
                    // Mémorise le dernier partage utilisé, sans ressusciter un serveur supprimé.
                    smbServerInUse?.let { srv ->
                        if (srv.share != share.name && servers.any { it.id == srv.id }) {
                            saveServer(srv.copy(share = share.name), quiet = true)
                        }
                    }
                    reloadSmb()
                },
                {
                    // Message transitoire : effacer smbError effacerait la liste des partages,
                    // et l'utilisateur n'aurait plus aucun moyen d'en choisir un autre.
                    message = friendlySmbError(it)
                    // Un partage mémorisé qui a disparu ne doit pas rester accroché au serveur.
                    smbServerInUse?.let { srv ->
                        if (srv.share == share.name) saveServer(srv.copy(share = ""), quiet = true)
                    }
                }
            )
        }
    }

    /** Revient à la liste des partages sans fermer la session. */
    fun backToSmbShares() {
        // Une lecture en cours laissait la roue tourner sans fin sur la liste des partages.
        smbJob?.cancel()
        smbLoading = false
        smbShareOpen = null
        smbEntries = emptyList()
        smbSelected = emptySet()
        smbPath = ""
        smbError = null
        // La fermeture d'un arbre SMB envoie un TREE_DISCONNECT : jamais sur le fil principal,
        // sinon l'exception est avalée et le partage reste en cache, définitivement mort.
        viewModelScope.launch {
            withContext(Dispatchers.IO) { smb.closeShare() }
            syncSmbFlags()
        }
    }

    fun reloadSmb() {
        if (!smb.isConnected) { syncSmbFlags(); return }
        val generation = smbGeneration
        val requested = smbPath
        val place = smbPlace
        // Dès maintenant, et pas à l'arrivée de la réponse : « Tout sélectionner » cochait, pendant
        // l'attente, les noms du dossier précédent.
        if (place != smbListedPlace) smbEntries = emptyList()
        smbListedPlace = place
        smbLoading = true
        smbJob?.cancel()
        smbJob = viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { smb.list(requested, showHidden, sortField, sortAscending) }
            }
            if (generation != smbGeneration || requested != smbPath) return@launch
            smbLoading = false
            res.fold({ smbEntries = it; smbError = null }, {
                val why = if (it.message.orEmpty().contains("ACCESS_DENIED", ignoreCase = true))
                    "Ce compte n'a pas accès à ce dossier." else friendlySmbError(it)
                if (smbEntries.isEmpty()) smbError = why else message = why
            })
        }
    }

    fun openSmbFolder(name: String) {
        smbPath = if (smbPath.isBlank()) name else "$smbPath\\$name"
        positions.forget("$smbPlace|")
        smbSelected = emptySet()
        reloadSmb()
    }

    /** Dossier distant ouvert, pour retenir la position de sa liste. */
    val smbPlace: String get() = "smb|${smbServerInUse?.id}|$smbShareOpen|$smbPath"

    /** Remonte d'un cran : dossier → racine du partage → liste des partages → accueil. */
    fun smbUp(): Boolean {
        if (smbSelected.isNotEmpty()) { smbSelected = emptySet(); return true }
        if (smbShareOpen != null) {
            if (smbPath.isBlank()) backToSmbShares() else {
                smbPath = smbPath.substringBeforeLast('\\', "")
                reloadSmb()
            }
            return true
        }
        disconnectSmb()
        return false
    }

    fun disconnectSmb() {
        smbGeneration++
        smbJob?.cancel()
        smbServerInUse = null
        smbShares = emptyList()
        smbShareOpen = null
        smbEntries = emptyList()
        smbPath = ""
        smbSelected = emptySet()
        smbError = null
        smbLoading = false
        viewModelScope.launch {
            withContext(Dispatchers.IO) { smb.disconnect() }
            syncSmbFlags()
        }
    }

    fun toggleSmbSelect(name: String) {
        smbSelected = if (smbSelected.contains(name)) smbSelected - name else smbSelected + name
    }

    fun selectAllSmb() { smbSelected = smbEntries.map { it.name }.toSet() }

    fun clearSmbSelection() { smbSelected = emptySet() }

    /** Télécharge la sélection distante vers un dossier local. */
    fun downloadSmbSelection(destination: String) {
        val base = smbPath
        val dest = File(destination)
        transfer(
            "Téléchargement depuis le lecteur réseau", selectedSmb(), "téléchargé(s) dans ${StorageRepo.labelOf(dest.path, volumes)}",
            nameOf = { it.name }, after = ::clearSmbSelection, isFolder = { it.isDirectory }
        ) { item, cancelled, onFile ->
            dest.mkdirs()
            smb.downloadRecursive(smbJoin(base, item.name), item.isDirectory, dest, cancelled, onFile)
        }
    }

    private fun selectedSmb(): List<RemoteItem> = smbEntries.filter { it.name in smbSelected }

    /**
     * Le dossier est retenu au départ d'une opération, jamais relu en route : changer de dossier
     * pendant une suppression faisait effacer la suite dans le dossier parent.
     */
    private fun smbJoin(base: String, name: String) = if (base.isBlank()) name else "$base\\$name"

    /** Envoie des fichiers locaux vers le dossier distant courant. */
    fun uploadToSmb(localPaths: List<String>) {
        if (localPaths.isEmpty()) return
        if (!smb.isConnected) {
            syncSmbFlags()
            message = "Lecteur réseau déconnecté : reconnectez-le, puis recommencez"
            return
        }
        val base = smbPath
        transfer(
            "Envoi vers le lecteur réseau", localPaths.map { File(it) }, "envoyé(s)",
            nameOf = { it.name }, after = ::reloadSmb, isFolder = { it.isDirectory }
        ) { file, cancelled, onFile -> smb.uploadRecursive(file, base, cancelled, onFile) }
    }

    fun deleteSmbSelection() {
        val base = smbPath
        transfer(
            "Suppression distante", selectedSmb(), "supprimé(s)",
            nameOf = { it.name }, after = { clearSmbSelection(); reloadSmb() }
        ) { item, _, _ -> smb.delete(smbJoin(base, item.name), item.isDirectory) }
    }

    fun renameSmb(name: String, newName: String) {
        val item = smbEntries.firstOrNull { it.name == name } ?: return
        val remote = smbJoin(smbPath, name)
        runOperation("Renommage distant") { _ ->
            smb.rename(remote, newName, item.isDirectory)
                .onSuccess { message = "Renommé en « $newName »" }
                .onFailure { message = "Renommage impossible : ${it.message}" }
            clearSmbSelection()
            reloadSmb()
        }
    }

    fun createSmbFolder(name: String) {
        val remote = smbJoin(smbPath, name)
        runOperation("Création du dossier distant") { _ ->
            smb.mkdir(remote).onFailure { message = "Création impossible : ${it.message}" }
            reloadSmb()
        }
    }

    // ==================================================================
    // Espace favoris
    // ==================================================================

    /**
     * Métadonnées des favoris relevées une seule fois, hors du fil principal.
     * Interroger le disque pendant la composition bloquerait l'affichage dès qu'un
     * raccourci pointe vers une carte SD retirée ou un montage réseau endormi.
     */
    var favoriteStats by mutableStateOf<Map<String, FavStat>>(emptyMap())
        private set

    fun refreshFavoriteStats() {
        val snapshot = favorites
        viewModelScope.launch {
            val stats = withContext(Dispatchers.IO) {
                snapshot.associate { fav ->
                    val f = File(fav.path)
                    val exists = f.exists()
                    fav.path to FavStat(
                        exists = exists,
                        size = if (exists && !fav.isDirectory) f.length() else 0L,
                        lastModified = if (exists) f.lastModified() else 0L
                    )
                }
            }
            favoriteStats = stats
        }
    }

    fun statOf(fav: FavoriteEntry): FavStat? = favoriteStats[fav.path]

    /** Favoris triés selon le réglage courant, dossiers d'abord. */
    val sortedFavorites: List<FavoriteEntry>
        get() {
            val stats = favoriteStats
            val cmp = when (sortField) {
                SortField.NAME -> compareBy<FavoriteEntry> { it.name.lowercase() }
                SortField.SIZE -> compareBy<FavoriteEntry> { stats[it.path]?.size ?: 0L }
                SortField.DATE -> compareBy<FavoriteEntry> { it.addedAt }
            }
            val ordered = if (sortAscending) cmp else cmp.reversed()
            return favorites.sortedWith(
                if (foldersFirst) compareByDescending<FavoriteEntry> { it.isDirectory }.then(ordered)
                else ordered
            )
        }

    /** Ouvre le dossier qui contient le favori, plutôt que le favori lui-même. */
    fun openFavoriteLocation(fav: FavoriteEntry) {
        val parent = File(fav.path).parentFile
        if (parent == null || !parent.isDirectory) { message = "Emplacement introuvable"; return }
        openPath(parent.absolutePath)
        selected = setOf(fav.path)
        revealPath = fav.path
    }

    fun removeBrokenFavorites() {
        viewModelScope.launch {
            val before = favorites.size
            val kept = withContext(Dispatchers.IO) { favorites.filter { File(it.path).exists() } }
            favorites = kept
            prefs.saveFavorites(kept)
            refreshFavoriteStats()
            val removed = before - kept.size
            message = if (removed == 0) "Aucun raccourci cassé"
            else "$removed raccourci(s) cassé(s) retiré(s)"
        }
    }

    // ==================================================================
    // Espaces cloud
    // ==================================================================

    /** Enregistre un dossier cloud choisi dans le sélecteur système. */
    fun addCloudRoot(treeUri: Uri) {
        if (!cloud.persist(treeUri)) {
            message = "Autorisation refusée par le fournisseur cloud"
            return
        }
        val uriString = treeUri.toString()
        if (cloudRoots.any { it.treeUri == uriString }) {
            message = "Ce dossier est déjà connecté"
            return
        }
        val root = CloudRoot(
            id = UUID.randomUUID().toString(),
            label = cloud.guessLabel(treeUri),
            treeUri = uriString,
            addedAt = System.currentTimeMillis()
        )
        cloudRoots = cloudRoots + root
        prefs.saveCloudRoots(cloudRoots)
        message = "« ${root.label} » connecté"
    }

    fun renameCloudRoot(id: String, label: String) {
        cloudRoots = cloudRoots.map { if (it.id == id) it.copy(label = label) else it }
        prefs.saveCloudRoots(cloudRoots)
    }

    fun removeCloudRoot(id: String) {
        cloudRoots.firstOrNull { it.id == id }?.let { cloud.release(Uri.parse(it.treeUri)) }
        cloudRoots = cloudRoots.filterNot { it.id == id }
        prefs.saveCloudRoots(cloudRoots)
        if (cloudRootInUse?.id == id) {
            cloudRootInUse = null
            cloudEntries = emptyList()
            cloudStack = emptyList()
        }
    }

    fun openCloudRoot(root: CloudRoot) {
        cloudRootInUse = root
        cloudError = null
        cloudSelected = emptySet()
        screen = Screen.CLOUD
        val uri = Uri.parse(root.treeUri)
        val rootId = runCatching { cloud.rootDocumentId(uri) }.getOrNull()
        if (rootId == null) {
            cloudError = "Dossier inaccessible — reconnectez-le depuis l'accueil"
            cloudStack = emptyList()
            return
        }
        cloudStack = listOf(rootId to root.label)
        reloadCloud()
    }

    private var cloudJob: Job? = null
    private var cloudListedPlace = ""

    fun reloadCloud() {
        val root = cloudRootInUse ?: return
        val current = cloudStack.lastOrNull() ?: return
        // Même garde-fou que pour le stockage local : un listage lent ne doit pas
        // écraser le contenu d'un dossier ouvert entre-temps.
        cloudJob?.cancel()
        // Et la liste du dossier quitté part tout de suite : « Tout sélectionner » puis « Supprimer »,
        // touchés pendant l'attente, effaçaient son contenu.
        if (cloudPlace != cloudListedPlace) { cloudEntries = emptyList(); cloudSelected = emptySet() }
        cloudListedPlace = cloudPlace
        cloudLoading = true
        cloudJob = viewModelScope.launch {
            val requested = current.first
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    cloud.list(Uri.parse(root.treeUri), requested, showHidden, sortField, sortAscending)
                }
            }
            if (requested != cloudStack.lastOrNull()?.first) return@launch
            cloudLoading = false
            res.fold(
                { cloudEntries = it; cloudError = null },
                { cloudError = it.message ?: "Lecture impossible"; cloudEntries = emptyList() }
            )
        }
    }

    fun openCloudFolder(item: CloudItem) {
        cloudStack = cloudStack + (item.documentId to item.name)
        positions.forget("$cloudPlace|")
        cloudSelected = emptySet()
        reloadCloud()
    }

    val cloudPlace: String get() = "cloud|${cloudRootInUse?.id}|" + cloudStack.joinToString("/") { it.first }

    /** Remonte d'un cran ; renvoie faux si l'on était déjà à la racine. */
    fun cloudUp(): Boolean {
        if (cloudSelected.isNotEmpty()) { cloudSelected = emptySet(); return true }
        if (cloudStack.size <= 1) return false
        cloudStack = cloudStack.dropLast(1)
        reloadCloud()
        return true
    }

    fun cloudJumpTo(index: Int) {
        if (index < 0 || index >= cloudStack.size) return
        cloudStack = cloudStack.take(index + 1)
        cloudSelected = emptySet()
        reloadCloud()
    }

    fun toggleCloudSelect(id: String) {
        cloudSelected = if (cloudSelected.contains(id)) cloudSelected - id else cloudSelected + id
    }

    fun selectAllCloud() { cloudSelected = cloudEntries.map { it.documentId }.toSet() }

    fun clearCloudSelection() { cloudSelected = emptySet() }

    fun openCloudFile(context: Context, item: CloudItem) {
        val root = cloudRootInUse ?: return
        runByteOperation("Téléchargement") { report, cancelled ->
            openCopy(context, cancelled) {
                val base = File(context.cacheDir, "cloud_open").apply { mkdirs() }
                // Chaque ouverture reçoit son propre sous-dossier : purger le dossier
                // commun supprimerait le fichier qu'une autre application est en train
                // d'ouvrir. On ne nettoie que les copies vieilles de plus de 10 minutes.
                val cutoff = System.currentTimeMillis() - 10 * 60 * 1000
                base.listFiles()?.forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
                val dir = File(base, UUID.randomUUID().toString()).apply { mkdirs() }
                cloud.downloadRecursive(Uri.parse(root.treeUri), item, dir, cancelled) { report(it, 0, 0) }
            }
        }
    }

    fun downloadCloudSelection(destination: String) {
        val root = cloudRootInUse ?: return
        val ids = cloudSelected
        if (ids.isEmpty()) return
        val items = cloudEntries.filter { ids.contains(it.documentId) }
        val dest = File(destination)
        transfer(
            "Téléchargement depuis le cloud", items, "récupéré(s) dans ${StorageRepo.labelOf(dest.path, volumes)}",
            nameOf = { it.name }, after = ::clearCloudSelection, isFolder = { it.isDirectory }
        ) { item, cancelled, onFile -> cloud.downloadRecursive(Uri.parse(root.treeUri), item, dest, cancelled, onFile) }
    }

    /** Dossier cloud qui recevra un envoi, ou null si aucun espace n'est ouvert. */
    val cloudUploadTargetName: String?
        get() = if (cloudRootInUse == null) null
        else cloudStack.lastOrNull()?.second ?: cloudRootInUse?.label

    /** Envoie des fichiers ou dossiers locaux dans le dossier cloud affiché. */
    fun uploadToCloud(localPaths: List<String>) {
        val root = cloudRootInUse ?: run { message = "Aucun espace cloud ouvert"; return }
        // Repli sur la racine si la pile est vide, plutôt qu'un abandon silencieux.
        val parent = cloudStack.lastOrNull()?.first
            ?: runCatching { cloud.rootDocumentId(Uri.parse(root.treeUri)) }.getOrElse {
                message = "Espace cloud indisponible — reconnectez-le"
                return
            }
        transfer(
            "Envoi vers le cloud", localPaths.map { File(it) }, "envoyé(s)",
            nameOf = { it.name }, after = ::reloadCloud, isFolder = { it.isDirectory }
        ) { file, cancelled, onFile -> cloud.uploadRecursive(Uri.parse(root.treeUri), parent, file, cancelled, onFile) }
    }

    /** Importe des fichiers choisis un à un dans le sélecteur système. */
    fun importCloudUris(uris: List<Uri>, destination: String) {
        val dest = File(destination)
        transfer(
            "Import depuis le cloud", uris, "importé(s) dans ${StorageRepo.labelOf(dest.path, volumes)}",
            nameOf = { cloud.displayName(it) ?: "document" }
        ) { uri, cancelled, _ -> cloud.importUri(uri, dest, cancelled) }
    }

    fun createCloudFolder(name: String) {
        val root = cloudRootInUse ?: return
        val parent = cloudStack.lastOrNull()?.first ?: return
        runOperation("Création du dossier") { _ ->
            cloud.createFolder(Uri.parse(root.treeUri), parent, name)
                .onFailure { message = "Création impossible : ${it.message}" }
            reloadCloud()
        }
    }

    fun renameCloud(documentId: String, newName: String) {
        val root = cloudRootInUse ?: return
        runOperation("Renommage") { _ ->
            cloud.rename(Uri.parse(root.treeUri), documentId, newName)
                .onSuccess { message = "Renommé en « $newName »" }
                .onFailure { message = "Renommage impossible : ${it.message}" }
            clearCloudSelection()
            reloadCloud()
        }
    }

    fun deleteCloudSelection() {
        val root = cloudRootInUse ?: return
        transfer(
            "Suppression dans le cloud", cloudEntries.filter { it.documentId in cloudSelected }, "supprimé(s)",
            nameOf = { it.name }, after = { clearCloudSelection(); reloadCloud() }
        ) { item, _, _ -> cloud.delete(Uri.parse(root.treeUri), item.documentId) }
    }

    // ==================================================================
    // Catégories
    // ==================================================================

    private var categoryJob: Job? = null
    private var scannedAt = 0L

    /**
     * Recense les images, vidéos et documents de tout l'appareil.
     * Opération longue (index multimédia + parcours des volumes) : toujours en arrière-plan.
     */
    fun scanCategories(force: Boolean = false) {
        if (!hasStorageAccess) return
        // Une analyse couvre toutes les catégories : en ouvrir une autre n'a pas à la recommencer.
        if (!force && (categoriesScanned || categoriesLoading)) return
        categoryJob?.cancel()
        categoriesLoading = true
        categoryJob = viewModelScope.launch {
            // La racine « / » est exclue : la parcourir entraînerait /proc, /sys et les
            // liens symboliques du système, pour des minutes d'analyse et rien d'utile.
            val roots = volumes.map { it.path }.filterNot { it == "/" }
                .ifEmpty { listOf("/storage/emulated/0") }
            val hidden = showHidden
            try {
                val result = withContext(Dispatchers.IO) {
                    val scope = this
                    MediaRepository.scan(ctx, roots, hidden) { scope.isActive }
                }
                categoryCache = result
                // L'index d'Android garde un moment les fichiers supprimés, et d'autres ont pu
                // l'être pendant l'analyse : ils revenaient dans la liste.
                pruneCategoryCache()
                categoriesScanned = true
                scannedAt = android.os.SystemClock.elapsedRealtime()
                categoriesLoading = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                categoriesLoading = false
                message = "Analyse impossible : ${e.message ?: "erreur"}"
            }
        }
    }

    fun openCategory(cat: MediaCategory) {
        categoryInUse = cat
        categoryFolder = null
        positions.forget("cat|$cat|")
        screen = Screen.CATEGORY
        clearSelection()
        searchQuery = ""
        searchActive = false
        // Une photo prise depuis la dernière analyse doit y être. L'ancienne liste reste affichée
        // en attendant, sans ce qui a été supprimé ailleurs.
        val old = categoriesScanned && !categoriesLoading &&
            android.os.SystemClock.elapsedRealtime() - scannedAt > SCAN_MAX_AGE
        scanCategories(force = old)
        pruneCategoryCache()
    }

    // ==================================================================
    // Utilitaires internes
    // ==================================================================

    var operationRunning: Boolean
        get() = Operation.running
        private set(v) { Operation.running = v }

    // ==================================================================
    // Partage réseau (serveur web pour le PC + transferts entre appareils)
    // ==================================================================

    /**
     * Le dépôt vit dans l'Application, pas ici : le serveur doit continuer à répondre
     * quand l'écran est fermé, et le service de premier plan doit désigner la même
     * instance. Le ViewModel ne fait qu'en refléter l'état pour Compose.
     */
    private val share: ShareRepository get() = (getApplication() as FmApplication).share

    var shareState by mutableStateOf(ShareState.STOPPED)
        private set
    /** En pause faute de réseau : éteint en apparence, mais il peut repartir de lui-même. */
    var shareSuspended by mutableStateOf(false)
        private set
    var shareUrl by mutableStateOf<String?>(null)
        private set
    var shareCode by mutableStateOf<String?>(null)
        private set
    var shareError by mutableStateOf<String?>(null)
    var shareQr by mutableStateOf<android.graphics.Bitmap?>(null)
        private set
    var shareConfig by mutableStateOf(ShareConfig())
        private set
    var sharePeers by mutableStateOf<List<SharePeer>>(emptyList())
        private set
    var shareScanning by mutableStateOf(false)
        private set
    var shareTransfers by mutableStateOf<List<ShareTransfer>>(emptyList())
        private set
    var shareIncomingOffer by mutableStateOf<ShareOffer?>(null)
    var shareSending by mutableStateOf(false)
        private set

    /** Adresses des navigateurs vus dans les cinq dernières minutes. */
    private val webClients = java.util.concurrent.ConcurrentHashMap<String, Long>()
    var shareWebClients by mutableIntStateOf(0)
        private set

    private fun wireShare() {
        share.listener = this
        share.onState = { state, error ->
            viewModelScope.launch(Dispatchers.Main) {
                shareState = state
                shareError = error
                refreshShareAddress()
            }
        }
        share.onTransfer = {
            viewModelScope.launch(Dispatchers.Main) {
                shareTransfers = share.transferList()
            }
        }
        // Celle qui est affichée ne cède la place qu'une fois répondue ou expirée : remplacée sous
        // le doigt, « Accepter » valait pour une autre. [answerShareOffer] enchaîne sur la suivante.
        share.onOffer = {
            viewModelScope.launch(Dispatchers.Main) {
                val waiting = share.pendingOffers()
                if (waiting.none { it.id == shareIncomingOffer?.id }) shareIncomingOffer = waiting.firstOrNull()
            }
        }
        share.onPeers = { list ->
            viewModelScope.launch(Dispatchers.Main) { sharePeers = list }
        }
        share.onWebClient = { address ->
            webClients[address] = System.currentTimeMillis()
            viewModelScope.launch(Dispatchers.Main) {
                val cutoff = System.currentTimeMillis() - 5 * 60_000
                webClients.entries.removeAll { it.value < cutoff }
                shareWebClients = webClients.size
            }
        }
        shareConfig = share.config
        shareState = share.state
        shareTransfers = share.transferList()
        refreshShareAddress()
    }

    /** Détache les rappels : voir [onCleared]. */
    private fun unwireShare() {
        if (share.listener !== this) return
        share.listener = null
        share.onState = { _, _ -> }
        share.onTransfer = {}
        share.onOffer = {}
        share.onPeers = {}
        share.onWebClient = {}
    }

    fun refreshShare() {
        shareConfig = share.config
        shareState = share.state
        shareTransfers = share.transferList()
        // Une proposition arrivée pendant que l'application était en arrière-plan doit
        // réapparaître au retour : sans cela, l'expéditeur attendait quatre-vingt-dix
        // secondes pour rien.
        if (shareIncomingOffer == null) shareIncomingOffer = share.pendingOffers().firstOrNull()
        refreshShareAddress()
        if (shareState == ShareState.RUNNING) scanPeers()
    }

    private fun refreshShareAddress() {
        shareSuspended = share.suspended
        val url = if (share.state == ShareState.RUNNING) share.url() else null
        val changed = url != null && url != shareUrl
        shareUrl = url
        shareCode = share.accessCode
        if (url == null) { shareQr = null; return }
        // Le QR ne se recalcule que lorsque l'adresse bouge. `refreshShare()` est appelée
        // à chaque retour au premier plan : on reproduisait la même image à l'identique,
        // encodage et bitmap de 640×640 compris, plusieurs fois par session.
        if (!changed && shareQr != null) return
        viewModelScope.launch {
            val bmp = withContext(Dispatchers.Default) { QrCode.bitmap(url) }
            shareQr = bmp
        }
    }

    /** Active ou coupe le partage. Le service de premier plan suit l'état. */
    fun toggleShare(context: Context) {
        if (share.state == ShareState.RUNNING || share.suspended) {
            share.stop()
            ShareService.stop(context)
            sharePeers = emptyList()
            webClients.clear()
            shareWebClients = 0
        } else {
            viewModelScope.launch {
                val error = withContext(Dispatchers.IO) { share.start() }
                if (error == null) {
                    ShareService.start(context)
                    scanPeers()
                } else {
                    message = error
                }
                refreshShareAddress()
            }
        }
    }

    /**
     * Efface le journal des transferts. Les transferts en cours restent affichés : le
     * dépôt refuse de les retirer, sans quoi leur progression disparaîtrait sans fin
     * visible.
     */
    fun clearShareTransfers() {
        val removed = share.clearTransfers()
        shareTransfers = share.transferList()
        message = when {
            removed == 0 -> "Aucun transfert terminé à effacer"
            shareTransfers.isEmpty() -> "Historique effacé"
            else -> "Historique effacé ; transfert en cours conservé"
        }
    }

    fun renewShareCode() {
        share.renewCode()
        shareCode = share.accessCode
        message = "Nouveau code généré ; les navigateurs connectés doivent le ressaisir"
    }

    /**
     * Un réglage modifié pendant que le partage tourne peut demander un redémarrage du
     * serveur — mais pas tous.
     *
     * Seuls le port, la racine partagée et l'exigence d'un code touchent à ce qui est
     * décidé à l'ouverture de la socket ; les autorisations, elles, sont relues à chaque
     * requête. Redémarrer pour elles **déconnectait le navigateur du PC** : l'arrêt vide
     * les sessions et le démarrage tire un nouveau code d'accès.
     */
    /** Port, dossier visible ou exigence du code : le serveur redémarre, et coupe les PC connectés. */
    fun restartsShare(config: ShareConfig) = config.port != shareConfig.port ||
        config.rootPath != shareConfig.rootPath || config.requireCode != shareConfig.requireCode

    fun updateShareConfig(context: Context, config: ShareConfig) {
        val needsRestart = restartsShare(config)
        val wasRunning = share.state == ShareState.RUNNING
        share.updateConfig(config)
        shareConfig = config
        if (wasRunning && needsRestart) {
            viewModelScope.launch {
                withContext(Dispatchers.IO) { share.stop() }
                val error = withContext(Dispatchers.IO) { share.start() }
                if (error != null) { message = error; ShareService.stop(context) }
                else ShareService.start(context)
                refreshShareAddress()
            }
        }
    }

    fun scanPeers() {
        if (shareScanning || share.state != ShareState.RUNNING) return
        shareScanning = true
        viewModelScope.launch {
            withContext(Dispatchers.IO) { share.scanPeers() }
            shareScanning = false
        }
    }

    /** Répond à une proposition d'envoi venue d'un autre appareil. */
    fun answerShareOffer(accept: Boolean) {
        val offer = shareIncomingOffer ?: return
        val taken = share.answerOffer(offer.id, accept)
        // Deux appareils peuvent proposer en même temps : on enchaîne au lieu de
        // perdre silencieusement la seconde demande.
        shareIncomingOffer = share.pendingOffers().firstOrNull()
        message = when {
            !accept -> "Transfert refusé"
            taken -> "Réception en cours…"
            else -> "Demande expirée : demandez un nouvel envoi"
        }
    }

    /**
     * Appareil vers lequel l'utilisateur est en train de choisir des fichiers.
     * Le navigateur affiche alors un bandeau et un bouton de validation : c'est le
     * seul chemin qui évite de recopier les fichiers avant de les envoyer.
     */
    var shareSendTarget by mutableStateOf<SharePeer?>(null)
        private set

    fun beginSendTo(peer: SharePeer) {
        shareSendTarget = peer
        val start = android.os.Environment.getExternalStorageDirectory().absolutePath
        openPath(if (currentPath.isBlank()) start else currentPath)
        message = "Sélectionnez les fichiers à envoyer à ${peer.name}"
    }

    fun cancelSendTarget() {
        shareSendTarget = null
        clearSelection()
    }

    fun confirmSendToTarget() {
        val peer = shareSendTarget ?: return
        shareSendTarget = null
        sendSelectionToPeer(peer)
    }

    /** Envoie la sélection courante du navigateur vers un appareil Android. */
    fun sendSelectionToPeer(peer: SharePeer) {
        val paths = selected.toList()
        viewModelScope.launch {
            val files = withContext(Dispatchers.IO) { paths.map { File(it) }.filter { it.isFile } }
            if (files.isEmpty()) message = "Sélectionnez d'abord des fichiers (les dossiers ne sont pas gérés)"
            else sendFilesToPeer(peer, files)
        }
    }

    fun sendFilesToPeer(peer: SharePeer, files: List<File>) {
        if (shareSending) { message = "Un envoi est déjà en cours"; return }
        shareSending = true
        // Tout de suite : à la fin de l'envoi, on a pu en commencer une autre.
        clearSelection()
        message = "Proposition envoyée à ${peer.name}, en attente d'acceptation…"
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) { share.sendFiles(peer, files) }
            shareSending = false
            message = error ?: "${files.size} fichier(s) envoyé(s) à ${peer.name}"
        }
    }

    /**
     * Ouvre le dossier où atterrissent les fichiers reçus.
     *
     * Le chemin est calculé par [ShareConfig.inboxDirectory] et nulle part ailleurs :
     * cet écran et le serveur avaient chacun leur copie du calcul, et rien ne garantissait
     * qu'ils désignent le même dossier.
     */
    fun openShareInbox() {
        val dir = shareConfig.inboxDirectory()
        if (!dir.exists()) dir.mkdirs()
        if (dir.isDirectory) openPath(dir.absolutePath)
        else message = "Dossier de réception introuvable"
    }

    /**
     * Une extraction a-t-elle été interrompue par la mort du processus ? Mise à jour de
     * l'application en cours de route, plantage, système à court de mémoire : le code
     * d'extraction, tué net, n'a pas pu effacer sa sortie partielle. On le fait ici.
     *
     * Seul un nom provisoire ([FileOperations.PARTIAL]) est effacé : personne d'autre que
     * l'extraction n'y a mis quoi que ce soit. Les versions d'avant la 2.7.0 donnaient tout de
     * suite le nom définitif ; ce dossier-là a pu être complété depuis, on le laisse.
     */
    private fun recoverInterruptedExtraction() {
        // ⚠️ Appelée depuis le bloc init (via refreshAccess) : ne lire ici AUCUNE propriété
        // déclarée plus bas dans la classe — `operationRunning` l'était, et la 2.6.0 de
        // test plantait au lancement (NullPointerException sur un State pas encore créé).
        // Un drapeau de niveau fichier, initialisé avant la classe, borne le contrôle à
        // une fois par processus : à ce moment, aucune extraction de CE processus ne peut
        // tourner (il faut l'accès au stockage pour en lancer une, et ce contrôle est le
        // premier à passer quand il est accordé). Plus tard, la sortie d'une extraction en
        // cours ne risque donc pas d'être prise pour un reste.
        if (extractionRecoveryDone) return
        extractionRecoveryDone = true
        val path = prefs.extractionEnCours ?: return
        prefs.extractionEnCours = null
        val partial = File(path)
        if (!partial.exists()) return
        if (!partial.name.endsWith(FileOperations.PARTIAL)) {
            message = "Une extraction a été interrompue : « ${partial.name} » est peut-être incomplet"
            return
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { FileOperations.deleteRecursive(partial) }
            message = "Une extraction a été interrompue (application fermée) : ce qu'elle avait commencé a été retiré"
            refreshCurrentView()
        }
    }

    /** Coût d'un fichier, en octets équivalents, pour le temps restant d'une copie. */
    private val FILE_COST = 1L shl 20

    /** Fichiers traités et à traiter, pour « 1 234 fichiers restants » ; -1 = inconnu. */
    @Volatile private var opFilesDone = -1L
    @Volatile private var opFilesTotal = -1L

    fun cancelOperation() = Operation.cancel()

    /**
     * Opération longue, annulable, accompagnée d'un service de premier plan
     * ([OperationService]) : sans lui, Android fige l'application dès que l'écran s'éteint.
     * [items] : la progression compte des éléments (suppression) et non des octets ;
     * un total nul signifie « inventaire en cours », `done` étant alors le nombre trouvé.
     */
    private fun runByteOperation(
        title: String,
        items: Boolean = false,
        block: suspend (report: (String, Long, Long) -> Unit, cancelled: () -> Boolean) -> Unit
    ) {
        if (operationRunning) {
            message = "Une opération est déjà en cours"
            return
        }
        operationRunning = true
        Operation.cancelRequested = false
        opFilesDone = -1
        opFilesTotal = -1
        val app = getApplication<Application>()
        OperationService.onCancel = Operation::cancel
        OperationService.start(app, title)
        Operation.job = Operation.scope.launch {
            progress = OpProgress(title, indeterminate = true, cancellable = true)
            var lastTick = 0L
            var lastNotif = 0L
            var speed = -1L
            // Vitesse sur les 5 dernières secondes : assez pour lisser, assez court pour
            // suivre le passage des gros fichiers aux petits.
            val samples = ArrayDeque<LongArray>()
            val lock = Any()
            try {
                withContext(Dispatchers.IO) {
                    block({ name, done, total ->
                        // Appelé par plusieurs fils d'écriture à la fois.
                        synchronized(lock) {
                            val now = System.currentTimeMillis()
                            // La dernière étape n'est annoncée qu'une fois : ne pas la sauter.
                            if ((now - lastTick >= 100 || name == Archives.SETTLING) && !Operation.cancelRequested) {
                                lastTick = now
                                var eta = -1L
                                if (!items && total > 0) {
                                    val filesDone = opFilesDone
                                    samples.addLast(longArrayOf(now, done, filesDone))
                                    // On garde toujours un point d'au moins 5 s : après un blocage
                                    // passager du support, la fenêtre ne se réduit pas à 100 ms.
                                    while (samples.size > 2 && now - samples[1][0] >= 5000) samples.removeFirst()
                                    val first = samples.first()
                                    val dt = now - first[0]
                                    if (dt >= 1000 && done < total) {
                                        speed = (done - first[1]).coerceAtLeast(0) * 1000 / dt
                                        // Temps restant en « unités de travail » : les octets, plus
                                        // un forfait par fichier. Créer un fichier coûte ~45 ms quelle
                                        // que soit sa taille ; les octets seuls annonçaient « moins
                                        // d'une minute » avec encore mille petits fichiers à créer.
                                        val filesTotal = opFilesTotal
                                        val perFile = if (filesTotal > 0 && first[2] >= 0) FILE_COST else 0L
                                        val unitsLeft = (total - done) + (filesTotal - filesDone).coerceAtLeast(0) * perFile
                                        val unitRate = ((done - first[1]) + (filesDone - first[2]) * perFile).coerceAtLeast(0) * 1000 / dt
                                        eta = if (unitRate > 0) unitsLeft / unitRate else -1
                                    } else if (done >= total) speed = -1
                                } else {
                                    samples.clear()
                                    speed = -1
                                }
                                val snapshot = if (items) OpProgress(
                                    title,
                                    if (total <= 0) "Inventaire : ${Formatters.count(done)} éléments" else name,
                                    done = done.toInt(), total = total.toInt(),
                                    indeterminate = total <= 0, cancellable = true
                                ) else OpProgress(
                                    title, name, indeterminate = total <= 0,
                                    bytesDone = done, bytesTotal = total, cancellable = true,
                                    speed = speed,
                                    filesDone = opFilesDone, filesTotal = opFilesTotal,
                                    etaSeconds = eta
                                )
                                Operation.scope.launch {
                                    // Une mise à jour en retard ne doit pas rouvrir la fenêtre d'une
                                    // opération déjà finie : elle ne se refermerait plus.
                                    if (operationRunning && !Operation.cancelRequested) progress = snapshot
                                }
                            }
                            // La notification, elle, se contente d'une mise à jour par seconde :
                            // Android en limite le débit et ignore le surplus.
                            if (now - lastNotif >= 1000) {
                                lastNotif = now
                                val percent = if (total > 0) (done * 100 / total).toInt() else -1
                                val text = when {
                                    items && total > 0 -> "${Formatters.count(done)} sur ${Formatters.count(total)} éléments"
                                    items -> "Inventaire : ${Formatters.count(done)} éléments"
                                    total > 0 -> buildList {
                                        add("${Formatters.size(done)} sur ${Formatters.size(total)}")
                                        if (speed > 0) add("${Formatters.size(speed)}/s")
                                        if (opFilesTotal > 0) add("${Formatters.count(opFilesTotal - opFilesDone)} fichier(s) restant(s)")
                                        else add(name)
                                    }.joinToString(" · ")
                                    else -> name
                                }
                                OperationService.update(app, title, text, percent)
                            }
                        }
                    }, { Operation.cancelRequested })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "$title : ${e.message ?: "échec"}"
            } catch (e: OutOfMemoryError) {
                message = "$title : mémoire insuffisante"
            } finally {
                // Terminée, annulée ou en échec : Archives a déjà rangé derrière lui.
                prefs.extractionEnCours = null
                OperationService.stop(app)
                operationRunning = false
                progress = null
                clearSelection()
                refreshCurrentView()
            }
        }
    }

    private fun firstOf(problems: List<String>): String = if (problems.isEmpty()) "" else " · ${problems.first()}"

    /**
     * Enchaîne un transfert sur plusieurs éléments et en fait le bilan. Un échec n'est jamais
     * recouvert par « 10 élément(s) envoyé(s) » : on effacerait ses originaux sur cette foi.
     *
     * @param done « envoyé(s) », « téléchargé(s) dans Photos »…
     * @param isFolder un dossier interrompu reste à l'arrivée, à moitié rempli : on le dit.
     * @param one traite un élément ; reçoit l'annulation et le nom du fichier en cours à montrer.
     */
    private fun <T> transfer(
        title: String,
        items: List<T>,
        done: String,
        nameOf: (T) -> String,
        after: () -> Unit = {},
        isFolder: (T) -> Boolean = { false },
        one: (T, () -> Boolean, (String) -> Unit) -> Result<*>
    ) {
        if (items.isEmpty()) return
        runByteOperation(title, items = true) { report, cancelled ->
            val failed = mutableListOf<String>()
            var ok = 0
            var cut = ""
            for ((i, item) in items.withIndex()) {
                if (cancelled()) break
                report(nameOf(item), i.toLong(), items.size.toLong())
                one(item, cancelled) { name -> report(name, i.toLong(), items.size.toLong()) }
                    .onSuccess { ok++ }
                    .onFailure {
                        if (!cancelled()) failed += "${nameOf(item)} (${it.message ?: "erreur"})"
                        else if (isFolder(item)) cut = " · « ${nameOf(item)} » est incomplet à l'arrivée"
                    }
            }
            after()
            if (cancelled()) message = "Annulé : $ok élément(s) $done sur ${items.size}$cut${firstOf(failed)}"
            else resultMessage(FileOperations.OperationResult(ok, failed), done)
        }
    }

    private fun runOperation(
        title: String,
        block: suspend ((String, Int, Int) -> Unit) -> Unit
    ) {
        if (operationRunning) {
            message = "Une opération est déjà en cours"
            return
        }
        operationRunning = true
        Operation.job = Operation.scope.launch {
            progress = OpProgress(title, indeterminate = true)
            var lastTick = 0L
            try {
                withContext(Dispatchers.IO) {
                    block { name, done, total ->
                        // Rafraîchissement limité à ~20 images/s : sans cela, traiter des
                        // milliers de fichiers saturerait la composition.
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 50 || (total > 0 && done >= total)) {
                            lastTick = now
                            val snapshot = OpProgress(title, name, done, total, indeterminate = total <= 0)
                            Operation.scope.launch { if (operationRunning) progress = snapshot }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "$title : ${e.message ?: "échec"}"
            } finally {
                operationRunning = false
                progress = null
                clearSelection()
                refreshCurrentView()
            }
        }
    }

    /**
     * Retire du cache les fichiers qui n'existent plus, après une suppression ou un
     * déplacement. Bien plus économe qu'une réanalyse complète de l'appareil, que
     * l'utilisateur peut toujours déclencher via « Réanalyser ».
     */
    private fun pruneCategoryCache() {
        val snapshot = categoryCache
        if (snapshot.isEmpty()) return
        viewModelScope.launch {
            val cleaned = withContext(Dispatchers.IO) {
                snapshot.mapValues { (_, list) -> list.filter { File(it.path).exists() } }
            }
            // Une analyse a pu finir entre-temps : elle est plus fraîche.
            if (categoryCache === snapshot) categoryCache = cleaned
        }
    }

    /** Recharge la vue effectivement affichée, et pas seulement le navigateur local. */
    private fun refreshCurrentView() {
        when (screen) {
            Screen.CATEGORY -> pruneCategoryCache()
            Screen.CLOUD -> reloadCloud()
            Screen.NETWORK -> reloadSmb()
            Screen.FAVORITES -> refreshFavoriteStats()
            else -> reload()
        }
    }

    private fun resultMessage(res: FileOperations.OperationResult, verb: String) {
        message = when {
            !res.hasError -> "${res.succeeded} élément(s) $verb"
            res.succeeded == 0 && res.failed.size == 1 -> "Échec : ${res.failed.first()}"
            else -> "${res.succeeded} $verb, ${res.failed.size} échec(s) : ${res.failed.first()}"
        }
    }

    override fun onCleared() {
        super.onCleared()
        // Les rappels du partage sont posés sur un dépôt porté par l'Application, qui
        // survit à ce ViewModel. Les cinq lambdas de `wireShare()` capturent `this` :
        // sans cette remise à zéro, le ViewModel détruit — et tout son état, caches de
        // catégories compris — restait vivant jusqu'à ce qu'un nouveau ViewModel
        // réécrive les rappels.
        unwireShare()
        // viewModelScope est déjà annulé : on ferme la session sur un fil dédié, car
        // la déconnexion SMB fait des entrées-sorties réseau interdites sur l'UI.
        // Un transfert en cours garde sa session : la fermer ici le couperait au milieu.
        val repo = smb
        if (!operationRunning) Thread { runCatching { repo.disconnect() } }.start()
        vault.clearOpenCache()
    }

    /**
     * Mise en route : **le seul bloc `init` de la classe, et le dernier**, après toutes les
     * déclarations de propriétés.
     *
     * Kotlin exécute les initialiseurs de propriétés et les blocs `init` dans l'ordre du
     * source. Une propriété déléguée (`by mutableStateOf`) déclarée plus bas vaut encore
     * null : l'affecter lève une NullPointerException dans le constructeur, et l'application
     * se ferme au lancement sans rien afficher.
     *
     * Le piège vaut aussi pour les coroutines. `viewModelScope` tourne sur
     * `Dispatchers.Main.immediate` : le début d'un `launch` s'exécute sur place, et si son
     * `withContext(Dispatchers.IO)` a fini avant même d'être attendu, la suite aussi — donc
     * dans le constructeur. Lancés d'un bloc `init` placé en tête, `refreshFavoriteStats()` et
     * `refreshAccess()` faisaient ainsi planter un démarrage sur soixante environ
     * (`DemarrageTest`). Ici, tout existe : il n'y a plus rien après.
     */
    init {
        favorites = prefs.loadFavorites()
        servers = prefs.loadServers()
        cloudRoots = prefs.loadCloudRoots()
        vaultConfigured = vault.isConfigured
        viewModelScope.launch(Dispatchers.IO) {
            // Copies en clair laissées par une application fermée coffre ouvert.
            vault.clearOpenCache()
            // Copies faites pour une autre application : nettoyées jusque-là au partage suivant, qui
            // pouvait ne jamais venir.
            val yesterday = System.currentTimeMillis() - 24L * 3600 * 1000
            listOf("share", "cloud_open").forEach { name ->
                File(ctx.cacheDir, name).listFiles()?.filter { it.lastModified() < yesterday }?.forEach { it.deleteRecursively() }
            }
        }
        refreshFavoriteStats()
        // L'écran appelle [refreshFromDisk] dès qu'il s'affiche : inutile de tout examiner deux fois.
        hasStorageAccess = Permissions.hasFullStorageAccess(ctx)
        wireShare()
        // `as?` : une application qui nous ouvre peut glisser n'importe quoi sous ce nom.
        (saved.get<Any>(SAVED_FOLDER) as? String)?.takeIf { hasStorageAccess }?.let { openPath(it) }
        // Écran rouvert pendant une opération : c'est l'ancien écran qui l'a lancée, et lui qui
        // se relirait à la fin.
        Operation.job?.takeIf { it.isActive }?.let { job ->
            viewModelScope.launch {
                job.join()
                refreshCurrentView()
            }
        }
    }
}
