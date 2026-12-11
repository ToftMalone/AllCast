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
| 1 | Squelette, thème et tous les écrans sur les données de démonstration de la maquette | 🛠️ en cours |
| 2 | Découverte des appareils (mDNS, SSDP, Wi-Fi Direct, par adresse IP) | ⏳ |
| 3 | Google Cast : photos, vidéos, musique | ⏳ |
| 4 | Capture d’écran, duplication Google Cast, session, notification, tuile des réglages rapides | ⏳ |
| 5 | Récepteur navigateur web | ⏳ |
| 6 | DLNA | ⏳ |
| 7 | AirPlay | ⏳ |
| 8 | Miracast (relais vers le panneau de diffusion du système) | ⏳ |

Tant que la découverte n’est pas là, l’appli montre les appareils et médias de démonstration de la maquette : rien
n’est encore envoyé à une TV.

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
