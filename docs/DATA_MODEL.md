# Données enregistrées

> Version 2.7.0. Pas de base de données : des réglages en JSON, et le coffre. Rien n'est envoyé hors du téléphone.

## 1. Où sont les données

| Emplacement | Contenu | Effacé quand |
|---|---|---|
| Réglages privés (`SharedPreferences`, `data/Prefs.kt`) | réglages, favoris, lecteurs réseau, clés emballées du coffre | désinstallation |
| `files/vault/` | le coffre, chiffré | **désinstallation : le contenu est perdu** |
| `cache/` | copies ouvertes depuis le coffre, ZIP à partager, fichiers réseau ouverts | trois heures après l'ouverture pour le coffre, un jour pour le reste, au démarrage, ou quand Android manque de place |
| `Téléchargements/36FileManager/` | fichiers reçus d'un PC ou d'un téléphone (dossier modifiable) | jamais par l'application |
| Stockage partagé, carte, clé | les fichiers de l'utilisateur | par l'utilisateur seulement |

`allowBackup="false"` : aucune sauvegarde automatique d'Android. `hasFragileUserData="true"` : à partir d'Android 10,
la désinstallation propose de garder les données.

## 2. Réglages (`Prefs`)

| Clé | Type | Rôle |
|---|---|---|
| `sort_field`, `sort_asc`, `folders_first`, `show_hidden`, `view_mode`, `show_thumbs`, `category_grouped` | texte, booléens | affichage des listes |
| `favorites` | JSON, liste de `FavoriteEntry` | raccourcis : chemin, nom, dossier ou non, date d'ajout |
| `servers` | JSON, liste de `SmbServer` | lecteurs réseau ; **mot de passe chiffré** par une clé du coffre matériel d'Android (`SecretStore`) |
| `cloud_roots` | JSON, liste de `CloudRoot` | dossiers cloud autorisés par l'utilisateur |
| `share_config` | JSON, `ShareConfig` | port, dossier visible, code exigé, écriture, gestion, dossier de réception |
| `install_id` | texte aléatoire | distinguer deux téléphones identiques pendant la découverte ; ne sert à rien d'autre |
| `vault_salt`, `vault_wrapped` | base 64 | sel du code et clé du coffre emballée ; **écrits ensemble** |
| `vault_bio` | base 64 | clé du coffre emballée pour l'empreinte, si activée |
| `extraction_en_cours` | chemin | dossier partiel à retirer si l'application a été tuée pendant une extraction |
| `derniere_version_vue` | nombre | fenêtre des nouveautés |
| `share_manage_migrated_v231` | booléen | reprise unique des réglages d'avant la 2.3.1 |

Une valeur illisible donne la valeur par défaut, jamais une fermeture. Un champ inconnu est ignoré : revenir à une version
précédente reste possible.

## 3. Coffre (`files/vault/`)

```
index.enc   liste des entrées, JSON chiffré en AES-256-GCM
index.bak   liste précédente, même format
index.tmp   nouvelle liste, tant qu'elle n'est pas à sa place
<id>.bin    contenu d'une entrée
<id>.part   contenu en cours d'ajout, que la liste ne cite pas encore
```

| Élément | Format |
|---|---|
| Clé de données (DEK) | AES-256 aléatoire, jamais écrite en clair |
| Emballage de la DEK | AES-GCM, par une clé tirée du code : PBKDF2-HMAC-SHA256, 120 000 itérations, sel aléatoire |
| Contenu, format 2 (depuis la 2.1.0) | `IV (16) ‖ AES-256-CBC ‖ HMAC-SHA256 (32)`, le HMAC couvrant IV et contenu chiffré |
| Contenu, format 1 (avant la 2.1.0) | `IV (16) ‖ AES-256-CBC`, lu mais sans contrôle d'altération |
| Dossier | un ZIP écrit directement dans le flux chiffré, sans passer en clair sur le disque |

`VaultEntry` : `id`, `name`, `originalPath`, `size`, `addedAt`, `isDirectory`, `format`, `modified` (0 avant la 2.7.0).

**Ordre d'écriture**, à garder : contenu en `.part` → écrit sur le support → renommé en `.bin` et liste enregistrée, sous le même
verrou → original effacé s'il n'a pas changé. Tué à n'importe quelle étape, il reste une copie lisible. Un `.part` au lancement
s'efface : son original est toujours là. Un `.bin` sans entrée est montré sous le nom « Fichier retrouvé » et n'est jamais effacé
seul ; son format se reconnaît à son empreinte.

**À la création** : liste vide, puis clé. **À la restauration** : fichier écrit, entrée retirée, puis `.bin` effacé, dès que la place
manque et au plus tard à la fin du lot.

**Android 8.0 et 8.1** : `CacheMarkers.dropStale` s'exécute à chaque démarrage, sans quoi Android peut vider `files/` en croyant vider
son cache. Toute donnée placée dans `files/` est concernée, pas seulement le coffre.

Changer le code ne rechiffre pas les fichiers : seule la DEK est emballée de nouveau.

## 4. Fichiers provisoires laissés dans les dossiers

| Nom | Quand | Que faire si on en trouve un |
|---|---|---|
| `<nom>.<nombre>.incomplet` | fichier, archive ou dossier extrait en cours d'écriture | opération interrompue : à supprimer |
| `<nom>.36fm-tmp` | changement de casse d'un nom, le temps d'un instant | renommer à la main |
| `FICHIERS-NON-INCLUS.txt` (dans un ZIP) | un élément n'a pas pu être lu | liste de ce qui manque dans l'archive |

## 5. Modèles en mémoire

`FileItem` (une ligne de liste), `StorageVolumeInfo` (un stockage), `OpProgress` (avancement), `ShareTransfer` et `ShareOffer`
(partage), `RemoteItem` et `CloudItem` (réseau, cloud). Définis dans `data/Models.kt` et `data/ShareModels.kt`.
