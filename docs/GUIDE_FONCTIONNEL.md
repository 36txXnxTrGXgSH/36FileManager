# Guide fonctionnel

> Version 2.7.0. Ce que fait chaque écran, ce qu'il répond, et ses limites. Pour l'usage courant, le [README](../README.md) suffit.

## 1. Écrans

| Écran | On y arrive par | On y fait |
|---|---|---|
| Accueil | ouverture | catégories, Téléchargements, coffre, favoris, partage, stockages, cloud, lecteurs réseau ; appui sur le titre : nouveautés et licences |
| Dossier | un stockage, un favori, un résultat | parcourir, trier, filtrer, cocher (appui long), menu « ⋮ » pour toutes les actions |
| Catégorie | Images, Vidéos, Musique, Documents | tous les fichiers d'un type, en vrac ou par dossier |
| Recherche | loupe | par nom, dans un dossier ou tout le téléphone ; les accents et les majuscules ne comptent pas |
| Visionneuse | une image, un PDF, un texte | balayer vers le suivant, agrandir, modifier, partager |
| Coffre-fort | sa carte à l'accueil | chiffrer, ouvrir, restaurer, changer le code, empreinte |
| Partage réseau | sa carte à l'accueil | adresse, QR code, code, transferts, envoi vers un autre téléphone |
| Lecteurs réseau | sa carte à l'accueil | se connecter à un PC ou un NAS (SMB 2 et 3), récupérer, envoyer |
| Espaces cloud | sa carte à l'accueil | dossiers autorisés de Drive, OneDrive, Dropbox, Nextcloud… |

## 2. Règles communes

| Situation | Ce que fait l'application |
|---|---|
| Nom déjà pris | « nom (1) » ; rien n'est écrasé, réseau et archives compris |
| Suppression | confirmation qui nomme ce qui part ; **définitive, sans corbeille** |
| Opération longue | avancement, vitesse, temps restant, Annuler ; continue écran éteint ou application quittée |
| Deuxième opération pendant la première | refusée avec un message |
| Annulation | seuls les fichiers écrits par l'opération sont retirés ; ce que vous avez ajouté entre-temps reste |
| Échec partiel | nombre réussi, nombre en échec et premier nom concerné ; l'original d'un élément en échec est gardé |
| Place insuffisante | refusé avant de commencer |
| Application fermée par Android | le dossier ouvert revient ; une extraction interrompue est nettoyée |

## 3. Par domaine

### 3.1 Copier et déplacer
- Vers le même stockage, déplacer est immédiat ; vers un autre, c'est une copie puis l'effacement des originaux copiés.
- Un fichier arrivé ou modifié pendant l'opération est laissé en place et signalé.
- Un caractère refusé (`: * ? " < > |`, sur une carte et sur tout Android 11 et plus) est signalé, avec le nom à changer ; un fichier
  reçu ou extrait, lui, prend un `_` à la place.

### 3.2 Archives
| | |
|---|---|
| Lues | ZIP, 7z, RAR 4 et 5, TAR, GZ, BZ2, XZ ; en plusieurs parties ; protégées par mot de passe |
| Créées | ZIP simple |
| Refusées | archive qui dépasse la place libre, plus de 500 000 fichiers, chemins sortant du dossier |
| Abîmées | les fichiers sains sont extraits, les autres signalés |

### 3.3 Coffre-fort
- Le code ne peut pas être retrouvé. **Désinstaller l'application, ou « Effacer les données », détruit le coffre** : restaurer d'abord.
- Verrouillé une minute après avoir quitté l'application, même pendant une opération ; son contenu n'apparaît ni dans les captures ni
  dans les applications récentes.
- Un fichier ouvert depuis le coffre est déchiffré dans une copie provisoire, effacée au bout de trois heures ou au prochain démarrage.
- Liste du coffre abîmée : les fichiers restent visibles sous le nom « Fichier retrouvé » et se restaurent normalement.

### 3.4 Partage avec le PC
- Le PC tape l'adresse affichée, puis le code. Rien à installer.
- Deux réglages : « déposer des fichiers » et « renommer, remplacer et supprimer ».
- Wi-Fi perdu : pause, puis reprise sur le même réseau dans les 10 minutes ; sinon le partage s'éteint.
- La liaison n'est pas chiffrée (HTTP) : à utiliser sur un Wi-Fi de confiance.

### 3.5 Entre deux téléphones
Le partage doit être actif sur les deux. La personne qui reçoit voit les noms et le volume, et accepte ou refuse en 90 secondes.
Après un refus, le même appareil attend deux minutes. Au plus 1 000 fichiers et 64 Gio à la fois.

## 4. Limites d'Android, pas de l'application

| Zone | Ce qui est possible |
|---|---|
| Carte SD et clé USB, Android 8 à 10 | lecture seule |
| `Android/data` et `Android/obb`, Android 11 et plus | illisibles pour toutes les applications |
| Données des autres applications, système | inaccessibles |

## 5. Ce que l'application ne fait pas

Corbeille, lecteur vidéo ou audio intégré, recherche dans le contenu des fichiers, FTP, SFTP, WebDAV, SMB 1, création de 7z ou de
ZIP protégé, réception d'un fichier par le menu « Partager » d'une autre application, traduction (français seulement).
