'use strict';

// Configuration du tableau de bord. Trois sources, la dernière gagne :
//   1. les valeurs par défaut ;
//   2. config.json (facultatif ; à défaut config.example.json) ;
//   3. les variables d'environnement MOOVIE_SOURCES_*, vides = absentes.
// Un conteneur se configure donc sans aucun fichier. Toute valeur invalide
// lève une erreur au démarrage : mieux vaut un refus clair qu'un service qui
// tourne avec un réglage silencieusement ignoré.

const fs = require('node:fs');
const path = require('node:path');

const RUNNERS = ['gradle', 'bundle'];

const DEFAUTS = Object.freeze({
  host: '127.0.0.1',
  port: 7788,
  intervalHours: 6,
  runOnStart: true,
  webhookUrl: '',
  runner: 'gradle',
  gradle: './gradlew',
  bundleDir: '',
  dataDir: '',
  requireCfAccess: false,
  cfTeamDomain: '',
  cfAud: '',
  // En-têtes Host acceptés quand Cloudflare Access n'est pas exigé. Vide =
  // 127.0.0.1:<port>, localhost:<port> et [::1]:<port>.
  allowedHosts: [],
  // Délais maximaux d'une exécution de sonde, au-delà desquels elle est tuée.
  readingTimeoutMinutes: 20,
  traceTimeoutMinutes: 5,
  // Relevés gardés dans history.jsonl ; les plus anciens sont retirés au-delà.
  // 2000, c'est environ 83 jours à un relevé par heure.
  historyMax: 2000,
});

const CLES_FICHIER = Object.keys(DEFAUTS);

/** Variable d'environnement → clé de configuration et type de sa valeur. */
const VARIABLES = Object.freeze({
  MOOVIE_SOURCES_HOST: ['host', 'texte'],
  MOOVIE_SOURCES_PORT: ['port', 'entier'],
  MOOVIE_SOURCES_INTERVAL_HOURS: ['intervalHours', 'nombre'],
  MOOVIE_SOURCES_RUN_ON_START: ['runOnStart', 'booleen'],
  MOOVIE_SOURCES_WEBHOOK_URL: ['webhookUrl', 'texte'],
  MOOVIE_SOURCES_RUNNER: ['runner', 'texte'],
  MOOVIE_SOURCES_GRADLE: ['gradle', 'texte'],
  MOOVIE_SOURCES_BUNDLE_DIR: ['bundleDir', 'texte'],
  MOOVIE_SOURCES_DATA_DIR: ['dataDir', 'texte'],
  MOOVIE_SOURCES_REQUIRE_CF_ACCESS: ['requireCfAccess', 'booleen'],
  MOOVIE_SOURCES_CF_TEAM_DOMAIN: ['cfTeamDomain', 'texte'],
  MOOVIE_SOURCES_CF_AUD: ['cfAud', 'texte'],
  MOOVIE_SOURCES_ALLOWED_HOSTS: ['allowedHosts', 'liste'],
  MOOVIE_SOURCES_READING_TIMEOUT_MINUTES: ['readingTimeoutMinutes', 'nombre'],
  MOOVIE_SOURCES_TRACE_TIMEOUT_MINUTES: ['traceTimeoutMinutes', 'nombre'],
  MOOVIE_SOURCES_HISTORY_MAX: ['historyMax', 'entier'],
});

function valeurEnv(nom, brut, type) {
  switch (type) {
    case 'texte':
      return brut;
    case 'liste':
      return brut.split(',').map((v) => v.trim()).filter(Boolean);
    case 'entier':
      if (!/^\d+$/.test(brut)) throw new Error(`${nom} : entier attendu, reçu « ${brut} »`);
      return Number(brut);
    case 'nombre': {
      const n = Number(brut);
      if (!Number.isFinite(n)) throw new Error(`${nom} : nombre attendu, reçu « ${brut} »`);
      return n;
    }
    case 'booleen': {
      const v = brut.trim().toLowerCase();
      if (['1', 'true', 'yes', 'on'].includes(v)) return true;
      if (['0', 'false', 'no', 'off'].includes(v)) return false;
      throw new Error(`${nom} : booléen attendu (1/0, true/false), reçu « ${brut} »`);
    }
    default:
      throw new Error(`type inconnu pour ${nom}`);
  }
}

function lisFichier(ici) {
  const candidat = ['config.json', 'config.example.json']
    .map((n) => path.join(ici, n))
    .find((f) => fs.existsSync(f));
  if (!candidat) return {};
  let lu;
  try {
    lu = JSON.parse(fs.readFileSync(candidat, 'utf8'));
  } catch (e) {
    throw new Error(`${path.basename(candidat)} illisible : ${e.message}`);
  }
  if (!lu || typeof lu !== 'object' || Array.isArray(lu)) {
    throw new Error(`${path.basename(candidat)} : un objet JSON est attendu`);
  }
  for (const cle of Object.keys(lu)) {
    if (!CLES_FICHIER.includes(cle)) {
      throw new Error(`${path.basename(candidat)} : clé inconnue « ${cle} »`);
    }
  }
  return lu;
}

/**
 * Le domaine d'équipe Access, réduit à un nom d'hôte. Un `https://` en tête et
 * des barres obliques finales sont retirés (copie depuis le navigateur) ; tout
 * autre écart rend `null`, que l'appelant refuse : sans quoi les clés seraient
 * demandées à `https://https://…` et chaque jeton refusé sans explication.
 */
function normaliseEquipe(brut) {
  const nom = brut.trim().replace(/^https:\/\//i, '').replace(/\/+$/, '').toLowerCase();
  if (!nom) return '';
  return /^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$/.test(nom) ? nom : null;
}

/** Vérifie les valeurs finales. Rend la configuration, normalisée. */
function valide(cfg, racine) {
  const erreurs = [];
  const chaine = (cle) => typeof cfg[cle] === 'string';
  if (!chaine('host') || !cfg.host.trim()) erreurs.push('host : chaîne non vide attendue');
  if (!Number.isInteger(cfg.port) || cfg.port < 1 || cfg.port > 65535) {
    erreurs.push('port : entier entre 1 et 65535 attendu');
  }
  if (typeof cfg.intervalHours !== 'number' || !Number.isFinite(cfg.intervalHours) || cfg.intervalHours <= 0) {
    erreurs.push('intervalHours : nombre strictement positif attendu');
  }
  if (typeof cfg.runOnStart !== 'boolean') erreurs.push('runOnStart : booléen attendu');
  if (typeof cfg.requireCfAccess !== 'boolean') erreurs.push('requireCfAccess : booléen attendu');
  if (!chaine('webhookUrl')) erreurs.push('webhookUrl : chaîne attendue');
  if (!RUNNERS.includes(cfg.runner)) erreurs.push(`runner : « gradle » ou « bundle » attendu, reçu « ${cfg.runner} »`);
  if (!chaine('gradle') || !cfg.gradle.trim()) erreurs.push('gradle : chemin non vide attendu');
  if (chaine('bundleDir') && cfg.runner === 'bundle' && !cfg.bundleDir.trim()) {
    erreurs.push('runner « bundle » exige bundleDir (dossier du paquet des sondes)');
  }
  if (!chaine('cfTeamDomain') || !chaine('cfAud')) erreurs.push('cfTeamDomain et cfAud : chaînes attendues');
  const equipe = chaine('cfTeamDomain') ? normaliseEquipe(cfg.cfTeamDomain) : '';
  if (equipe === null) {
    erreurs.push(
      `cfTeamDomain : nom d'hôte attendu, par exemple equipe.cloudflareaccess.com (sans chemin ni autre schéma que https://), reçu « ${cfg.cfTeamDomain} »`,
    );
  }
  if (!Array.isArray(cfg.allowedHosts) || !cfg.allowedHosts.every((h) => typeof h === 'string' && h.trim())) {
    erreurs.push('allowedHosts : liste de chaînes non vides attendue (hôte:port)');
  }
  for (const cle of ['readingTimeoutMinutes', 'traceTimeoutMinutes']) {
    if (typeof cfg[cle] !== 'number' || !Number.isFinite(cfg[cle]) || cfg[cle] <= 0) {
      erreurs.push(`${cle} : nombre strictement positif attendu`);
    }
  }
  // Au moins deux relevés : la comparaison au précédent en a besoin.
  if (!Number.isInteger(cfg.historyMax) || cfg.historyMax < 2) {
    erreurs.push('historyMax : entier supérieur ou égal à 2 attendu');
  }
  // Sans équipe ni audience, Access ne ferait que vérifier la présence d'un
  // en-tête que n'importe qui peut écrire : on refuse de démarrer.
  if (cfg.requireCfAccess === true && (!cfg.cfTeamDomain || !cfg.cfAud)) {
    erreurs.push('requireCfAccess exige cfTeamDomain et cfAud (sans eux la signature du jeton n\'est pas vérifiée)');
  }
  // Le domaine d'équipe et l'AUD vont ensemble : un seul des deux ne permet
  // ni de vérifier la signature ni de vérifier le public visé. Refuser plutôt
  // que de retomber silencieusement sur la simple présence de l'en-tête.
  if (Boolean(cfg.cfTeamDomain) !== Boolean(cfg.cfAud)) {
    erreurs.push('cfTeamDomain et cfAud doivent être fournis ensemble (ou aucun des deux)');
  }
  if (erreurs.length) throw new Error(`configuration invalide : ${erreurs.join(' ; ')}`);

  return {
    ...cfg,
    host: cfg.host.trim(),
    dataDir: cfg.dataDir.trim() ? path.resolve(racine, cfg.dataDir.trim()) : path.join(racine, 'tools', 'reports'),
    bundleDir: cfg.bundleDir.trim() ? path.resolve(racine, cfg.bundleDir.trim()) : '',
    cfTeamDomain: equipe,
    cfAud: cfg.cfAud.trim(),
    allowedHosts: hotesAutorises(cfg),
  };
}

/** Les en-têtes Host acceptés, en minuscules. Défaut : les adresses de bouclage. */
function hotesAutorises(cfg) {
  if (cfg.allowedHosts.length) return cfg.allowedHosts.map((h) => h.trim().toLowerCase());
  return [`127.0.0.1:${cfg.port}`, `localhost:${cfg.port}`, `[::1]:${cfg.port}`];
}

/**
 * @param {object} options
 * @param {NodeJS.ProcessEnv} [options.env] environnement (par défaut celui du processus)
 * @param {string} options.ici dossier de tools/dashboard (où se trouvent config.json)
 * @param {string} options.racine racine du dépôt (relatif pour dataDir)
 */
function chargeConfig({ env = process.env, ici, racine }) {
  const cfg = { ...DEFAUTS, ...lisFichier(ici) };
  for (const [nom, [cle, type]] of Object.entries(VARIABLES)) {
    const brut = env[nom];
    if (brut === undefined || brut === '') continue;
    cfg[cle] = valeurEnv(nom, brut, type);
  }
  return valide(cfg, racine);
}

module.exports = { chargeConfig, DEFAUTS, RUNNERS, VARIABLES };
