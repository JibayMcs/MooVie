#!/usr/bin/env node
/**
 * Tableau de bord des sources : surveille ce qui tombe, et le dit.
 *
 * ## Ce qu'il fait, et ce qu'il ne fait surtout pas
 *
 * Il ne sait rien des sources. Il ne parse aucun site, ne connaît aucun
 * hébergeur, n'a aucune règle d'extraction. Il lance les sondes du projet (du
 * vrai code de l'application) et lit le JSON qu'elles déposent.
 *
 * Réécrire les scrapers en Node reviendrait à surveiller un second logiciel, qui
 * divergerait du premier dès la première rotation de domaine, et rassurerait
 * pendant que l'application est en panne.
 *
 * ## Pourquoi il tourne chez vous et pas en CI
 *
 * `tools/check-sources.sh` le dit déjà : l'IP d'un runner GitHub n'est pas votre
 * salon. Plusieurs hébergeurs bloquent les plages de datacenter, et un relevé
 * pris là-bas déclarerait morte la moitié du catalogue en marchant très bien
 * chez vous.
 *
 * ## Ce qui déclenche une alerte
 *
 * La bascule, jamais l'état. La logique de comparaison et de diagnostic est dans
 * `diagnose.js`, sans effet de bord, et testée hors réseau :
 * `node --test tools/dashboard/`.
 *
 *   node tools/dashboard/server.js
 *
 * Variables d'environnement (prioritaires sur config.json) :
 *   MOOVIE_SOURCES_PORT=7788           port d'écoute
 *   MOOVIE_SOURCES_RUN_ON_START=0      ne pas relever au démarrage
 */

const http = require('node:http');
const https = require('node:https');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const diagnostic = require('./diagnose.js');

const ICI = __dirname;
const RACINE = path.resolve(ICI, '..', '..');
const HISTORIQUE = path.join(RACINE, 'tools', 'reports', 'history.jsonl');

const config = lisConfig();

function lisConfig() {
  const defauts = {
    port: 7788,
    intervalHours: 6,
    runOnStart: true,
    webhookUrl: '',
    gradle: './gradlew',
  };
  let cfg = defauts;
  for (const nom of ['config.json', 'config.example.json']) {
    const f = path.join(ICI, nom);
    if (!fs.existsSync(f)) continue;
    try {
      cfg = { ...defauts, ...JSON.parse(fs.readFileSync(f, 'utf8')) };
      break;
    } catch (e) {
      console.error(`[config] ${nom} illisible : ${e.message}`);
    }
  }
  const env = process.env;
  if (env.MOOVIE_SOURCES_PORT) cfg.port = Number(env.MOOVIE_SOURCES_PORT);
  if (env.MOOVIE_SOURCES_RUN_ON_START !== undefined) {
    cfg.runOnStart = env.MOOVIE_SOURCES_RUN_ON_START === '1';
  }
  return cfg;
}

// ── Le relevé ───────────────────────────────────────────────────────────────

let enCours = false;

/**
 * Lance les sondes et rend un instantané.
 *
 * Le dossier de rapport est temporaire et neuf à chaque fois : un relevé qui
 * échouerait à mi-parcours laisserait sinon le fichier du relevé précédent, et
 * on conclurait « rien n'a changé » sur des données périmées, le pire résultat
 * puisqu'il est rassurant.
 */
function releve() {
  return new Promise((resolve) => {
    if (enCours) return resolve({ error: 'un relevé est déjà en cours' });
    enCours = true;

    const sortie = fs.mkdtempSync(path.join(os.tmpdir(), 'moovie-report-'));
    const args = [
      ':app:desktopTest',
      '--tests', '*HosterHealthProbeTest',
      '--tests', '*ProviderHealthProbeTest',
      '--tests', '*QuickCoverageProbeTest',
      '--tests', '*DomainHealthProbeTest',
      '--tests', '*RedundancyReportProbeTest',
      '--tests', '*HosterUrlsProbeTest',
      '-Dmoovie.probe=1',
      `-Dmoovie.report=${sortie}`,
      '--rerun-tasks',
    ];
    console.log(`[relevé] ${new Date().toISOString()} : démarrage…`);

    const p = spawn(config.gradle, args, { cwd: RACINE });
    let journal = '';
    p.stdout.on('data', (d) => { journal += d; });
    p.stderr.on('data', (d) => { journal += d; });

    p.on('error', (e) => {
      enCours = false;
      console.error(`[relevé] impossible de lancer Gradle : ${e.message}`);
      resolve({ error: e.message });
    });

    p.on('close', () => {
      enCours = false;
      const hosters = litJson(path.join(sortie, 'hosters.json'));
      const providers = litJson(path.join(sortie, 'providers.json'));
      const coverage = litJson(path.join(sortie, 'coverage.json'));
      const domains = litJson(path.join(sortie, 'domains.json'));
      const redundancy = diagnostic.redondanceDe(litJson(path.join(sortie, 'redundancy.json')));
      const hostercoverage = diagnostic.couvertureHebergeursDe(litJson(path.join(sortie, 'hostercoverage.json')));
      fs.rmSync(sortie, { recursive: true, force: true });

      if (!hosters && !providers) {
        // Gradle a pu « réussir » sans que les sondes écrivent : sans rapport il
        // n'y a pas de relevé, et surtout pas un relevé vide, qu'on lirait comme
        // « tout est mort ».
        const queue = journal.split('\n').slice(-15).join('\n');
        console.error(`[relevé] aucun rapport produit.\n${queue}`);
        return resolve({ error: 'aucun rapport produit' });
      }

      const instantane = {
        at: new Date().toISOString(),
        hosters: hosters?.hosters ?? [],
        providers: providers?.providers ?? [],
        coverage: coverage ? { covered: coverage.covered, total: coverage.total } : null,
      };
      // Un relevé sans sonde de domaines n'a pas de clé `domains` : il ressemble
      // à un ancien relevé, et la comparaison des domaines est simplement sautée.
      if (domains) instantane.domains = domains.domains ?? [];
      else console.log('[relevé] pas de domaines.json : relevé sans domaines.');
      // Même règle pour les deux mesures plus récentes : absentes, elles n'ont
      // pas de clé, et leur comparaison est sautée sans effacer la référence.
      if (redundancy) instantane.redundancy = redundancy;
      else console.log('[relevé] pas de redundancy.json : relevé sans redondance.');
      if (hostercoverage) instantane.hostercoverage = hostercoverage;
      else console.log('[relevé] pas de hostercoverage.json : relevé sans couverture des hébergeurs.');

      const historique = litHistorique();
      const hist = [...historique, instantane];
      const avant = diagnostic.reference(hist, hist.length - 1);
      for (const genre of diagnostic.genresSuspendus(avant, instantane)) {
        console.log(`[relevé] la forme du relevé « ${genre} » a changé : comparaison suspendue pour ce passage`);
      }
      const evts = diagnostic.evenementsDe(hist, hist.length - 1, listeFichiersKt());
      ajoute(instantane);

      if (!avant) console.log('[relevé] premier relevé : référence posée, aucune alerte.');
      else if (evts.length) previens(diagnostic.composeAlerte(evts, instantane));

      const bascules = evts.filter((e) => e.type === 'bascule').length;
      console.log(
        `[relevé] terminé : ${instantane.hosters.filter((h) => h.alive).length}/` +
        `${instantane.hosters.length} hébergeurs vivants, ${bascules} bascule(s), ` +
        `${evts.length - bascules} redirection(s) à ajouter`,
      );
      resolve({ snapshot: instantane, events: evts });
    });
  });
}

function litJson(f) {
  try {
    return JSON.parse(fs.readFileSync(f, 'utf8'));
  } catch {
    return null;
  }
}

/** Les fichiers `.kt` de `app/src`, relatifs à la racine, pour nommer les fichiers à corriger. */
function listeFichiersKt() {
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
        sortie.push(path.relative(RACINE, p).split(path.sep).join('/'));
      }
    }
  };
  marche(path.join(RACINE, 'app', 'src'));
  return sortie;
}

// ── L'historique ────────────────────────────────────────────────────────────

function ajoute(instantane) {
  fs.mkdirSync(path.dirname(HISTORIQUE), { recursive: true });
  fs.appendFileSync(HISTORIQUE, JSON.stringify(instantane) + '\n');
}

function litHistorique() {
  if (!fs.existsSync(HISTORIQUE)) return [];
  return fs.readFileSync(HISTORIQUE, 'utf8')
    .split('\n')
    .filter(Boolean)
    .map((l) => { try { return JSON.parse(l); } catch { return null; } })
    .filter(Boolean);
}

// ── L'alerte ────────────────────────────────────────────────────────────────

function previens(contenu) {
  if (!contenu) return;
  if (!config.webhookUrl) {
    console.log('[alerte] aucun webhook configuré : bascules non notifiées');
    return;
  }
  const corps = JSON.stringify({ username: 'Moo-vie · sources', content: contenu });

  const req = https.request(
    config.webhookUrl,
    { method: 'POST', headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(corps) } },
    (res) => {
      // Discord répond 204 sans corps quand tout va bien.
      if (res.statusCode >= 200 && res.statusCode < 300) console.log('[alerte] envoyée');
      else console.error(`[alerte] refusée : HTTP ${res.statusCode}`);
      res.resume();
    },
  );
  // Une alerte qui échoue ne doit pas tuer le service : le relevé, lui, est
  // écrit, et c'est lui qui porte l'information.
  req.on('error', (e) => console.error(`[alerte] échec réseau : ${e.message}`));
  req.end(corps);
}

// ── Le serveur ──────────────────────────────────────────────────────────────

const serveur = http.createServer((req, res) => {
  const url = new URL(req.url, `http://${req.headers.host}`);

  if (url.pathname === '/api/history') {
    return json(res, litHistorique());
  }
  if (url.pathname === '/api/events') {
    return json(res, diagnostic.evenements(litHistorique(), listeFichiersKt()));
  }
  if (url.pathname === '/api/run' && req.method === 'POST') {
    releve().then((r) => json(res, r));
    return;
  }
  if (url.pathname === '/api/status') {
    return json(res, { running: enCours, intervalHours: config.intervalHours, alerting: Boolean(config.webhookUrl) });
  }

  const fichier = url.pathname === '/' ? 'index.html' : url.pathname.replace(/^\//, '');
  const chemin = path.join(ICI, 'public', fichier);
  // Ne jamais sortir de public/ : ce serveur écoute sur la machine où vit le
  // keystore, et un `../` bien placé lirait n'importe quel fichier.
  if (!chemin.startsWith(path.join(ICI, 'public')) || !fs.existsSync(chemin)) {
    res.writeHead(404).end('introuvable');
    return;
  }
  const type = fichier.endsWith('.html') ? 'text/html; charset=utf-8' : 'text/plain; charset=utf-8';
  res.writeHead(200, { 'Content-Type': type }).end(fs.readFileSync(chemin));
});

function json(res, data) {
  res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' }).end(JSON.stringify(data));
}

// Démarré seulement en exécution directe : requis comme module, il ne doit pas
// ouvrir de port.
if (require.main === module) {
  serveur.listen(config.port, '127.0.0.1', () => {
    console.log(`Moo-vie · sources : http://127.0.0.1:${config.port}`);
    console.log(`  relevé toutes les ${config.intervalHours} h · alerte ${config.webhookUrl ? 'activée' : 'désactivée'}`);
    if (config.runOnStart) releve();
    setInterval(releve, Math.max(1, config.intervalHours) * 3600 * 1000);
  });
}

module.exports = { releve, litHistorique, listeFichiersKt };
