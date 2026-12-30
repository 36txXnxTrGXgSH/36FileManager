# Mode d'emploi technique

> Construire, essayer, mesurer, publier, dépanner. Version 2.7.0. Commandes pour Git Bash ; sous PowerShell, remplacer `./gradlew` par `.\gradlew.bat`.

## 1. Préparer un poste

| Élément | Version |
|---|---|
| JDK | 17 à 21 |
| SDK Android | plateforme 35, build-tools 35 |
| Gradle | 8.14.3, téléchargé par `gradlew` |

`local.properties` (non suivi par git) contient `sdk.dir=C:/chemin/vers/Android/Sdk`, avec des barres obliques.
`keystore.properties` et la clé `.jks` restent hors du dépôt. Sans eux tout se construit, mais la version finale n'est pas signée.

## 2. Construire

| But | Commande | Résultat |
|---|---|---|
| Version à livrer | `./gradlew :app:assembleRelease` | `app/build/outputs/apk/release/app-release.apk` |
| Version de développement | `./gradlew :app:assembleDebug` | `…/debug/app-debug.apk` |
| Version d'essai, installable à côté | `./gradlew :app:assembleAudit` | `…/audit/app-audit.apk` |

**Regarder le code de sortie**, pas seulement l'absence d'erreur : une construction interrompue laisse l'ancien APK en place.

## 3. Tester

```bash
./gradlew :app:testDebugUnitTest      # sur PC : copie, archives, noms, recherche, nouveautés
./gradlew :app:lintDebug              # rapport : app/build/reports/lint-results-debug.html
```

Sur un émulateur, **jamais sur un téléphone qui sert** et jamais avec les tâches `connected…` :

```bash
./gradlew :app:assembleAudit :app:assembleAuditAndroidTest
S=emulator-5554
adb -s $S install -r -t app/build/outputs/apk/audit/app-audit.apk
adb -s $S install -r -t app/build/outputs/apk/androidTest/audit/app-audit-androidTest.apk
adb -s $S shell appops set com.filemanager36.app.audit MANAGE_EXTERNAL_STORAGE allow     # Android 11 et plus
adb -s $S shell am instrument -w com.filemanager36.app.audit.test/androidx.test.runner.AndroidJUnitRunner
```

Android 8 à 10 : `pm grant com.filemanager36.app.audit android.permission.WRITE_EXTERNAL_STORAGE` à la place de `appops`.
Essayer au moins sur Android 8 (API 26) et Android 15 (API 35).

Envoi d'un appareil à l'autre : il faut deux vrais appareils sur le même Wi-Fi, les émulateurs ne se voient pas. Classe
`com.filemanager36.app.mesures.EntreAppareilsTest`, version d'essai seule, rien ne s'ouvre à l'écran :

```bash
adb -s $A shell am instrument -r -w -e role recevoir -e class $CLASSE#recevoir $TEST            # d'abord : affiche son adresse
adb -s $B shell am instrument -r -w -e role envoyer -e pair 192.168.1.20 -e class $CLASSE#envoyer $TEST
```

## 4. Mesurer

```bash
adb -s $S shell am instrument -r -w -e mesures oui \
  -e class com.filemanager36.app.mesures.MesuresTest \
  com.filemanager36.app.audit.test/androidx.test.runner.AndroidJUnitRunner
```

Chaque ligne `mesure=` donne le nom, la médiane, le minimum et le maximum en millisecondes. Écrit 1,5 Go dans
`36audit-mesures`, retiré à la fin. Ne comparer que des mesures prises sur le même appareil, au repos.

Démarrage : `adb shell am start -W -n <paquet>/com.filemanager36.app.MainActivity` après `am force-stop`.
Fluidité : `adb shell dumpsys gfxinfo <paquet>`. Mémoire : `adb shell dumpsys meminfo <paquet>`.

Objectifs sur un vrai appareil. Référence : tablette Lenovo TB373FU, Android 16, le 30/12/2026. Le même jour, un Motorola Edge 60
(Android 15) donne 431 ms au démarrage, 323 ms pour 3 000 fichiers, 747 ms pour copier 256 Mo et 456 ms pour 100 Mo au coffre.

| Mesure | Mesuré | Objectif | Chercher la cause au-delà de |
|---|---:|---:|---:|
| Démarrage à froid | 328 ms | 500 ms | 1 s |
| Ouvrir un dossier de 3 000 fichiers | 260 ms | 300 ms | 800 ms |
| Images en retard pendant un défilement | 0 % | 5 % | 15 % |
| Mémoire, accueil ouvert (écran de 1840 × 2944) | 166 Mo | 200 Mo | 300 Mo |
| Accueil au repos, processeur utilisé en 10 s | 1 ms | 20 ms | 200 ms |
| Copier un fichier de 256 Mo | 255 ms | 1 s | 3 s |
| Copier 2 000 petits fichiers | 33 s | 40 s | 60 s |
| Mettre 100 Mo au coffre | 459 ms | 1 s | 3 s |
| Télécharger ou envoyer 256 Mo par le Wi-Fi, en 5 GHz | 2,4 s | 5 s | 15 s |

Beaucoup de petits fichiers : c'est Android qui coûte cher (environ 15 ms par fichier créé ou effacé dans le stockage partagé), pas
l'application. La commande `cp` de la tablette met 25 ms par fichier.

D'une version à l'autre, sur le même appareil : une mesure 1,5 fois plus longue, et de plus de 20 ms, est un recul à expliquer.

## 5. Publier

1. Augmenter `versionCode` et `versionName` dans `app/build.gradle.kts`.
2. Ajouter l'entrée dans `data/Changelog.kt` et dans [CHANGELOG.md](CHANGELOG.md).
3. Tests sur PC, contrôle Android, tests sur les deux émulateurs.
4. `./gradlew :app:assembleRelease`, puis vérifier la signature :
   ```bash
   apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
   ```
   L'empreinte SHA-256 attendue est au § 6 du [dossier de projet](../DOSSIER-PROJET.md).
5. Installer **par-dessus** la version précédente sur un appareil de test : réglages, favoris et coffre toujours là.
6. Publier l'APK sur GitHub avec `LICENSE` et `NOTICE.md`. Dans l'annonce de la 2.7.0, écrire : « **Android 8 : redémarrez le
   téléphone avant d'installer.** » La 2.7.0 protège le coffre une fois lancée, pas pendant qu'elle remplace une version plus ancienne.

## 6. Revenir en arrière

Android refuse d'installer une version plus ancienne par-dessus une plus récente. Republier l'ancien code avec un
`versionCode` plus grand. **Ne pas conseiller de désinstaller** : le coffre serait détruit.

## 7. Dépanner

| Symptôme | Cause probable | Que faire |
|---|---|---|
| « Le package est en conflit » | signature différente | comparer les certificats avec `apksigner` ; ne pas désinstaller avant d'avoir vidé le coffre |
| Les tests sur appareil échouent tous | accès aux fichiers non accordé | `appops` ou `pm grant`, § 3 |
| `ChangelogTest` échoue | version sans entrée | compléter `data/Changelog.kt` |
| Fermeture au lancement | propriété ou bloc `init` ajouté après le dernier `init` de `FmViewModel` | le remettre à la fin ; `DemarrageTest` |
| Partage : « Accès par nom de domaine refusé » | adresse tapée avec un nom | utiliser l'adresse IP affichée |
| Partage injoignable | pas le même Wi-Fi, réseau invité isolé, ou VPN | vérifier le réseau des deux appareils |
| Copie très lente vers une carte | carte exFAT, écriture synchrone | normal : 5 à 7 petits fichiers par seconde |
| L'application s'est fermée toute seule | un rapport est écrit dans `Téléchargements/36FileManager/crash-<date>.txt` | le lire : version, Android, modèle et trace ; il ne part jamais tout seul |
