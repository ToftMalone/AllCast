# 📺 Allcast

**L’écran du téléphone sur la TV, en deux gestes.**

Allcast trouve les TV et les box de votre Wi-Fi et leur envoie l’écran du téléphone : tout l’écran ou une seule
appli. Une photo ou une vidéo passe sur la TV de la même façon, sur l’écran dupliqué. Vous choisissez une TV, jamais un protocole : Allcast sait ce que comprend
chaque appareil (Google Cast, AirPlay, Miracast) et choisit seul le meilleur chemin.

> 🇬🇧 [English version](README.md)
>
> Du studio d’[All Radio Tools](https://github.com/ToftMalone/All-Radio-Tools) : même système de design, mêmes
> conventions.

---

## 🚧 Avancement

Allcast se construit étape par étape ([le plan](docs/PLAN.md)). Chaque étape ne livre que ce qui marche vraiment.

| Étape | Contenu | État |
| --- | --- | --- |
| 1 | Squelette, thème et tous les écrans de la maquette que l’appli garde, en clair et en sombre ; ce que les fonctions retirées avaient laissé (code, icônes, textes) nettoyé ; le dock flottant, les icônes et les animations rendus identiques à ceux d’All Radio Tools (trait des icônes, ombre du dock, écrasement et animation de l’onglet, cartes et lignes qui montent à l’apparition, bannières qui se déplient et se replient, transitions de page, retours haptiques, écran de lancement) | ✅ fait |
| 2 | Découverte : Google Cast et AirPlay sur le Wi-Fi (la réponse propre d’une TV Samsung donne son état d’alimentation), écrans Miracast en Wi-Fi Direct (tout récepteur WFD : TV, dongles, box, l’app Wireless Display de la Xbox ; jamais les téléphones, imprimantes ni sources ; cherchés chaque minute, chaque appareil vu et pourquoi il est listé ou non dans le journal technique, une fois par état, un échec de recherche qui dure une seule fois) ; une carte par TV, sans son protocole (dans la recherche non plus) : la toucher, ou toucher un résultat de recherche, la sélectionne sur l’accueil (le dock apparaît sans rien de choisi, son bouton de fermeture la désélectionne) et la carte liste les protocoles de la TV, celui qu’Allcast recommande marqué et présélectionné, un autre pouvant être choisi pour cette TV (oublié une fois désélectionnée) ; AirPlay demandé directement à une TV Cast (mDNS unicast, `/info`) ; classement automatique (allumée et libre, puis occupée, puis en veille) | ✅ fait, Freebox Player Pop vérifiée sur du vrai matériel ; la TV Philips Google TV trouvée en AirPlay (le propriétaire y recopie son écran) ; la Xbox (app Wireless Display) à vérifier |
| 3 | Moteur de diffusion : serveur local des flux de l’écran, capture de l’écran et du son, session, notification, tuile des réglages rapides ; quand un appareil refuse son meilleur protocole, le suivant est essayé (écran : d’abord les protocoles en direct, Google Cast puis la recopie d’écran propre à AirPlay, puis celui d’AirPlay, en différé de 15 à 20 s ; un protocole choisi par l’utilisateur passe en premier, le reste du classement ensuite) ; les pages de connexion et de l’écran nomment le protocole vraiment utilisé ; un journal technique dans les Réglages (en mémoire seulement) à copier pour le développeur, avec ce que la TV demande au téléphone (même en vain) ; la capture de l’écran tient d’un protocole à l’autre et d’une session à la suivante ; revenir dans l’appli pendant une diffusion n’affiche plus un écran noir pendant des secondes : les pages de la diffusion gardent sa TV le temps que la recherche la retrouve, les appareils trouvés restent listés au retour sur le même réseau, et le travail de la capture se fait hors du fil principal (une capture qui s’arrête pendant son démarrage répond aussitôt, sans laisser la diffusion attendre) ; le journal technique donne le temps entre le retour dans l’appli et sa première image ; pendant le partage d’écran, une photo ou une vidéo ouverte dans une galerie remplit la TV (« Photos en plein écran sur la TV » dans Réglages, avec l’accès aux données d’utilisation d’Android pour savoir que la galerie est devant ; la photo trouvée entre ses bandes noires, puis montrée seule) ; pendant que son son va à la TV, le téléphone est coupé, seulement une fois que la capture entend du vrai son et qu’un protocole le transporte (si couper le son coupe aussi la capture sur ce téléphone, son volume le plus bas à la place), et son volume est rendu quand la diffusion s’arrête, échoue, se met en pause ou passe à un protocole sans son, tant que la capture n’entend que du silence pendant 5 s (une appli qui interdit la capture s’entend alors sur le téléphone plutôt que nulle part), ou au démarrage suivant après un plantage ; sans l’autorisation d’enregistrer l’audio, la page de l’écran dit que le son reste sur le téléphone ; le journal technique dit si c’est du vrai son ou du silence qui est capturé, et chaque coupure et retour du volume, et dit clairement pourquoi le téléphone a été coupé ou non (ce qu’il attendait, Ne pas déranger, un volume fixe, une coupure refusée, qui essaie alors aussitôt le cran le plus bas) ; un volume du téléphone qui revient juste après la coupure, ou avec une touche de volume, est recoupé au lieu d’être pris pour celui de l’utilisateur ; tant que le son va à la TV, les touches de volume du téléphone et le panneau de volume règlent le volume de la TV (le volume du récepteur Google Cast, celui de l’écran en direct AirPlay en dB, comme le font les applis Google Cast ; le téléphone reste coupé ; une ligne de journal par série de touches ; vérifié sur l’ordinateur que les appuis transmis par Android arrivent à Allcast, et que les touches reviennent au téléphone à la fin de la diffusion même si la TV répond encore à l’une d’elles) ; « Synchro du son » sur la page de session décale le son par rapport à l’image de −300 à +300 ms par pas de 20 ms, gardée comme réglage de l’appli : tout de suite pour un son plus tard, la part de l’image (son plus tôt) à la prochaine connexion, pas sur l’écran en différé d’AirPlay, et la page dit lequel | ✅ fait ; le retour pendant une diffusion, les photos de la galerie en plein écran, la coupure du son du téléphone, les touches de volume sur la TV et la synchro du son, à vérifier sur le téléphone |
| 4 | Google Cast : duplication de l’écran | ✅ construit et testé sur ordinateur face à un récepteur simulé ; à vérifier sur la Freebox Player Pop ; la TV Philips Google TV dit ses applications de réception indisponibles : Allcast essaie quand même de les lancer une fois, puis passe au protocole suivant, avec l’état de la TV dans le journal technique ; pas réglé : à vérifier sur la TV (mode TV de base, Chromecast built-in, Android System WebView) |
| 5 | AirPlay : appairage par code, écran en direct, puis écran en différé | ✅ construit et testé sur ordinateur face à un récepteur simulé. La recopie d’écran propre à AirPlay, en direct, fonctionne sur la TV Philips du propriétaire (elle vise environ 0,1 s de retard au lieu de 6 à 20 s : l’heure de chaque image a 100 ms d’avance ; le retard lui-même pas mesuré), sur les récepteurs qui la prennent sans le FairPlay d’Apple (fonction de recopie d’écran, appairage à la HomeKit et pas de fonction FairPlay : la Philips, les TV Roku, LG et autres bâties sur le kit récepteur d’Apple) ; chaque image est chiffrée avec une clé issue de l’appairage par code, comme le fait l’émetteur libre doubletake sur une TV Roku de TCL dont les fonctions ne diffèrent de celles de la Philips que d’un bit ; le récepteur simulé déchiffre et vérifie chaque image ; le son du téléphone l’accompagne (construit, pas encore entendu sur la TV : le premier essai n’y a rien joué, et le téléphone jouait toujours) : de l’ALAC non compressé à 44,1 kHz dans le flux audio de la recopie d’écran d’AirPlay (du PCM pour une TV qui ne liste que le PCM), chaque paquet envoyé avec les deux d’avant comme l’annonce le SETUP, chiffré avec la clé propre à ce flux, calé sur l’horloge des images et joué 170 ms après la capture comme le font les émetteurs d’Apple en Wi-Fi (0,07 s après l’image), le volume de la TV pour le nouveau flux réglé juste après RECORD (demandé, puis renvoyé ; −20 dB s’il est inconnu ou coupé), du silence quand « Son sur la TV » est coupé ou que le son ne peut pas être capturé ; le récepteur simulé le déchiffre et vérifie chaque échantillon, la numérotation des paquets et les annonces d’horloge, un paquet qu’il dit perdu est renvoyé, une TV qui refuse la disposition du flux audio reçoit l’autre, et une TV qui refuse le son garde les images ; le journal technique donne le codec et le SETUP envoyés, la réponse et le volume de la TV, et la part des paquets qui portaient du vrai son ; elle compte comme envoyée, pas comme affichée à coup sûr, une fois que la TV a gardé le flux 3 s et demandé l’heure du téléphone (une TV qui ne la demande jamais passe à l’écran en différé d’AirPlay) ; le journal technique donne la réponse à chaque étape (SETUP, ports, images envoyées, leur délai entre capture et envoi, raison d’un refus de la TV) ; un arrêt pendant son démarrage ne laisse rien tourner ; une TV qui la refuse est écartée jusqu’à la fin de l’exécution de l’app et la diffusion passe à l’écran en différé d’AirPlay (Google Cast, quand la TV l’a, est essayé avant AirPlay). Écran en différé : sur la TV Philips, la connexion passe mais sa file de lecture répond à l’élément par « unhandledURL » (elle demande au téléphone d’aller chercher l’URL à sa place) et ne lit jamais la playlist : Allcast envoie alors le même flux par `/play` dans la même session (une file de lecture qui a aussi `/play` et ne demande rien dans les 5 s passe aussi par `/play`), et n’abandonne que si `/play` est refusé, répond lui aussi « unhandledURL » ou ne demande rien non plus dans les 5 s ; segments de 4 s et point de départ en direct valide, fin de session propre, rapports du récepteur dans le journal technique ; un récepteur qui accepte l’écran sans que sa position de lecture avance dans les 20 s (10 s s’il ne donne aucun signe de vie) est arrêté et la diffusion échoue (aucun protocole ne vient après) ; l’écran en différé à revérifier sur la Philips |
| 6 | Miracast : relais vers le panneau de diffusion du système (sur un Samsung, le sélecteur de Smart View lui-même, jamais les réglages Google Cast ; le journal technique dit ce qui s’est ouvert) | ✅ fait ; le sélecteur de Smart View à vérifier sur le Samsung du propriétaire |
| 7 | Finitions et release v0.1 : notes de version dans la forme d’All Radio Tools, APK signé publié sur GitHub (le secret de signature est lu quoi qu’on ait collé autour, et le journal dit ce qui a été écarté), mise à jour dans l’app vérifiée à chaque lancement, ce qu’un test garantit (silencieuse hors ligne) ; la release lance d’abord les tests unitaires et refuse un tag différent de la version de l’app, une CI lance les tests et la compilation debug à chaque push sur `main`, les GitHub Actions passent à Node 24 ; les messages qui disaient encore que la duplication et l’appairage AirPlay « arrivent dans une prochaine version » disent maintenant ce qui s’est vraiment passé (l’appareil a quitté le réseau, aucun de ses protocoles ne reçoit l’écran, la TV n’attend plus de code) | ✅ v0.1 publiée (signée avec la clé propre d’Allcast) ; Freebox Player Pop et renvoi vers Smart View pour Samsung et Xbox à vérifier sur la TV |
| 8 | La qualité vidéo dite telle qu’elle est : chaque protocole envoie la plus grande taille et la plus haute cadence que la TV dit accepter, que l’encodeur du téléphone sait faire et que les réglages permettent, et le journal technique dit ce que la TV a permis et ce qui est envoyé. La 4K seulement en Google Cast (la réponse de la TV doit la permettre), et proposée dans les Réglages seulement sur un téléphone dont l’encodeur fait la 4K et dont l’écran en a les lignes (« Jusqu’à la 4K quand le téléphone et la TV le permettent (Google Cast seulement) » ; ailleurs, une 4K choisie avant s’affiche et s’envoie en 1080p) ; l’écran en direct d’AirPlay reste à 1080p au plus (H.264 : au-delà, les émetteurs d’Apple n’envoient qu’en HEVC), son écran en différé à 1080p30. « Fluide » demande 60 i/s et les obtient là où la TV le permet (la réponse de Google Cast, le `maxFPS` d’AirPlay), sinon 30, comme le dit sa ligne dans les Réglages et sur la page de l’écran ; l’encodeur ne reçoit jamais plus d’images que la cadence convenue (un écran à 120 Hz n’en envoie plus 120) | ✅ construit et testé sur l’ordinateur face aux récepteurs simulés (une TV 4K à 60 Hz en Google Cast et en AirPlay) ; la 4K et les 60 i/s à vérifier sur une vraie TV et un vrai téléphone |

DLNA/UPnP (ancienne étape 5) et le récepteur navigateur web (ancienne étape 7) ont été construits, puis retirés à la
demande du propriétaire : Allcast garde Google Cast, AirPlay et Miracast. La diffusion de médias (l’onglet Médias
avec les photos, vidéos et musiques du téléphone, et le lecteur à distance) a été retirée aussi, à la demande du
propriétaire : Allcast diffuse seulement l’écran et ne demande plus l’accès à vos photos et vidéos.

Aujourd’hui, l’appli trouve les écrans autour d’elle et y duplique l’écran du téléphone. Elle ne garde aucun appareil
en mémoire : pas d’appareils enregistrés, pas d’historique, pas de priorité à régler. Le protocole choisi pour une TV n’est gardé que tant qu’elle est sélectionnée.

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
