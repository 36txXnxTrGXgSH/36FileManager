# Contexte pour un assistant (IA ou développeur)

> État décrit : version 2.7.0 (code 25), 28/12/2026. À lire en premier, avant de modifier quoi que ce soit.
> Le récit complet, avec les raisons de chaque choix, est dans [DOSSIER-PROJET.md](../DOSSIER-PROJET.md).

## 1. En dix lignes

36FileManager est un gestionnaire de fichiers Android personnel : stockage interne, carte SD, clé USB, coffre chiffré,
lecteurs réseau SMB, espaces cloud (par le sélecteur d'Android), archives, et un petit serveur web pour échanger des
fichiers avec un PC du même Wi-Fi.

| | |
|---|---|
| Plateforme | Android 8.0 et plus (`minSdk` 26, `targetSdk` 35), téléphone et tablette |
| Langage | Kotlin 2.0.21, Jetpack Compose (Material 3), Java 17 |
| Taille | 58 fichiers Kotlin, environ 21 000 lignes, plus une page web de 1 600 lignes |
| Paquet | `com.filemanager36.app` ; version d'essai `com.filemanager36.app.audit` |
| Réseau | aucun service extérieur, aucun compte, aucune statistique |
| Langue | interface, commentaires, messages et documents **en français** |

## 2. Règles à ne jamais enfreindre

1. **Ne jamais perdre un fichier de l'utilisateur.** Un original n'est effacé qu'après une copie complète, écrite sur le
   support, et s'il n'a pas changé entre-temps. Rien n'est écrasé sans demande : « nom (1) ». Il n'y a pas de corbeille.
2. **Le dire quand quelque chose manque.** Un fichier non copié, un lien ignoré, un dossier illisible apparaît dans le
   message ou dans l'archive (`FICHIERS-NON-INCLUS.txt`). Jamais de « réussi » quand une partie a échoué.
3. **Ne jamais changer la clé de signature**, ni la publier. Une autre clé oblige à désinstaller, ce qui détruit le coffre.
4. **`FmViewModel` a un seul bloc `init`, le dernier de la classe.** Rien après lui (l'application se fermait au lancement,
   au hasard). `DemarrageTest` le surveille.
5. **Tout nom venu de l'extérieur** (réseau, archive, PC) passe par `SafeName` ; tout chemin demandé par le navigateur passe
   par `HttpShareServer.resolve()`.
6. **Jamais de lecture de disque ni de réseau sur le fil principal.** `Dispatchers.IO`, ou `runByteOperation()` pour ce qui dure.
7. **Une livraison = `versionCode` et `versionName` augmentés, et une entrée dans `data/Changelog.kt`** (`ChangelogTest` échoue sinon).
8. **Les essais sur appareil effacent des données** : version `audit` seulement, sur un émulateur, jamais les tâches Gradle
   `connected…` (elles visent tous les appareils branchés et désinstallent).

## 3. Où regarder

| Pour changer… | Fichier |
|---|---|
| Copier, déplacer | `data/TreeCopier.kt` |
| Supprimer | `data/TreeDeleter.kt` |
| Renommer, créer, compresser, noms refusés, lecture seule | `data/FileOperations.kt` |
| Extraire une archive | `data/Archives.kt`, `data/SevenZPlan.kt` |
| Le coffre | `data/VaultRepository.kt`, `data/VaultCrypto.kt`, `ui/screens/VaultScreen.kt` |
| Le partage avec le PC | `data/HttpShareServer.kt` (serveur), `data/ShareRepository.kt` (cycle de vie), `assets/share/index.html` (page) |
| Les lecteurs réseau, le cloud | `data/SmbRepository.kt`, `data/CloudRepository.kt` |
| Les volumes et le listage | `data/StorageRepo.kt` |
| Les réglages enregistrés | `data/Prefs.kt` |
| L'état d'un écran, le retour, les messages | `ui/FmViewModel.kt` |
| L'opération en cours, sa notification | `ui/Operation.kt`, `OperationService.kt` |
| Un écran | `ui/screens/…`, fenêtres dans `ui/components/…` |
| Les nouveautés affichées | `data/Changelog.kt` |

## 4. Commandes

```bash
./gradlew :app:testDebugUnitTest            # tests sur PC, sans téléphone
./gradlew :app:lintDebug                    # contrôle d'Android : 0 erreur attendue
./gradlew :app:assembleAudit :app:assembleAuditAndroidTest   # version d'essai et ses tests
./gradlew :app:assembleRelease              # version à livrer (signée si keystore.properties est présent)
```

Installer et lancer les tests sur appareil, publier, dépanner : [RUNBOOK.md](RUNBOOK.md).

## 5. Pièges déjà payés

| Piège | Conséquence si on l'oublie |
|---|---|
| Android 15 arrête un service `dataSync` après 6 h | l'application se ferme ; d'où `specialUse` et `connectedDevice` |
| `renameTo` écrase sans prévenir | utiliser `Files.move` sans option (`FileOperations.settle`) |
| `Files.move(REPLACE_EXISTING)` efface, puis renomme | arrêté entre les deux, il ne reste rien ; `ATOMIC_MOVE` |
| Annuler en effaçant le dossier d'arrivée | emporte ce que l'utilisateur y a mis entre-temps ; ne retirer que ce qu'on a écrit |
| Une socket Java n'a de délai qu'en lecture | un client qui ne lit plus bloque un fil pour toujours ; `HttpShareServer.dropStalled` |
| `BitmapFactory` ignore l'orientation des JPEG et HEIC | photos couchées ; passer par `Thumbnails.upright` |
| Avant Android 9, la fenêtre d'empreinte exige un thème `AppCompat` | l'application se ferme ; `alertDialogTheme` dans `themes.xml` |
| Android 8.0 et 8.1 vident le cache d'après un numéro de dossier, périmé après « Effacer les données » | le coffre peut être vidé à la mise à jour ; `CacheMarkers.dropStale` à chaque démarrage |
| Avant Android 11, écrire sur une carte SD est refusé en accès direct | `FileOperations.readOnlyReason` donne la phrase à afficher |
| Depuis Android 11, `: * ? " < > \|` sont refusés dans un nom de fichier | `FileOperations.storableName` ; un dossier ainsi nommé se crée, mais rien n'y entre : `newFolder` le refuse |
| Le shell d'`adb` a plus de droits que l'application | une écriture qui réussit par `adb` ne prouve rien ; essayer depuis un test sur appareil |
| Une carte SD exFAT crée 5 à 7 fichiers par seconde | prévenir, ne pas chercher à paralléliser |
| `ExtendedFloatingActionButton` cache son texte aux lecteurs d'écran | donner un `contentDescription` |
| Un cookie ne suffit pas contre une page hostile du même Wi-Fi | contrôle de `Host`, `Origin` et de l'en-tête `X-Fm36` |

La liste longue est au § 10 du dossier de projet.

## 6. Avant de dire « c'est fini »

1. Un test échoue avant la correction et passe après.
2. `testDebugUnitTest` et `lintDebug` sans erreur ; tests sur appareil sur le plus ancien et le plus récent Android (26 et 35).
3. L'écran essayé réellement : message lisible, retour arrière, grande police, thème sombre.
4. `Changelog.kt`, `README.md` et le dossier à jour si l'utilisateur voit une différence.
5. Le compte rendu dit ce qui n'a pas été essayé.
