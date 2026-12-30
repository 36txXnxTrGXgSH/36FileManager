# Licence et conformité

> Mis à jour le 28/12/2026. Le texte qui fait foi est [LICENSE](../LICENSE). Ce document aide à rester en
> règle ; ce n'est pas un avis juridique.

## 1. Licence de 36FileManager

Propriétaire, tous droits réservés, depuis le 28/12/2026.

| | Permis sans demander | Demande un accord écrit |
|---|---|---|
| Versions publiées | les télécharger, les utiliser gratuitement pour soi | les modifier, les redistribuer, les vendre |
| Code source | le lire sur GitHub | le réutiliser, l'adapter, en tirer un autre logiciel |

Le dépôt est public : les conditions de GitHub permettent à ses utilisateurs de le voir et de le dupliquer
(« fork ») sur GitHub. Cela ne leur donne aucun autre droit.

## 2. Historique

| Versions | Licence |
|---|---|
| avant le 28/12/2026 | aucune licence accordée : tous droits réservés par défaut |
| depuis le 28/12/2026 | propriétaire ([LICENSE](../LICENSE)) |

## 3. Composants tiers

Liste complète : [NOTICE.md](../NOTICE.md).

| Licence | Composants | Compatible avec une licence propriétaire ? | À respecter |
|---|---|---|---|
| Apache 2.0 | AndroidX, Kotlin, SMBJ, Zip4j, Commons, ZXing, Guava | oui | fournir le texte de la licence et garder les avis d'origine |
| MIT, BSD, 0BSD, Bouncy Castle | MBassador, SLF4J, dcerpc, XZ, Bouncy Castle | oui | reproduire l'avis de copyright |
| UnRar | junrar | oui, pour lire des RAR | garder la mention qui interdit d'en faire un compresseur RAR |
| GPL 2.0 avec exception Classpath | desugar_jdk_libs | oui, grâce à l'exception | garder l'avis et indiquer où trouver le code source |

## 4. Avant chaque version

1. Refaire la liste des bibliothèques : `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`.
2. Refuser toute nouvelle dépendance GPL ou AGPL ; une bibliothèque LGPL doit rester remplaçable par l'utilisateur.
3. Joindre `LICENSE` et `NOTICE.md` à ce qui est distribué.
4. Compléter `app/src/main/assets/licences.txt`, montré dans l'application (appui sur le titre de l'accueil, puis « Licences »).
   `LicencesTest` échoue s'il y manque un composant de `NOTICE.md`.
