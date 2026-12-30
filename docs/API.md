# Interfaces

> Version 2.7.0. L'application n'offre aucun service sur Internet. Elle a deux interfaces : le partage réseau, ouvert par
> l'utilisateur sur son Wi-Fi, et les échanges habituels avec les autres applications Android.

## 1. Partage réseau : généralités

| | |
|---|---|
| Adresse | `http://<adresse IP du téléphone>:8036` (port modifiable), sur la seule interface Wi-Fi ou point d'accès |
| Accès | code à 6 chiffres renouvelé à chaque démarrage (désactivable), puis cookie `fm36` valable 24 h |
| Format | JSON en UTF-8 ; erreur : `{"error":"phrase en français"}` |
| Nom de domaine | refusé (403) : seule une adresse IP est acceptée dans `Host` |
| Origine | un `Origin` ou `Referer` étranger est refusé (403) |
| `Transfer-Encoding` | refusé (411) : la longueur doit être annoncée |

Limites : 24 connexions en tout, 8 par appareil, 12 requêtes traitées à la fois ; en-têtes reçus en 20 s au plus ; connexion
coupée après 180 s sans donnée au milieu d'un envoi, ou sans que l'appareil lise la réponse ; une minute d'attente après 6 codes
faux.

L'en-tête **`X-Fm36: 1`** est exigé pour renommer, déplacer, supprimer et remplacer : une page étrangère ne peut pas l'ajouter.

## 2. Routes de la page web

« Écriture » et « Gestion » sont deux réglages du téléphone. Sans eux : 403.

| Route | Méthode | Paramètres | Réponse | Autorisation |
|---|---|---|---|---|
| `/` | GET | | la page | aucune |
| `/api/session` | GET | | `auth`, `requireCode`, `device`, `upload`, `manage` | aucune |
| `/api/login` | POST | corps `code=123456` | `{"ok":true}` et le cookie ; 401 code faux ; 429 trop d'essais | aucune |
| `/api/list` | GET | `path` (vide : liste des stockages) | `view`, `path`, `crumbs`, `entries`, `volume(s)`, `upload`, `manage` | session |
| `/api/file` | GET, HEAD | `path`, `inline=1` pour afficher | le fichier ; `Range`, `ETag`, `If-Range` reconnus | session |
| `/api/thumb` | GET | `path` | miniature JPEG | session |
| `/api/zip` | GET | `path` | le dossier en ZIP ; `FICHIERS-NON-INCLUS.txt` à la fin si quelque chose manque | session |
| `/api/search` | GET | `q`, `path` | `entries` ; 500 résultats ou 10 s au plus (`truncated`, `stopped`) | session |
| `/api/precheck` | POST | `path`, `rel` ou `name`, `size`, `mtime` | `state` : `absent`, `same` (même taille, et rien de plus récent sur le PC), `different`, `directory` ; `size`, `mtime` et durée du fichier présent ; 507 si la place manque ; 403 si l'endroit est en lecture seule | écriture |
| `/api/upload` | POST | `path`, `rel`, `size`, `mtime`, `mode=replace`, `id` (un second envoi de même `id` ferme le premier et prend sa place) ; corps `multipart/form-data` | `{"ok":true,"count":1,"name":…,"replaced":…}` : nom réellement donné, et s'il a remplacé l'ancien | écriture ; remplacer : gestion et `X-Fm36` |
| `/api/mkdir` | POST | `path`, `name` | `{"ok":true}` | écriture |
| `/api/rename` | POST | `path`, `name` | `{"ok":true}` | gestion et `X-Fm36` |
| `/api/move` | POST | `path` (répété, 500 au plus), `dest` | `moved`, `renamed`, `failed`, `errors` (les 5 premières) | gestion et `X-Fm36` |
| `/api/delete` | POST | `path` (répété, 500 au plus) | `deleted`, `failed` ; **définitif, sans corbeille** | gestion et `X-Fm36` |

Un fichier envoyé porte un nom provisoire jusqu'au dernier octet : un envoi coupé ne laisse rien, et l'ancienne version reste.
Sans `mode=replace`, un nom déjà pris devient « nom (1) ».

## 3. Routes entre deux téléphones

Pas de session : c'est la personne qui reçoit qui accepte, dans l'application ou sa notification.

| Route | Méthode | Paramètres | Réponse |
|---|---|---|---|
| `/api/push/offer` | POST | `from`, `size`, `names` (un nom par ligne) | `{"id":…,"files":…}` ; 413 au-delà de 1000 fichiers ou 64 Gio ; 429 si cet appareil vient d'être refusé, ou si quatre propositions attendent |
| `/api/push/state` | GET | `id` | `{"state":…}` : `pending`, `accepted`, `refused` ; 404 et `expired` si elle n'existe plus |
| `/api/push/send` | POST | `id`, `name`, `mtime` ; corps : le fichier | `{"ok":true}` ; refusé si non accepté, ou au-delà de ce qui était annoncé |

Une proposition attend 90 secondes ; acceptée, elle est oubliée après 30 minutes sans activité. Un refus vaut deux minutes pour
l'appareil qui l'a reçu. Les erreurs 413 et 429 portent une phrase que l'autre téléphone affiche.

**Découverte** : diffusion UDP sur le port 8037, question `36FM?`, réponse `36FM!`, seulement quand le partage est actif et pour un
appareil du même réseau.

## 4. Échanges avec Android

| Sens | Moyen |
|---|---|
| Ouvrir, partager, modifier un fichier | `ACTION_VIEW`, `ACTION_SEND`, `ACTION_SEND_MULTIPLE`, `ACTION_EDIT`, par `FileProvider` (`${applicationId}.fileprovider`) |
| Installer un `.apk` | `ACTION_VIEW` avec le type `application/vnd.android.package-archive`, après l'autorisation « applications inconnues » |
| Espaces cloud | `ACTION_OPEN_DOCUMENT_TREE`, accès gardé avec `takePersistableUriPermission` |
| Recevoir un fichier d'une autre application | non proposé en 2.7.0 |

## 5. Interfaces internes utiles aux essais

| Fonction | Rôle |
|---|---|
| `TreeCopier.run(sources, destDir, move, …)` | copie ou déplacement ; `Outcome.failed` nomme chaque échec |
| `TreeDeleter.delete(roots, …)` | suppression ; `Outcome.remaining` liste ce qui reste |
| `Archives.extract(archive, parent, password, …)` | extraction ; `Archives.describe(e)` traduit l'erreur |
| `VaultRepository.importFiles / restoreEntries / changePassword` | coffre |
| `HttpShareServer(context, hooks).start(port, adresse)` | serveur seul, sans écran ; port 0 : au hasard |
