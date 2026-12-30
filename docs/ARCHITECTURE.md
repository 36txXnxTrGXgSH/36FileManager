# Architecture

> Version 2.7.0. Vue d'ensemble pour s'orienter ; le détail par fichier est au § 4 de [DOSSIER-PROJET.md](../DOSSIER-PROJET.md).

## 1. Principe

Une application à module unique, sans injection de dépendances, sans base de données et sans bibliothèque de navigation.
Un seul `ViewModel` porte l'état des écrans ; les objets de `data/` font le travail sur les fichiers et ne connaissent pas l'écran.

```mermaid
flowchart TD
    subgraph ecran["Écran (Compose)"]
        MA[MainActivity] --> EC[ui/screens et ui/components]
    end
    EC --> VM[FmViewModel : tout l'état]
    VM --> OP[Operation : l'opération en cours]
    OP --> OS[OperationService : premier plan]
    VM --> FI["Fichiers : StorageRepo, TreeCopier, TreeDeleter, FileOperations, Archives, FileSearch"]
    VM --> CO["Coffre : VaultRepository, VaultCrypto"]
    VM --> RE["SmbRepository, CloudRepository"]
    VM --> SR[ShareRepository]
    APP[FmApplication] --> SR
    SR --> SV[HttpShareServer]
    SR --> SS[ShareService : premier plan]
    SV --> FI
    PC[Navigateur du PC] -->|HTTP 8036| SV
```

## 2. Qui vit combien de temps

| Élément | Durée de vie | Pourquoi |
|---|---|---|
| `MainActivity`, écrans | l'écran | recréés à volonté |
| `FmViewModel` | l'écran (survit à la rotation) | le dossier ouvert est aussi gardé dans `SavedStateHandle`, si Android ferme l'application |
| `ui/Operation` | le processus | une copie continue écran fermé, et se retrouve en rouvrant |
| `ShareRepository`, serveur web | le processus (portés par `FmApplication`) | le partage continue écran fermé |
| `OperationService`, `ShareService` | tant qu'il y a du travail | empêchent Android de geler l'application |
| `ScrollPositions`, caches de miniatures | le processus | place retrouvée dans les listes |

## 3. Fils d'exécution

- **Fil principal** : affichage, état Compose, décisions. Aucune lecture de disque.
- **`Dispatchers.IO`** : listages, réglages chiffrés, opérations courtes.
- **Réserves propres** : `TreeCopier` (4 fils d'écriture), `TreeScanner` et `TreeDeleter` (parcours parallèle), extraction
  (écritures en file), miniatures (nombre de décodages limité), serveur web (12 fils, 24 connexions).
- **Une seule opération lourde à la fois** : `Operation.running` refuse la seconde.

## 4. Parcours principaux

### 4.1 Ouvrir un dossier
`openPath` → `reload` (fil IO : `StorageRepo.list`) → l'écran n'affiche la liste que si elle correspond au dossier dont il porte
le nom (`listedPath`). Un dossier illisible donne `folderProblem`, jamais « Dossier vide ».

### 4.2 Une opération longue (copie, extraction, coffre, réseau)
1. `runByteOperation` refuse si une autre tourne, démarre `OperationService`, prend un verrou processeur.
2. Le travail reçoit deux fonctions : `report(nom, octets, total)` et `cancelled()`.
3. Fin, échec ou annulation : message, service arrêté, écran rafraîchi. L'opération appartient au processus : fermer l'écran ne
   l'arrête pas.

### 4.3 Déplacer sans rien perdre (`TreeCopier`)
Renommage si possible ; sinon inventaire → copie (gros fichiers sous un nom `.incomplet`, `force(true)` en fin de fichier) →
vérification → effacement des seuls éléments inventoriés et inchangés. Annuler retire les fichiers écrits, puis les dossiers créés
s'ils sont vides.

### 4.4 Partage avec le PC
`ShareRepository.start` choisit l'interface Wi-Fi, ouvre `HttpShareServer` sur cette seule adresse, démarre `ShareService`.
Perte du réseau : pause ; reprise sur le même réseau dans les 10 minutes, sinon arrêt réel. Détail des routes : [API.md](API.md).

### 4.5 Coffre
Contenu chiffré écrit sous un nom provisoire → liste enregistrée (l'ancienne gardée) → original effacé. Verrouillage après
60 secondes hors de l'application. Format : [DATA_MODEL.md](DATA_MODEL.md).

## 5. Dépendances notables

| Bibliothèque | Rôle | Remarque |
|---|---|---|
| junrar, zip4j, commons-compress, xz | archives | chacune pour les formats qu'elle lit le mieux |
| smbj, dcerpc | lecteurs réseau SMB 2/3 | pas de SMB 1 |
| Bouncy Castle | algorithmes demandés par smbj | |
| zxing core | QR code du partage | |
| androidx.biometric | empreinte pour le coffre | |

Aucune n'accède à Internet d'elle-même. Licences : [LICENSING.md](LICENSING.md).

## 6. Choix assumés

| Choix | Raison | Limite connue |
|---|---|---|
| Un seul `ViewModel` (2 600 lignes) | les actions traversent tous les domaines | fichier long ; à découper seul, dans une version à part |
| Serveur HTTP écrit à la main | pas de dépendance, tout est contrôlé | toute évolution demande des tests (`PartageTest`) |
| Pas de R8 (`isMinifyEnabled = false`) | smbj et dcerpc travaillent par réflexion | APK plus gros d'un tiers environ |
| Pas de lecteur multimédia | remis aux applications installées | |
| HTTP et non HTTPS | pas de certificat valable pour une adresse locale | à n'utiliser que sur un Wi-Fi de confiance |
