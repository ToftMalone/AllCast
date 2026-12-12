# Allcast · plan de développement

> Statut : **proposé, en attente de validation**. Aucune ligne de code de l'appli n'est écrite avant l'accord explicite.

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

Sources de ce plan :

- `design/spec/` : spec chiffrée de la maquette (index + 4 familles d'écrans), relue et corrigée (24 corrections listées dans `00-index.md` §5).
- `docs/port-notes/` : notes de portage d'All Radio Tools (thème, coquille de l'appli, build/release/tests).
- `docs/research/` : faisabilité par protocole et plateforme Android, chaque rapport suivi d'une « Skeptic review » qui a tenté de réfuter ses affirmations clés.

## 1. Architecture

Un seul module `:app`, comme All Radio Tools (AGP 9.4.1, Kotlin 2.4.20, Compose BOM 2026.09.00, material3 1.5.0-alpha29, compileSdk 37.2, minSdk 31, targetSdk 37, JVM 17). Paquet proposé : `com.allcast`.

```
com.allcast
├─ AllcastApp, MainActivity, MainViewModel   NavState(appareil, page), réglages, découverte, session
├─ ui/theme        Color (Rose, Neutre, couleurs par protocole), Type, Theme, Symbols, Motion, Haptics
├─ ui/components   portés d'ART : SectionCard, MetricTile, InfoRow/InfoList, StatusChip, TechChip, IconChip,
│                  SegmentedRow, PillButton, StatePanel, AdviceCard, ShapeBadge, PulseRing, BlinkDot, rise/pop/fadeUp
│                  + nouveaux : DeviceCard, FloatingDock, TopBar, PinPad, MiniPlayer (retiré)…
├─ ui/home         accueil (grille, sélection, bouton express), dock, recherche
├─ ui/device       page appareil (onglets Écran / Médias, retiré), connexion, code AirPlay, session, Miracast
├─ ui/media        galerie, lecteur à distance, mini-lecteur (retiré)
├─ ui/states · ui/onboarding · ui/settings (+ journal des nouveautés) · ui/update
├─ data            SettingsRepository (DataStore), MediaRepository (MediaStore, retiré), Permissions
├─ discovery       mDNS (requêteur maison : _googlecast, _airplay, _raop), REST Samsung,
│                  Wi-Fi Direct (récepteurs Miracast), DeviceMerger (un appareil = une carte),
│                  DeviceRanker (classement fixe), ProtocolRanker (meilleur protocole par action)
├─ protocol        googlecast/ · airplay/ derrière une interface commune (Miracast : panneau du système)
├─ capture         MirrorService (service au premier plan mediaProjection), encodeur H.264, son AAC,
│                  détection d'image noire, FrameBus (un encodage, plusieurs sorties)
├─ stream          serveur HTTP/1.1 maison (Range, jeton par session), muxeurs fMP4 et MPEG-TS, HLS
├─ session         SessionManager (états, reconnexion, mesures), notification, tuile Réglages rapides
└─ update          mise à jour depuis les releases GitHub (portée d'ART)
```

Principes :

- 📺 **L'utilisateur choisit un appareil.** Chaque appareil regroupe ses points d'accès (protocole, adresse, capacités). Pour chaque action (écran, photo, vidéo, musique), `ProtocolRanker` prend le premier protocole de l'ordre de priorité qui sait la faire.
- 🎞️ **Un seul pipeline** : capture → encodage H.264/AAC une fois → `FrameBus` → sorties par protocole.
- 🔒 **Rien ne quitte le réseau local** : pas de Google Play services, pas d'analytics. Le serveur local a un jeton aléatoire par session, écoute seulement sur le Wi-Fi et s'arrête à la fin.

## 2. Faisabilité par protocole

| Protocole | Photos | Vidéos | Musique | Écran | Délai écran | Notes |
|---|---|---|---|---|---|---|
| Google Cast | ✅ | ✅ | ✅ | ✅ Cast Streaming | ≈ 0,1–0,4 s (à mesurer) | Default Media Receiver ; client CASTV2 maison |
| Navigateur (retiré) | ✅ | ✅ | ✅ | ✅ fMP4 + MSE | ≈ 0,3–1 s | iPhone : iOS 17.1 minimum |
| DLNA (retiré) | ✅ | ✅ selon formats | ✅ | ⚠️ flux MPEG-TS, selon la TV | ≈ 2–10 s, différé | chaque TV est testée avant d'annoncer l'écran |
| AirPlay | ⚠️ via lecteur vidéo | ✅ | ⚠️ récepteurs vidéo seulement | ⚠️ HLS en direct, différé | ≈ 5–10 s | vraie duplication impossible (FairPlay) |
| Miracast | — | — | — | ↪ Smart View / diffusion Android | système | aucune API pour les applis tierces |

## 3. Écarts avec la demande initiale (à valider)

1. **Google Cast sans le SDK officiel.** Les conditions du SDK imposent le bouton Cast officiel sur chaque page diffusable. Le SDK envoie des statistiques à Google (`CAST_SENDER_SDK`), dépend de Google Play services et ne sait pas se connecter par adresse IP. Proposition : client CASTV2 en Kotlin (port 8009). Les médias passent par le Default Media Receiver. L'écran passe par Cast Streaming vers le récepteur de duplication intégré de Google (`0F5096E8`, référence open source Open Screen). Rien à enregistrer dans la Google Cast Developer Console. Risque : ce protocole n'est pas documenté publiquement par Google. Repli possible : récepteur web personnalisé (MSE via WebSocket), qui demande la console (5 $) et un hébergement HTTPS.
2. **AirPlay.** Médias via la file de lecture AirPlay 2 et appairage par code PIN. L'écran est un flux HLS en direct, affiché « en différé (~5–10 s) ». Pas d'enceintes AirPlay (HomePod, Sonos) en v1. Identité d'émetteur honnête, sans se faire passer pour un appareil Apple.
3. **DLNA : écran en différé**, proposé seulement si la TV accepte le flux. (Retiré ensuite, voir la décision en tête.)
4. **Son de l'écran** : `AudioPlaybackCapture` exige l'accès au micro (`RECORD_AUDIO`), demandé seulement à l'activation de « Son sur la TV ». « Le téléphone reste silencieux » = coupure réelle du volume média, rétabli à la fin.
5. **Android 17** : la permission « Réseau local » (`ACCESS_LOCAL_NETWORK`) conditionne tout. Elle est demandée et vérifiée avant la recherche, pour qu'un refus ne s'affiche pas comme « aucun appareil ».

## 4. Étapes

| # | Étape | Livrable | Vérifié ici |
|---|---|---|---|
| 1 | Squelette, thème, tous les écrans sur données fictives | navigation complète, clair/sombre, EN + FR, CLAUDE.md, README, workflows de release (sans déclencher de release), mise à jour intégrée | compilation, captures Robolectric côte à côte avec la maquette |
| 2 | Découverte | mDNS (requêteur maison), SSDP (retiré), REST Samsung, Wi-Fi Direct (Miracast), fusion, classement fixe (aucun appareil retenu), permissions, états Wi-Fi/aucun appareil | tests unitaires (fusion, choix du protocole, analyse mDNS/SSDP) |
| 3 | Google Cast · médias | serveur HTTP local, galerie, CASTV2 + Default Media Receiver, lecteur, mini-lecteur, notification | tests unitaires (protocole, Range), test contre un serveur TLS simulé |
| 4 | Capture + Google Cast · écran | MirrorService, H.264, son, image noire, Cast Streaming, session complète, notification, tuile, reconnexion | tests du paquetage RTP/chiffrement, captures |
| 5 | Navigateur (retiré) | muxeur fMP4, WebSocket, page web MSE, QR + adresse | lecture réelle dans Chromium headless |
| 6 | DLNA (retiré) | AVTransport, RenderingControl, écran MPEG-TS différé | muxeur TS validé par ffprobe, tests SOAP |
| 7 | AirPlay | appairage PIN (SRP/Ed25519/ChaCha20), file de lecture, écran HLS différé | tests cryptographiques (vecteurs), HLS validé |
| 8 | Miracast | détection Wi-Fi Direct, renvoi vers Smart View / réglages | tests unitaires |
| 9 | Finitions et v1.0 | notes de version, release **sur accord explicite** | build release |

À chaque étape : commit et push sur `main`, notes de version au format d'All Radio Tools, APK de test envoyé, liste de ce qui marche / ne marche pas, et liste des essais à faire sur vrai matériel.
