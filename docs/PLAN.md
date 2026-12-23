# Allcast · plan de développement

> Statut : **validé, puis construit.** La v0.5 est publiée (décembre 2026). Où en est chaque étape : le tableau d'état
> du README (11 étapes), qui fait foi ; la correspondance avec les étapes de ce plan est au §4. Ce plan garde
> l'architecture et les principes ; ce qui a changé depuis sa validation est dit ci-dessous.

> **Décision du propriétaire (décembre 2026) : DLNA/UPnP et le mode navigateur sont retirés de l'appli.** Allcast garde
> Google Cast, AirPlay et Miracast (relais vers le panneau de diffusion du système). DLNA gardait 6 à 7 s de retard sur
> l'écran de la TV Philips, alors que la recopie d'écran en direct d'AirPlay y fonctionne ; le mode navigateur ne
> servait pas. Le code, la découverte SSDP/UPnP, la page web, le QR code et leurs textes sont supprimés ; les rapports
> de `docs/research/` restent, marqués comme tels. Les lignes Navigateur et DLNA ci-dessous restent pour l'historique.

> **Décision du propriétaire (décembre 2026) : la diffusion de médias est retirée de l'appli.** Allcast diffuse
> l'écran du téléphone, rien d'autre : plus d'onglet Médias, de galerie, de lecteur à distance ni de mini-lecteur, plus
> d'accès aux photos et vidéos du téléphone (`READ_MEDIA_*`). Une photo ou une vidéo passe sur la TV par la duplication
> de l'écran. Le code (galerie, `MediaRepository`, lecteur, service de lecture, chargement Default Media Receiver de
> Google Cast, `/play` de fichiers et photos d'AirPlay) et ses textes sont supprimés ; le flux HLS de l'écran différé
> d'AirPlay reste. Les colonnes Photos, Vidéos et Musique et l'étape 3 ci-dessous restent pour l'historique.

> **Décision du propriétaire (décembre 2026, après la précédente) : « Photos et vidéos » revient, autrement.** Sur la
> page de la TV, un troisième choix à côté d'« Écran entier » et d'« Une seule appli » (`ScreenSource.Media`) : la
> galerie s'affiche dans Allcast, et ce qu'on y touche passe sur la TV. Tant que rien n'est choisi, la TV affiche
> « Choix de la photo en cours » ; ensuite elle garde la dernière image pendant qu'on en cherche une autre. Ce n'est pas
> l'ancien code : aucun fichier n'est servi ni lu par la TV. Le téléphone dessine la photo ou la vidéo et l'envoie par
> la même session que l'écran (`capture/media/`, `docs/cast-core.md` §6), sans MediaProjection, donc aussi téléphone
> verrouillé. Images et vidéos seulement, pas de musique ; `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO` (accès partiel
> compris) demandés à l'ouverture de la galerie. Miracast n'a pas ce mode : le panneau du système ne diffuse que
> l'écran.

Sources de ce plan :

- `design/spec/` : spec chiffrée de la maquette (index + 4 familles d'écrans), relue et corrigée (24 corrections listées dans `00-index.md` §5).
- `docs/port-notes/` : notes de portage d'All Radio Tools (thème, coquille de l'appli, build/release/tests).
- `docs/research/` : faisabilité par protocole et plateforme Android, chaque rapport suivi d'une « Skeptic review » qui a tenté de réfuter ses affirmations clés.

## 1. Architecture

Un seul module `:app`, comme All Radio Tools (AGP 9.4.1, Kotlin 2.4.20, Compose BOM 2026.09.00, material3 1.5.0-alpha29, compileSdk 37.2, minSdk 31, targetSdk 37, JVM 17). Paquet : `com.allcast`.

```
com.allcast
├─ AllcastApplication, MainActivity, MainViewModel   NavState (appareil, page), réglages, découverte, session
├─ ui/AllcastApp   la coquille : hôte des pages, transformation de conteneur, dock flottant, snackbar
├─ ui/theme        Color (Rose, Neutre, dynamique, couleurs par protocole), Type (Txt), Theme, Symbols (Sym)
├─ ui/components   un composable par composant de la spec : barres, boutons, cartes, puces, contrôles,
│                  animations (identiques à All Radio Tools), formes, états, symboles
├─ ui/home         accueil (cartes : un appui ouvre la page de l’appareil, rien n’y est sélectionné), recherche,
│                  accès au réseau local
├─ ui/device       page Écran (écran entier ou une seule appli, choix du protocole, « Dupliquer l’écran »), connexion, code AirPlay
├─ ui/media        « Photos et vidéos » : la galerie par jour, l'accès, la barre de ce qui est sur la TV
├─ ui/session      session en cours, infos, aperçu en direct
├─ ui/miracast     relais vers le panneau de diffusion du système (Smart View sur un Samsung), autres états
├─ ui/onboarding · ui/settings (+ journal technique) · ui/update
├─ model           Device, Protocol, MirrorChoice, Session
├─ data            SettingsRepository (DataStore : les préférences de l'appli, jamais un appareil),
│                  MediaRepository (photos et vidéos du téléphone, lues dans MediaStore, rien n'est gardé)
├─ discovery       mDNS (requêteur maison : _googlecast, _airplay, _raop), REST Samsung, `/info` AirPlay,
│                  Wi-Fi Direct (récepteurs Miracast), DeviceMerger (un appareil = une carte),
│                  DeviceRanker (classement fixe des appareils)
├─ cast            CastApi (l'interface commune des protocoles), Protocols.kt (leur enregistrement),
│                  CastRegistry (mirrorOptions : les protocoles d'un appareil, du recommandé au dernier),
│                  CastController (sessions, repli sur le protocole suivant, reconnexion, pause),
│                  CastJournal (journal technique, en mémoire), SoundControl, SessionGuards (appels, verrouillage, chaleur)
├─ protocol        googlecast/ · airplay/ (Miracast : panneau du système, aucune API)
├─ capture         MirrorService (service au premier plan mediaProjection), encodeur H.264, son,
│                  détection d'image noire, FrameBus (un encodage, plusieurs sorties), sourdine du téléphone,
│                  touches de volume vers la TV, focus/ (photos de la galerie en plein écran),
│                  media/ (photos et vidéos choisies dans Allcast)
├─ stream          serveur HTTP/1.1 maison (Range, jeton par session), muxeur MPEG-TS, HLS (écran différé d'AirPlay)
├─ session         notification, tuile Réglages rapides
├─ update          mise à jour depuis les releases GitHub (portée d'ART)
└─ util            textes (S(), P()), formats
```

Principes :

- 📺 **L'utilisateur choisit un appareil.** Chaque appareil regroupe ses points d'accès (protocole, adresse, capacités). Allcast classe ses protocoles par une logique fixe (état, capacités, le direct avant le différé, ce qui a échoué pendant cette exécution) : `CastRegistry.mirrorOptions` recommande et présélectionne le premier. L'utilisateur peut prendre un autre protocole de l'appareil choisi ; s'il échoue, le cœur passe au reste du classement. Rien n'en est retenu, ni d'un lancement à l'autre ni d'une sélection à l'autre (amnésique), et il n'y a pas d'ordre de priorité réglé par l'utilisateur.
- 🧠 **Amnésique** : aucun appareil n'est gardé (ni enregistré, ni favori, ni renommé, ni récent, ni ajouté par adresse IP). Seules les préférences de l'appli (thème, couleurs…) sont enregistrées.
- 🎞️ **Un seul pipeline** : capture → encodage H.264/AAC une fois → `FrameBus` → sorties par protocole.
- 🔒 **Rien ne quitte le réseau local** : pas de Google Play services, pas d'analytics. Le serveur local a un jeton aléatoire par session, écoute seulement sur le Wi-Fi et s'arrête à la fin.

## 2. Faisabilité par protocole

| Protocole | Photos | Vidéos | Musique | Écran | Délai écran | Notes |
|---|---|---|---|---|---|---|
| Google Cast | ✅ | ✅ | ✅ | ✅ Cast Streaming | ≈ 0,1 s (constaté sur le Freebox Player Pop) | Default Media Receiver ; client CASTV2 maison |
| Navigateur (retiré) | ✅ | ✅ | ✅ | ✅ fMP4 + MSE | ≈ 0,3–1 s | iPhone : iOS 17.1 minimum |
| DLNA (retiré) | ✅ | ✅ selon formats | ✅ | ⚠️ flux MPEG-TS, selon la TV | ≈ 2–10 s, différé | chaque TV est testée avant d'annoncer l'écran |
| AirPlay | ⚠️ via lecteur vidéo | ✅ | ⚠️ récepteurs vidéo seulement | ✅ recopie d'écran en direct (type 110, sans FairPlay) ; sinon HLS différé | direct : ≈ 0,1 s visé (non mesuré) ; différé : 15–20 s | le direct marche sur la TV Philips du propriétaire ; il vise les récepteurs qui le prennent sans FairPlay (TV bâties sur le kit de récepteur d'Apple : Roku, LG…) ; son envoyé avec, entendu sur la TV Philips du propriétaire ; un récepteur qui refuse le direct reçoit l'écran différé |
| Miracast | — | — | — | ↪ Smart View / diffusion Android | système | aucune API pour les applis tierces |

## 3. Écarts avec la demande initiale (validés)

1. **Google Cast sans le SDK officiel.** Les conditions du SDK imposent le bouton Cast officiel sur chaque page diffusable. Le SDK envoie des statistiques à Google (`CAST_SENDER_SDK`), dépend de Google Play services et ne sait pas se connecter par adresse IP. Proposition : client CASTV2 en Kotlin (port 8009). Les médias passent par le Default Media Receiver (depuis : retirés avec la diffusion de médias). L'écran passe par Cast Streaming vers le récepteur de duplication intégré de Google (`0F5096E8`, référence open source Open Screen). Rien à enregistrer dans la Google Cast Developer Console. Risque : ce protocole n'est pas documenté publiquement par Google. Repli possible : récepteur web personnalisé (MSE via WebSocket), qui demande la console (5 $) et un hébergement HTTPS.
2. **AirPlay.** Médias via la file de lecture AirPlay 2 et appairage par code PIN. L'écran est un flux HLS en direct, affiché « en différé (~5–10 s) ». (Depuis : les médias sont retirés, et la recopie d'écran en direct d'AirPlay, type 110 sans FairPlay, marche sur la TV Philips du propriétaire ; le HLS différé reste, en repli.) Pas d'enceintes AirPlay (HomePod, Sonos) en v1. Identité d'émetteur honnête, sans se faire passer pour un appareil Apple.
3. **DLNA : écran en différé**, proposé seulement si la TV accepte le flux. (Retiré ensuite, voir la décision en tête.)
4. **Son de l'écran** : `AudioPlaybackCapture` exige l'accès au micro (`RECORD_AUDIO`), demandé seulement à l'activation de « Son sur la TV ». « Le téléphone reste silencieux » = coupure réelle du volume média, rétabli à la fin.
5. **Android 17** : la permission « Réseau local » (`ACCESS_LOCAL_NETWORK`) conditionne tout. Elle est demandée et vérifiée avant la recherche, pour qu'un refus ne s'affiche pas comme « aucun appareil ».

## 4. Étapes

La colonne README donne l'étape correspondante du tableau d'état du README : il en compte 11 (les étapes 9 à 11, l'Aide, les retraits et l'audit, sont venues ensuite) et dit où en est chacune
(ce qui est fait, ce qui reste à vérifier sur le vrai matériel). Les étapes retirées n'y figurent pas, et la qualité
vidéo y a été ajoutée ensuite.

| # | Étape | Livrable | Vérifié ici | README |
|---|---|---|---|---|
| 1 | Squelette, thème, tous les écrans sur données fictives | navigation complète, clair/sombre, EN + FR, CLAUDE.md, README, workflows de release (sans déclencher de release), mise à jour intégrée | compilation, captures Robolectric côte à côte avec la maquette | 1 |
| 2 | Découverte | mDNS (requêteur maison), SSDP (retiré avec DLNA, revenu après la v0.7 seulement pour repérer les TV Roku, LG webOS et Panasonic), REST Samsung, Wi-Fi Direct (Miracast), fusion, classement fixe (aucun appareil retenu), permissions, états Wi-Fi/aucun appareil | tests unitaires (fusion, choix du protocole, analyse mDNS/SSDP) | 2 |
| 3 | Google Cast · médias (retiré, sauf le serveur HTTP local) | serveur HTTP local, galerie, CASTV2 + Default Media Receiver, lecteur, mini-lecteur, notification | tests unitaires (protocole, Range), test contre un serveur TLS simulé | 3 pour le serveur HTTP local ; le reste retiré |
| — | Photos et vidéos (ajoutée ensuite) | galerie dans l'appli, « Choix de la photo en cours » sur la TV, dernière image gardée, vidéos (lecture, position, son), passage depuis une diffusion d'écran | tests unitaires (ordre, choix, pauses), captures Robolectric ; ni téléphone ni TV réels | 10 |
| 4 | Capture + Google Cast · écran | MirrorService, H.264, son, image noire, Cast Streaming, session complète, notification, tuile, reconnexion | tests du paquetage RTP/chiffrement, captures | 3 (capture, session, notification, tuile, reconnexion) et 4 (Google Cast) |
| 5 | Navigateur (retiré) | muxeur fMP4, WebSocket, page web MSE, QR + adresse | lecture réelle dans Chromium headless | — |
| 6 | DLNA (retiré) | AVTransport, RenderingControl, écran MPEG-TS différé | muxeur TS validé par ffprobe, tests SOAP | — (le muxeur TS reste, pour l'écran différé d'AirPlay) |
| 7 | AirPlay | appairage par code (SRP/Ed25519/ChaCha20), recopie d'écran en direct (type 110) et son, écran HLS différé (file de lecture, puis `/play`) | tests cryptographiques (vecteurs), récepteur simulé, HLS validé | 5 |
| 8 | Miracast | détection Wi-Fi Direct, renvoi vers Smart View / panneau de diffusion du système | tests unitaires | 6 |
| 9 | Finitions et première release (prévue v1.0, publiée en v0.1) | notes de version, release **sur accord explicite** | build release | 7 (v0.1 publiée) |
| — | Qualité vidéo (ajoutée ensuite) | la plus grande taille et la plus haute cadence que la TV, l'encodeur et les réglages permettent ; 4K sur Google Cast quand le téléphone et la TV le permettent, 60 i/s seulement là où la TV les accepte | récepteurs simulés (TV 4K 60 Hz) | 8 |

À chaque étape : commit et push sur `main`, notes de version au format d'All Radio Tools, APK de test envoyé, liste de ce qui marche / ne marche pas, et liste des essais à faire sur vrai matériel.
