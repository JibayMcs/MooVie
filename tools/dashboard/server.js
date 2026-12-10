#!/usr/bin/env node
/**
 * Tableau de bord des sources : surveille ce qui tombe, et le dit.
 *
 * Il ne sait rien des sources. Il lance les sondes du projet (du vrai code de
 * l'application) et lit le JSON qu'elles déposent. La comparaison et le
 * diagnostic sont dans `diagnose.js` ; l'exécution dans `lib/lanceur.js` ; le
 * relevé, l'historique et l'alerte dans `lib/sondes.js`. Ce fichier ne fait que
 * l'assemblage HTTP : pages, API de la page, endpoint MCP sur `/mcp`.
 *
 *   node tools/dashboard/server.js
 *
 * Configuration : config.json, puis variables d'environnement (qui gagnent),
 * toutes listées dans le README. Un conteneur n'a besoin que des variables.
 *
 * Le service écoute sur 127.0.0.1 par défaut. Dans un conteneur, on met
 * MOOVIE_SOURCES_HOST=0.0.0.0 : il n'expose alors aucun port de l'hôte, et seul
 * cloudflared le joint par le réseau Docker.
 */

const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const { chargeConfig } = require('./lib/config.js');
const { creeSondes } = require('./lib/sondes.js');
const { creeControleAcces } = require('./lib/cfaccess.js');
const { traiteMcp, erreur, ERREUR } = require('./mcp.js');
const { creeOutils } = require('./mcp-outils.js');

const ICI = __dirname;
const RACINE = path.resolve(ICI, '..', '..');
const PUBLIC = path.join(ICI, 'public');
const CORPS_MAX = 256 * 1024;
const INFO = Object.freeze({ name: 'moovie-sources', version: require('./package.json').version });

function json(res, status, donnees) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' }).end(JSON.stringify(donnees));
}

/** Lit le corps, borné. Rejette avec `status` 413 au-delà de CORPS_MAX. */
function lisCorps(req) {
  return new Promise((resolve, reject) => {
    let taille = 0;
    const morceaux = [];
    let trop = false;
    req.on('data', (d) => {
      taille += d.length;
      if (taille > CORPS_MAX) {
        trop = true;
        return;
      }
      morceaux.push(d);
    });
    req.on('end', () => {
      if (trop) reject(Object.assign(new Error('corps trop volumineux'), { status: 413 }));
      else resolve(Buffer.concat(morceaux).toString('utf8'));
    });
    req.on('error', reject);
  });
}

/**
 * L'en-tête Host est-il dans la liste autorisée ? Sans liste configurée, les
 * noms de bouclage sur le port réellement écouté.
 */
function hoteAutorise(req, config) {
  const hote = String(req.headers.host ?? '').trim().toLowerCase();
  if (!hote) return false;
  const autorises = Array.isArray(config.allowedHosts) && config.allowedHosts.length
    ? config.allowedHosts
    : [`127.0.0.1:${req.socket.localPort}`, `localhost:${req.socket.localPort}`, `[::1]:${req.socket.localPort}`];
  return autorises.includes(hote);
}

/**
 * Le serveur HTTP. Sans effet de bord à la construction : rien n'écoute avant
 * `listen`, ce qui permet de le démarrer sur un port libre dans les tests.
 */
function creeServeur({ config, sondes, controle, publicDir = PUBLIC }) {
  const outils = creeOutils(sondes);

  async function mcp(req, res) {
    if (req.method !== 'POST') {
      res.writeHead(405, { Allow: 'POST' }).end();
      return;
    }
    // Un formulaire de navigateur envoie du text/plain sans pré-vol : l'exiger
    // ferme la porte à une page web qui déclencherait un relevé en silence.
    const type = String(req.headers['content-type'] ?? '').toLowerCase();
    if (!type.startsWith('application/json')) {
      json(res, 415, erreur(null, ERREUR.requete, 'Content-Type application/json attendu'));
      return;
    }
    let corps;
    try {
      corps = await lisCorps(req);
    } catch (e) {
      json(res, e.status ?? 400, erreur(null, ERREUR.requete, e.message));
      return;
    }
    let message;
    try {
      message = JSON.parse(corps);
    } catch {
      json(res, 200, erreur(null, ERREUR.parse, 'JSON invalide'));
      return;
    }
    const reponse = await traiteMcp(message, { outils, info: INFO });
    if (reponse === null) {
      res.writeHead(202).end();
      return;
    }
    json(res, 200, reponse);
  }

  function statique(res, pathname) {
    const fichier = pathname === '/' ? 'index.html' : pathname.replace(/^\//, '');
    const chemin = path.resolve(publicDir, fichier);
    // Ne jamais sortir de public/ : ce serveur tourne là où vivent les secrets.
    const dedans = chemin.startsWith(publicDir + path.sep);
    if (!dedans || !fs.existsSync(chemin) || !fs.statSync(chemin).isFile()) {
      res.writeHead(404).end('introuvable');
      return;
    }
    const type = fichier.endsWith('.html') ? 'text/html; charset=utf-8' : 'text/plain; charset=utf-8';
    res.writeHead(200, { 'Content-Type': type }).end(fs.readFileSync(chemin));
  }

  async function traite(req, res) {
    const url = new URL(req.url, 'http://local');

    // Ouvert : le conteneur doit répondre à sa sonde de santé sans jeton.
    if (url.pathname === '/healthz') return json(res, 200, { status: 'ok' });

    // Sans Access, seule l'adresse de bouclage protège le service. Une page web
    // qui fait pointer son propre nom vers 127.0.0.1 (rebinding DNS) devient
    // same-origin et enverrait du JSON sans pré-vol : l'en-tête Host, lui,
    // garde son nom à elle. On n'accepte que les noms attendus.
    if (!config.requireCfAccess && !hoteAutorise(req, config)) {
      return json(res, 403, { error: 'en-tête Host non autorisé (voir allowedHosts)' });
    }

    const acces = await controle.verifie(req.headers);
    if (!acces.ok) return json(res, 403, { error: acces.raison });

    if (url.pathname === '/mcp') return mcp(req, res);
    if (url.pathname === '/api/history') return json(res, 200, sondes.litHistorique());
    if (url.pathname === '/api/events') return json(res, 200, sondes.evenements());
    if (url.pathname === '/api/status') {
      return json(res, 200, {
        running: sondes.estOccupe(),
        intervalHours: config.intervalHours,
        alerting: Boolean(config.webhookUrl),
        hosterStates: sondes.classement(),
      });
    }
    if (url.pathname === '/api/run' && req.method === 'POST') {
      // Même défense que /mcp : un formulaire de navigateur ne peut envoyer ni
      // application/json ni en-tête personnalisé sans pré-vol CORS. Sans cela,
      // une page web ouverte sur le poste déclencherait un relevé en silence.
      const type = String(req.headers['content-type'] ?? '').toLowerCase();
      if (!type.startsWith('application/json') && req.headers['x-moovie-run'] !== '1') {
        return json(res, 415, { error: 'Content-Type application/json ou en-tête X-Moovie-Run: 1 attendu' });
      }
      return json(res, 200, await sondes.releve());
    }
    return statique(res, url.pathname);
  }

  return http.createServer((req, res) => {
    traite(req, res).catch((e) => {
      console.error(`[serveur] ${e.message}`);
      if (!res.headersSent) json(res, 500, { error: 'erreur interne' });
    });
  });
}

function main() {
  let config;
  try {
    config = chargeConfig({ ici: ICI, racine: RACINE });
  } catch (e) {
    console.error(`[config] ${e.message}`);
    process.exit(2);
  }

  if (config.runner === 'bundle' && !fs.existsSync(path.join(config.bundleDir, 'run-probes.sh'))) {
    console.warn(`[config] ${path.join(config.bundleDir, 'run-probes.sh')} introuvable : les relevés échoueront`);
  }

  const sondes = creeSondes({ config, racine: RACINE });
  const controle = creeControleAcces({
    requis: config.requireCfAccess,
    equipe: config.cfTeamDomain,
    aud: config.cfAud,
  });
  const serveur = creeServeur({ config, sondes, controle });

  serveur.listen(config.port, config.host, () => {
    console.log(`Moo-vie · sources : http://${config.host}:${config.port}`);
    console.log(
      `  runner ${config.runner} · relevé toutes les ${config.intervalHours} h · ` +
      `alerte ${config.webhookUrl ? 'activée' : 'désactivée'} · ` +
      `Cloudflare Access ${config.requireCfAccess ? 'exigé' : 'non exigé'}`,
    );
    const releveProgramme = () => sondes.releve().then((r) => {
      if (r.error) console.log(`[relevé] ignoré : ${r.error}`);
    });
    if (config.runOnStart) releveProgramme();
    setInterval(releveProgramme, Math.max(1, config.intervalHours) * 3600 * 1000);
  });
}

// Démarré seulement en exécution directe : requis comme module, il n'ouvre
// aucun port et ne lit aucune configuration.
if (require.main === module) main();

module.exports = { creeServeur };
