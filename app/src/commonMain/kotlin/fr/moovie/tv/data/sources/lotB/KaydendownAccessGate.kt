package fr.moovie.tv.data.sources.lotB

import fr.moovie.tv.data.sources.AccessGatedExtractor
import fr.moovie.tv.data.sources.domaineHebergeur

/**
 * kaydendown.lol (et ses TLD voisins), plateforme « Byse » comme filemoon.
 *
 * Verdict : **contrôle d'accès, non contourné** (rendu null sans requête).
 *
 * Constaté le 09/12/2026 sur deux liens du relevé (`kaydendown.lol/e/<code>`) :
 *
 * - la page d'embed est une coquille SPA (fixture `kaydendown/embed_coquille.html`),
 *   sans URL de flux en clair ;
 * - le lecteur demande d'abord une preuve de travail avant toute lecture :
 *   `POST /api/videos/<code>/embed/captcha` rend un `pow_difficulty` (16 dans
 *   notre relevé), et la lecture (`embed/playback`) n'est accordée qu'après
 *   `captcha/verify`. Résoudre cette preuve à la place du lecteur est un
 *   contournement de contrôle d'accès, ce que l'application ne fait pas ;
 * - les deux codes du relevé répondent par ailleurs `video record missing`
 *   (`kaydendown/settings_introuvable.json`) : fichiers supprimés, donc aucun
 *   flux à espérer même sans le contrôle.
 *
 * Le domaine se revendique (la sonde affiche « échec » documenté, non « aucun
 * extracteur ») : un identifiant mort ou un contrôle changé se lisent alors dans
 * le relevé sans relancer l'enquête.
 */
internal fun kaydendownAccessGate(): AccessGatedExtractor = AccessGatedExtractor(
    hoster = "kaydendown",
    domaine = domaineHebergeur("kaydendown"),
    raison = "Coquille SPA Byse : preuve de travail (pow_difficulty) exigée avant la lecture. " +
        "Contrôle d'accès, non contourné. Fichiers du relevé supprimés.",
)
