package com.filemanager36.app.util

/**
 * Assainissement des noms de fichiers **venus de l'extérieur** : navigateur du PC,
 * autre téléphone, serveur SMB, fournisseur cloud.
 *
 * Un nom reçu du réseau n'est pas une donnée de confiance. `File(dossier, nom)`
 * interprète les séparateurs : un serveur qui répond « ../../secret » ferait écrire
 * hors du dossier de destination. Cette fonction était déjà écrite — en privé — dans
 * `HttpShareServer` ; elle est remontée ici parce que trois autres chemins de code en
 * avaient besoin sans l'avoir (téléchargement SMB récursif, copie depuis le cloud).
 */
object SafeName {

    /** Longueur maximale d'un nom, **en octets** : la limite des systèmes de fichiers
     *  porte sur les octets et non sur les caractères — « é » en compte deux. */
    private const val MAX_BYTES = 200

    /** Au-delà, ce qui suit le dernier point n'est pas une extension. */
    private const val MAX_EXT_BYTES = 15

    private val CONTROL = Regex("[\\x00-\\x1f\\x7f]")

    /**
     * @return un nom de fichier sûr, ou une chaîne vide si rien d'exploitable ne reste.
     * L'appelant **doit** traiter la chaîne vide comme un refus.
     */
    fun of(raw: String): String {
        // Les caractères de contrôle partent **en premier** : « .\u0001. » n'est pas « .. »,
        // mais le devient une fois nettoyé. Tester avant de nettoyer laissait une archive
        // piégée remonter hors de son dossier et y remplacer une photo.
        // Les deux séparateurs : un serveur Windows renvoie des antislashs.
        val base = CONTROL.replace(raw, "").substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isBlank() || isDots(base)) return ""
        if (base.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) return base
        // L'extension survit à la coupe : sans elle, une vidéo au nom très long n'est plus
        // reconnue par aucune application.
        val ext = base.substringAfterLast('.', "")
            .let { if (it.isNotEmpty() && it.toByteArray(Charsets.UTF_8).size <= MAX_EXT_BYTES) ".$it" else "" }
        val stem = cut(base.dropLast(ext.length), MAX_BYTES - ext.toByteArray(Charsets.UTF_8).size)
        // Nouveau contrôle après la coupe : « .. » suivi de 300 espaces redeviendrait « .. ».
        return (stem + ext).takeUnless { it.isBlank() || isDots(it) }.orEmpty()
    }

    private fun isDots(s: String) = s == "." || s == ".."

    /**
     * Coupe à [max] octets, en reculant jusqu'au début d'un caractère complet : une boucle
     * de `dropLast` ré-encoderait toute la chaîne à chaque tour et pourrait couper une
     * paire de substitution en deux.
     */
    private fun cut(s: String, max: Int): String {
        val bytes = s.toByteArray(Charsets.UTF_8)
        if (bytes.size <= max) return s
        var end = max
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8).trim()
    }

    /** Variante repli : renvoie [fallback] plutôt qu'une chaîne vide. */
    fun orDefault(raw: String, fallback: String): String = of(raw).ifBlank { fallback }

    /** Profondeur maximale d'un chemin relatif reçu du réseau. */
    private const val MAX_DEPTH = 24

    /**
     * Assainit un **chemin relatif** venu de l'extérieur — l'envoi d'un dossier entier
     * depuis le navigateur, où chaque fichier arrive avec son chemin dans l'arborescence
     * (`photos/2026/été/img.jpg`).
     *
     * Chaque segment passe par [of] : le tout premier `..` ou segment vide fait échouer
     * l'ensemble plutôt que d'être discrètement retiré. Retirer un segment fautif d'un
     * chemin, c'est en fabriquer un autre que personne n'a demandé — et c'est ainsi que
     * `a/../../b` devient `a/b` sur certains assainisseurs, puis `../b` sur le suivant.
     *
     * @return les segments, du premier dossier au nom de fichier, ou une **liste vide**
     * si le chemin n'est pas exploitable. L'appelant doit traiter la liste vide comme un
     * refus.
     */
    fun relative(raw: String): List<String> {
        // Un serveur ou un système Windows renvoie des antislashs.
        val parts = raw.replace('\\', '/').split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.size > MAX_DEPTH) return emptyList()
        val clean = parts.map { of(it) }
        return if (clean.any { it.isBlank() }) emptyList() else clean
    }
}
