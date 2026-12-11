# 📺 Allcast

**L’écran, les photos, les vidéos et la musique du téléphone sur la TV, en deux gestes.**

Allcast trouve les TV et les box de votre Wi-Fi et leur envoie ce que vous demandez : tout l’écran, une seule appli,
ou une photo, une vidéo, un morceau. Vous choisissez une TV, jamais un protocole : Allcast sait ce que comprend
chaque appareil (Google Cast, AirPlay, DLNA, Miracast) et choisit seul le meilleur chemin. Pas de TV sous la main ?
N’importe quel navigateur web du réseau peut aussi afficher votre écran.

> 🇬🇧 [English version](README.md)
>
> Du studio d’[All Radio Tools](https://github.com/ToftMalone/All-Radio-Tools) : même système de design, mêmes
> conventions.

---

## 🚧 Avancement

Allcast se construit étape par étape ([le plan](docs/PLAN.md)). Chaque étape ne livre que ce qui marche vraiment.

| Étape | Contenu | État |
| --- | --- | --- |
| 1 | Squelette, thème et tous les écrans de la maquette, en clair et en sombre | ✅ fait |
| 2 | Découverte : Google Cast, AirPlay, DLNA/UPnP et TV Samsung sur le Wi-Fi, écrans Miracast en Wi-Fi Direct ; une carte par TV, avec tous les protocoles auxquels elle répond ; AirPlay demandé directement à une TV Cast ou DLNA (mDNS unicast, `/info`) ; classement automatique (allumée et libre, puis occupée, puis en veille) | ✅ fait, Freebox Player Pop vérifiée sur du vrai matériel ; AirPlay de la TV Philips Google TV à revérifier |
| 3 | Moteur de diffusion : serveur local des médias, capture de l’écran et du son, session, notification, tuile des réglages rapides ; quand un appareil refuse son meilleur protocole, le suivant est essayé (écran : d’abord les protocoles en direct, Google Cast puis la recopie d’écran propre à AirPlay, puis le flux direct de DLNA, puis celui d’AirPlay, en différé de 15 à 20 s) ; un journal technique dans les Réglages (en mémoire seulement) à copier pour le développeur, avec ce que la TV demande au téléphone (même en vain) ; la capture de l’écran tient d’un protocole à l’autre et d’une session à la suivante | ✅ fait |
| 4 | Google Cast : photos, vidéos, musique, puis duplication de l’écran | ✅ construit et testé sur ordinateur face à un récepteur simulé ; à vérifier sur la Freebox Player Pop ; la TV Philips Google TV dit ses applications de réception indisponibles : Allcast essaie quand même de les lancer une fois, puis passe au protocole suivant, avec l’état de la TV dans le journal technique ; pas réglé : à vérifier sur la TV (mode TV de base, Chromecast built-in, Android System WebView) |
| 5 | DLNA : médias, puis écran en différé | ✅ construit et testé sur ordinateur face à un lecteur simulé ; photos et vidéos passent sur la TV Philips Google TV, mais une courte vidéo met longtemps à démarrer, cause pas encore trouvée : le journal technique note désormais chaque lecture du fichier par la TV (plage, octets, débit), pour que le prochain journal montre où passe le temps ; le fichier est aussi servi à la TV sans second passage par le téléphone. L’écran en différé passe sur la Philips, mais avec 6 à 7 s de retard : son lecteur (GStreamer playbin3, reproduit sur un banc d’essai) garde environ 7 s de flux quel que soit le débit, si bien que le remplissage par des paquets vides ne servait à rien et a été retiré ; une fois que la TV lit, l’horloge du flux tourne désormais à mi-vitesse jusqu’à ce que la TV ait rattrapé son retard (image accélérée pendant environ 12 s, sans le son entre-temps), vérifié chaque seconde sur la position de la TV et arrêté pour de bon au premier signe de remise en mémoire tampon, ce qui devrait ramener le retard à 1,5 s environ ; une TV qui ne prouve pas qu’elle lit dans les 15 s (PLAYING, et sa position qui avance ou le flux lu sans à-coups) est arrêtée et la diffusion passe au protocole suivant ; le journal technique donne le délai entre la requête de la TV et PLAYING, le rattrapage pas à pas (ou pourquoi il n’a pas eu lieu), et les formats que la TV dit accepter, en entier ; à revérifier |
| 6 | AirPlay : appairage par code, médias, écran en direct, puis écran en différé | ✅ construit et testé sur ordinateur face à un récepteur simulé. Nouveau, pas encore essayé sur une vraie TV : la recopie d’écran propre à AirPlay, en direct (elle vise environ 0,1 s de retard au lieu de 6 à 20 s : l’heure de chaque image a 100 ms d’avance ; pas mesuré sur une TV), sur les récepteurs qui la prennent sans le FairPlay d’Apple (fonction de recopie d’écran, appairage à la HomeKit et pas de fonction FairPlay : la Philips, les TV Roku, LG et autres bâties sur le kit récepteur d’Apple) ; chaque image est chiffrée avec une clé issue de l’appairage par code, comme le fait l’émetteur libre doubletake sur une TV Roku de TCL dont les fonctions ne diffèrent de celles de la Philips que d’un bit ; elle passe avant DLNA ; le récepteur simulé déchiffre et vérifie chaque image ; pas encore de son par ce chemin ; elle compte comme envoyée, pas comme affichée à coup sûr, une fois que la TV a gardé le flux 3 s et demandé l’heure du téléphone (une TV qui ne la demande jamais passe à DLNA) ; le journal technique donne la réponse à chaque étape (SETUP, ports, images envoyées, leur délai entre capture et envoi, raison d’un refus de la TV) ; un arrêt pendant son démarrage ne laisse rien tourner ; une TV qui la refuse est écartée jusqu’à la fin de l’exécution de l’app et la diffusion passe à DLNA. Écran en différé : sur la TV Philips, la connexion passe mais sa file de lecture répond à l’élément par « unhandledURL » (elle demande au téléphone d’aller chercher l’URL à sa place) et ne lit jamais la playlist : Allcast envoie alors le même flux (ou le même fichier) par `/play` dans la même session (une file de lecture qui a aussi `/play` et ne demande rien dans les 5 s passe aussi par `/play`), et n’abandonne que si `/play` est refusé, répond lui aussi « unhandledURL » ou ne demande rien non plus dans les 5 s ; segments de 4 s et point de départ en direct valide, fin de session propre, rapports du récepteur dans le journal technique ; un récepteur qui accepte l’écran sans que sa position de lecture avance dans les 20 s (10 s s’il ne donne aucun signe de vie) est arrêté et la diffusion passe au protocole suivant (DLNA) ; à revérifier |
| 7 | Récepteur navigateur web (QR code) | ✅ construit et testé de bout en bout dans un vrai navigateur (Chromium) |
| 8 | Miracast : relais vers le panneau de diffusion du système (fait), photos et vidéos sur l’écran connecté | 🛠️ |

Aujourd’hui, l’appli trouve les écrans autour d’elle, montre vos vraies photos, vidéos et musiques, et dit clairement
que la diffusion arrive dans la prochaine version. Elle ne garde aucun appareil en mémoire : pas d’appareils
enregistrés, pas d’historique, pas de priorité à régler.

---

## 📲 Installer

1. Téléchargez le dernier `Allcast-vX.Y.apk` sur la page [Releases](https://github.com/ToftMalone/AllCast/releases).
2. Autorisez les installations depuis cette source quand Android le demande.
3. Les mises à jour suivantes sont proposées **dans l’appli** : elle compare sa version à la dernière release GitHub.

**Prérequis :** Android 12 ou plus récent (API 31). L’appli cible Android 17.

---

## 🔒 Vie privée

- Pas de compte, pas de statistiques, pas de pub, pas de services Google Play.
- Ce que vous diffusez reste sur votre réseau local. Seules en sortent la recherche de mise à jour (API de GitHub)
  et ce qu’un protocole exige lui-même.

---

## 🛠️ Compiler

```
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Les tests de captures rendent chaque écran dans le cadre de la maquette (`app/build/screenshots/`) ;
`scripts/compare.py` en place un à côté de son rendu de maquette tiré de `design/maquette-png/`.

## 📄 Licence

[GPL-3.0](LICENSE)
