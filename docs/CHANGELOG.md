# Historique des versions

> Du plus récent au plus ancien. L'application montre la même chose en mots simples (appui sur le titre de l'accueil, `data/Changelog.kt`).

## 2.7.0 (code 25) — 28 décembre 2026

Version de fiabilité : relecture complète du code, essais sur Android 8 et 15.

### Corrigé
- **Déplacer** n'efface plus un fichier arrivé, modifié ou non copié pendant l'opération ; deux éléments de même nom gardent
  chacun leur copie ; l'original n'est effacé qu'une fois la copie écrite sur le support.
- **Copier** continue après un échec et nomme ce qui manque ; un fichier interrompu porte un nom en `.incomplet`.
- **Coffre** : la liste a une copie de secours, un ajout raté ne laisse rien, un original non effacé est signalé, un double appui à
  la création ne remplace plus la clé.
- **Coffre**, suite : fermé à l'heure même pendant une opération ; restaurer de gros fichiers ne demande plus deux fois leur place ;
  création interrompue reprise ; liste abîmée : tous les fichiers ressortent.
- **Coffre sous Android 8.0 et 8.1** : après « Effacer les données », Android pouvait prendre le dossier du coffre pour son cache, et
  le vider à la mise à jour suivante, au manque de place ou par « Vider le cache ». L'application efface ce repère périmé à chaque
  démarrage. Pour passer d'une version plus ancienne à celle-ci : redémarrer le téléphone d'abord.
- **Annuler** une copie, un déplacement ou une extraction ne retire que ce que l'opération avait écrit.
- **Archives** : RAR en plusieurs parties complets, accents des ZIP de Mac et de Windows, noms refusés par Android, dates
  gardées, noms piégés (retour arrière, caractères invisibles) sans effet hors du dossier.
- **Lecteurs réseau et cloud** : rien n'est écrasé en silence, un transfert coupé ne laisse pas de fichier tronqué, les
  échecs sont comptés.
- **Partage avec le PC** : remplacer demande la même autorisation que supprimer ; reprise sur le même réseau seulement ;
  téléchargement coupé repris où il en était ; ZIP qui nomme ce qui manque.
- **Partage**, suite : un téléchargement abandonné est coupé au bout de trois minutes ; une demande trop grosse, ou répétée après un
  refus, ne dérange plus ; la page dit le nom réellement donné au fichier.
- **Page web** : un envoi coupé par le Wi-Fi est retenté trois fois, sous le même nom ; un fichier modifié sans changer de taille
  n'est plus dit « identique » et ignoré ; le code se retape après un redémarrage du partage ; un dossier s'ouvre en haut de sa
  liste ; les cases restent cochées quand la liste se recharge ; clavier et lecteurs d'écran ; noms entiers sur un petit écran.
- **Noms** : un dossier dont le nom contient `: * ? " < > |` est refusé là où Android n'y laisserait entrer aucun fichier.
- **Démarrage** : l'application ne se ferme plus au hasard ; ni en activant l'empreinte avant Android 9.
- **Android 15** : partage et copies ne sont plus arrêtés au bout de six heures.
- **Navigation** : un dossier illisible n'est plus « vide » ; la liste reprend où elle était ; Retour ne quitte plus l'application
  depuis le partage.
- **Images** : photos prises debout affichées droites, longues captures lisibles, image agrandie qui suit le doigt.
- **Carte SD avant Android 11** : l'application dit qu'elle ne peut pas y écrire, au lieu d'échouer sans raison.

### Ajouté
- Une opération continue quand on quitte l'application, et se retrouve en revenant.
- Coffre : changer le code, verrouillage après une minute hors de l'application, contenu absent des captures d'écran.
- Orientation et contraste : grande police, téléphone couché, lecteurs d'écran.
- Textes de licence des bibliothèques, dans la fenêtre des nouveautés.

## Versions précédentes

| Version | Date | Résumé |
|---|---|---|
| 2.6.2 | 25/11/2026 | copier et déplacer avec octets, vitesse, temps restant et annulation ; « Informations » immédiate |
| 2.6.1 | 25/11/2026 | extraction et suppression parallèles ; « Extraire vers… » ; arrêt au lancement de la 2.6.0 corrigé |
| 2.6.0 | 25/11/2026 | 7z, RAR, TAR, GZ, BZ2, XZ ; plusieurs parties et mots de passe ; contrôle de la place |
| 2.5.1 | 21/10/2026 | première version publique ; durée des médias dans la fenêtre de doublon |
| 2.5.0 | 17/09/2026 | recherche ; déplacement depuis la page web ; fenêtre des nouveautés |
| 2.4.0 | 11/09/2026 | dépôt depuis le PC : dossiers entiers, doublons, file d'attente |
| 2.3.1 | 05/09/2026 | renommer et supprimer depuis le PC visibles par défaut |
| 2.3.0 | 05/09/2026 | tous les stockages dans la page web, espace libre affiché |
| 2.2.0 | 05/09/2026 | renommer et supprimer depuis la page web |
| 2.1.0 | 02/09/2026 | durcissement : contenu du coffre authentifié, mots de passe réseau chiffrés |
| 1.0 à 2.0.2 | avant le 02/09/2026 | voir le § 11 du [dossier de projet](../DOSSIER-PROJET.md) |

Licence : les versions publiées avant le 28/12/2026 n'avaient pas de licence ; voir [LICENSING.md](LICENSING.md).
