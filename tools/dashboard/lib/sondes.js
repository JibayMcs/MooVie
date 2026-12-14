'use strict';

// Ce que le tableau de bord fait des sondes : relever, tracer, vérifier des
// URL, résumer l'historique. Aucune sonde n'est écrite ici : tout passe par le
// lanceur, qui exécute le vrai code de l'application.
//
// Règle centrale : une seule exécution de sonde à la fois, quel que soit le
// déclencheur (planification, page, outil MCP). Un déclenchement pendant une
// exécution est refusé, jamais mis en file : le relevé en cours est déjà
// l'information la plus fraîche qu'on puisse donner.

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const https = require('node:https');
const diagnostic = require('../diagnose.js');
const { CLASSES_RELEVE, commandeSondes, executeCommande } = require('./lanceur.js');
const { verifieCibles } = require('./cibles.js');
const { connaissancesHebergeurs } = require('./hebergeurs.js');

/** Nombre de relevés gardés par défaut dans history.jsonl (rotation au-delà). */
const HISTORIQUE_MAX = 2000;

/** Ce qu'on garde de la sortie d'une sonde pour la réponse d'un outil. */
const LIGNES_SORTIE = 400;
const CARACTERES_SORTIE = 60000;

function queue(sortie) {
  const fin = sortie.split('\n').slice(-LIGNES_SORTIE).join('\n');
  return fin.length > CARACTERES_SORTIE ? fin.slice(-CARACTERES_SORTIE) : fin;
}

function litJson(f) {
  try {
    return JSON.parse(fs.readFileSync(f, 'utf8'));
  } catch {
    return null;
  }
}

/** Les fichiers `.kt` de `app/src`, relatifs à la racine, pour nommer les fichiers à corriger. */
function listeFichiersKt(racine) {
  const sortie = [];
  const marche = (dossier) => {
    let entrees;
    try {
      entrees = fs.readdirSync(dossier, { withFileTypes: true });
    } catch {
      return;
    }
    for (const e of entrees) {
      const p = path.join(dossier, e.name);
      if (e.isDirectory()) {
        if (e.name !== 'build') marche(p);
      } else if (e.name.endsWith('.kt')) {
        sortie.push(path.relative(racine, p).split(path.sep).join('/'));
      }
    }
  };
  marche(path.join(racine, 'app', 'src'));
  return sortie;
}

/** Ce que le diagnostic lit dans le code : les fichiers, et les hébergeurs connus. */
function litCode(racine) {
  const fichiers = listeFichiersKt(racine);
  return { fichiers, connus: connaissancesHebergeurs(racine, fichiers) };
}

/** Envoie un message au webhook Discord. Un échec n'est pas fatal : le relevé est écrit. */
function envoieAlerte(url, contenu, log) {
  const corps = JSON.stringify({ username: 'Moo-vie · sources', content: contenu });
  const req = https.request(
    url,
    { method: 'POST', headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(corps) } },
    (res) => {
      // Discord répond 204 sans corps quand tout va bien.
      if (res.statusCode >= 200 && res.statusCode < 300) log.log('[alerte] envoyée');
      else log.error(`[alerte] refusée : HTTP ${res.statusCode}`);
      res.resume();
    },
  );
  req.on('error', (e) => log.error(`[alerte] échec réseau : ${e.message}`));
  req.end(corps);
}

/** La vue d'un relevé qu'exposent les outils : jamais la configuration. */
function resumeLecture(s) {
  const domaines = Array.isArray(s.domains)
    ? s.domains.map((d) => ({
      provider: d.provider,
      origin: d.origin,
      status: d.status,
      code: d.code ?? null,
      redirectTo: d.redirectTo ?? null,
      alive: Boolean(d.alive),
    }))
    : null;
  return {
    at: s.at,
    catalogues: (s.providers ?? []).map((p) => ({ name: p.name, alive: Boolean(p.alive), titles: p.titles ?? null })),
    hebergeurs: (s.hosters ?? []).map((h) => ({
      name: h.name,
      alive: Boolean(h.alive),
      playable: h.playable ?? null,
      resolved: h.resolved ?? null,
      tested: h.tested ?? null,
      challenged: h.challenged ?? null,
      deleted: h.deleted ?? null,
    })),
    domaines,
    redondance: diagnostic.fragilesDe(s.redundancy),
    couvertureHebergeurs: Array.isArray(s.hostercoverage)
      ? s.hostercoverage.map((h) => ({ name: h.name, links: h.links, claimed: h.claimed, sniffed: h.sniffed, none: h.none, failed: h.failed, challenged: h.challenged ?? null, deleted: h.deleted ?? null }))
      : null,
    couverture: s.coverage ?? null,
  };
}

/**
 * @param {object} options
 * @param {object} options.config configuration validée (chargeConfig)
 * @param {string} options.racine racine du dépôt
 * @param {Function} [options.lanceur] exécuteur de commandes (injecté en test)
 * @param {object} [options.log] console-like
 * @param {Function} [options.resoudre] résolveur de noms pour verifieUrls (injecté en test)
 */
function creeSondes({ config, racine, lanceur = executeCommande, log = console, resoudre }) {
  const historique = path.join(config.dataDir, 'history.jsonl');
  // Plafonds d'une exécution (minutes). Défauts identiques à ceux de lib/config.js.
  const delaiReleve = config.readingTimeoutMinutes ?? 20;
  const delaiTrace = config.traceTimeoutMinutes ?? 5;
  let occupe = false;

  /** Refuse, sans attendre, si une sonde tourne déjà. */
  async function exclusif(travail) {
    if (occupe) return { error: 'une sonde est déjà en cours : réessayer quand elle sera terminée' };
    occupe = true;
    try {
      return await travail();
    } finally {
      occupe = false;
    }
  }

  /**
   * Exécute un jeu de sondes dans un dossier neuf et temporaire, puis le
   * supprime. `props(dossier)` fournit les propriétés `moovie.*` propres au
   * jeu ; `traite(resultat, dossier)` lit ce qu'il a déposé.
   */
  async function lanceJeu({ classes, props = () => ({}), traite, delaiMinutes }) {
    const dossier = fs.mkdtempSync(path.join(os.tmpdir(), 'moovie-report-'));
    try {
      const commande = commandeSondes(config, {
        classes,
        racine,
        props: { 'moovie.probe': '1', 'moovie.report': dossier, ...props(dossier) },
      });
      const resultat = await lanceur(commande, { delaiMs: delaiMinutes * 60 * 1000 });
      if (resultat.delaiDepasse) {
        log.error(`[sondes] ${classes.join(', ')} : ${resultat.erreur}`);
        return { error: `sonde arrêtée : délai maximal de ${delaiMinutes} min dépassé`, output: queue(resultat.sortie ?? '') };
      }
      if (resultat.erreur) return { error: `impossible de lancer les sondes : ${resultat.erreur}` };
      return traite(resultat, dossier);
    } finally {
      fs.rmSync(dossier, { recursive: true, force: true });
    }
  }

  // L'historique est relu par presque chaque requête (/api/status,
  // /api/history, /api/events, outils MCP). Il est donc gardé en mémoire et
  // relu sur disque seulement quand le fichier a changé hors de `ajoute()`
  // (taille ou date de modification différentes). Il est aussi plafonné : un
  // relevé par heure, c'est près de 9 000 lignes par an, toutes relues et
  // renvoyées en entier.
  const plafond = config.historyMax ?? HISTORIQUE_MAX;
  let cache = null;
  let empreinte = null;

  function empreinteFichier() {
    try {
      const st = fs.statSync(historique);
      return `${st.size}:${st.mtimeMs}`;
    } catch {
      return null;
    }
  }

  function charge() {
    const e = empreinteFichier();
    if (cache && e === empreinte) return cache;
    const lignes = e === null ? [] : fs.readFileSync(historique, 'utf8')
      .split('\n')
      .filter(Boolean)
      .map((l) => { try { return JSON.parse(l); } catch { return null; } })
      .filter(Boolean);
    cache = lignes.length > plafond ? lignes.slice(-plafond) : lignes;
    empreinte = e;
    return cache;
  }

  function ajoute(instantane) {
    fs.mkdirSync(path.dirname(historique), { recursive: true });
    const hist = [...charge(), instantane];
    if (hist.length > plafond) {
      // Rotation : on réécrit les `plafond` derniers relevés dans un fichier
      // voisin, puis on le renomme, pour qu'un arrêt au milieu ne laisse
      // jamais un historique tronqué.
      const garde = hist.slice(-plafond);
      const tmp = `${historique}.tmp`;
      fs.writeFileSync(tmp, garde.map((x) => JSON.stringify(x)).join('\n') + '\n');
      fs.renameSync(tmp, historique);
      cache = garde;
    } else {
      fs.appendFileSync(historique, JSON.stringify(instantane) + '\n');
      cache = hist;
    }
    empreinte = empreinteFichier();
  }

  /** Une copie : un appelant qui la modifie ne touche pas au cache. */
  function litHistorique() {
    return charge().slice();
  }

  function previens(contenu) {
    if (!contenu) return;
    if (!config.webhookUrl) {
      log.log('[alerte] aucun webhook configuré : bascules non notifiées');
      return;
    }
    envoieAlerte(config.webhookUrl, contenu, log);
  }

  /** Lance le relevé complet et compare au précédent. */
  function releve() {
    return exclusif(() => lanceJeu({
      classes: CLASSES_RELEVE,
      delaiMinutes: delaiReleve,
      traite: (resultat, dossier) => {
        const lit = (nom) => litJson(path.join(dossier, nom));
        const hosters = lit('hosters.json');
        const providers = lit('providers.json');
        const coverage = lit('coverage.json');
        const domains = lit('domains.json');
        const redundancy = diagnostic.redondanceDe(lit('redundancy.json'));
        const hostercoverage = diagnostic.couvertureHebergeursDe(lit('hostercoverage.json'));

        if (!hosters && !providers) {
          // Sans rapport il n'y a pas de relevé, et surtout pas un relevé vide,
          // qu'on lirait comme « tout est mort ».
          const queueSortie = resultat.sortie.split('\n').slice(-15).join('\n');
          log.error(`[relevé] aucun rapport produit.\n${queueSortie}`);
          return { error: 'aucun rapport produit' };
        }

        const instantane = {
          at: new Date().toISOString(),
          hosters: hosters?.hosters ?? [],
          providers: providers?.providers ?? [],
          coverage: coverage ? { covered: coverage.covered, total: coverage.total } : null,
        };
        // Un relevé sans sonde de domaines n'a pas de clé `domains` : la
        // comparaison correspondante est sautée, sans effacer la référence.
        if (domains) instantane.domains = domains.domains ?? [];
        else log.log('[relevé] pas de domaines.json : relevé sans domaines.');
        if (redundancy) instantane.redundancy = redundancy;
        else log.log('[relevé] pas de redundancy.json : relevé sans redondance.');
        if (hostercoverage) instantane.hostercoverage = hostercoverage;
        else log.log('[relevé] pas de hostercoverage.json : relevé sans couverture des hébergeurs.');

        const hist = [...litHistorique(), instantane];
        const avant = diagnostic.reference(hist, hist.length - 1);
        for (const genre of diagnostic.genresSuspendus(avant, instantane)) {
          log.log(`[relevé] la forme du relevé « ${genre} » a changé : comparaison suspendue pour ce passage`);
        }
        const { fichiers, connus } = litCode(racine);
        const evts = diagnostic.evenementsDe(hist, hist.length - 1, fichiers, connus);
        ajoute(instantane);

        // Discord ne reçoit que les chutes confirmées sur deux relevés : ni les
        // retours, ni les redirections, ni un relevé où tout va bien.
        if (!avant) log.log('[relevé] premier relevé : référence posée, aucune alerte.');
        else {
          const chutes = diagnostic.chutesConfirmees(hist, hist.length - 1, fichiers, connus);
          if (chutes.length) previens(diagnostic.composeAlerte(chutes, instantane, connus));
          else if (evts.some((e) => e.type === 'bascule' && e.alive === false)) {
            log.log('[relevé] chute(s) en attente de confirmation au prochain relevé');
          }
        }

        const bascules = evts.filter((e) => e.type === 'bascule').length;
        log.log(
          `[relevé] terminé : ${instantane.hosters.filter((h) => h.alive).length}/` +
          `${instantane.hosters.length} hébergeurs vivants, ${bascules} bascule(s), ` +
          `${evts.length - bascules} redirection(s) à ajouter`,
        );
        return { snapshot: instantane, events: evts };
      },
    }));
  }

  /** Une trace d'épisode ou de film (EpisodeTraceProbeTest). Paramètres déjà validés. */
  function trace(p) {
    return exclusif(() => lanceJeu({
      classes: ['EpisodeTraceProbeTest'],
      delaiMinutes: delaiTrace,
      props: () => {
        const props = { 'moovie.publicOnly': '1', 'moovie.tmdb': String(p.tmdb), 'moovie.title': p.titre };
        if (p.type === 'film') props['moovie.movie'] = '1';
        else {
          props['moovie.season'] = String(p.saison);
          props['moovie.episodes'] = p.episodes.join(',');
        }
        return props;
      },
      traite: (resultat) => ({ exitCode: resultat.code, output: queue(resultat.sortie) }),
    }));
  }

  /**
   * Vérifie une liste d'URL https avec les extracteurs (HosterUrlsProbeTest).
   * Refuse, avant tout lancement, une URL qui vise le réseau interne : le Pi
   * ne doit pas être utilisé pour sonder la maison.
   */
  async function verifieUrls(urls) {
    const refus = await verifieCibles(urls, { resoudre });
    if (refus) return refus;
    return exclusif(() => lanceJeu({
      classes: ['HosterUrlsProbeTest'],
      delaiMinutes: delaiTrace,
      props: (dossier) => {
        const fichier = path.join(dossier, 'urls.txt');
        fs.writeFileSync(fichier, urls.join('\n') + '\n');
        return { 'moovie.stream': fichier, 'moovie.publicOnly': '1' };
      },
      traite: (resultat) => ({ exitCode: resultat.code, output: queue(resultat.sortie) }),
    }));
  }

  /** Le classement des hébergeurs du dernier relevé (vivant, tombé, en panne, protégé, non pris en charge). */
  function classement() {
    const hist = litHistorique();
    return hist.length ? diagnostic.classeHebergeurs(hist, hist.length - 1, litCode(racine).connus) : null;
  }

  /** L'état courant : dernier relevé, classement de ses hébergeurs et alertes actionnables. */
  function resume() {
    const hist = litHistorique();
    const n = hist.length;
    const dernier = n ? hist[n - 1] : null;
    const { fichiers, connus } = litCode(racine);
    const alertes = n > 1 ? diagnostic.evenementsDe(hist, n - 1, fichiers, connus) : [];
    return {
      running: occupe,
      intervalHours: config.intervalHours,
      readings: n,
      lastReading: dernier ? resumeLecture(dernier) : null,
      hosterStates: dernier ? diagnostic.classeHebergeurs(hist, n - 1, connus) : null,
      alerts: alertes,
    };
  }

  /** Les `limite` derniers relevés, en résumé, avec les alertes qu'ils ont produites. */
  function historiqueResume(limite) {
    const hist = litHistorique();
    const debut = Math.max(0, hist.length - limite);
    const releves = hist.slice(debut).map((s) => ({
      at: s.at,
      hebergeurs: { vivants: (s.hosters ?? []).filter((h) => h.alive).length, total: (s.hosters ?? []).length },
      catalogues: { vivants: (s.providers ?? []).filter((p) => p.alive).length, total: (s.providers ?? []).length },
      couverture: s.coverage ?? null,
    }));
    const { fichiers, connus } = litCode(racine);
    const alertes = [];
    for (let i = Math.max(debut, 1); i < hist.length; i++) {
      alertes.push(...diagnostic.evenementsDe(hist, i, fichiers, connus));
    }
    return { readings: releves.length, total: hist.length, releves, alerts: alertes.reverse() };
  }

  return {
    releve,
    trace,
    verifieUrls,
    resume,
    historiqueResume,
    evenements: () => {
      const { fichiers, connus } = litCode(racine);
      return diagnostic.evenements(litHistorique(), fichiers, connus);
    },
    classement,
    estOccupe: () => occupe,
    litHistorique,
  };
}

module.exports = { creeSondes, resumeLecture, queue, HISTORIQUE_MAX };
