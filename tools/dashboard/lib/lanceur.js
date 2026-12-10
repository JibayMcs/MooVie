'use strict';

// Le lanceur : la seule couche qui sait comment on exécute les sondes.
//
// Deux modes, choisis par `runner` :
//   - `gradle` (défaut, poste de dev) : `<gradle> :app:desktopTest --tests *X …`
//     depuis la racine du dépôt ;
//   - `bundle` (conteneur, sans JDK ni Gradle) : `<bundleDir>/run-probes.sh`,
//     contrat décrit dans le README.
//
// Aucune commande ne passe par un shell : les arguments sont un tableau, donc
// un titre contenant des guillemets ou un point-virgule reste un simple
// argument. Les propriétés système sont en plus contrôlées (clé `moovie.*`,
// pas de caractère de contrôle) pour qu'aucune valeur n'injecte un argument.

const path = require('node:path');
const { spawn } = require('node:child_process');

/** Les sondes du relevé périodique, dans l'ordre où le tableau de bord les lit. */
const CLASSES_RELEVE = [
  'HosterHealthProbeTest',
  'ProviderHealthProbeTest',
  'QuickCoverageProbeTest',
  'DomainHealthProbeTest',
  'RedundancyReportProbeTest',
  'HosterUrlsProbeTest',
];

const NOM_CLASSE = /^[A-Za-z][A-Za-z0-9]*$/;
const CLE_PROPRIETE = /^moovie\.[A-Za-z0-9.]+$/;
const CONTROLE = /[\u0000-\u001f\u007f]/;
/** Taille maximale de la sortie gardée en mémoire (on conserve la fin). */
const SORTIE_MAX = 200000;

/**
 * Transforme `{ 'moovie.report': '/x' }` en `['-Dmoovie.report=/x']`, en refusant
 * toute clé hors de l'espace `moovie.*` et toute valeur à caractère de contrôle.
 */
function proprietes(props) {
  return Object.entries(props).map(([cle, valeur]) => {
    if (!CLE_PROPRIETE.test(cle)) throw new Error(`propriété système refusée : ${cle}`);
    const texte = String(valeur);
    if (CONTROLE.test(texte)) throw new Error(`valeur refusée pour ${cle} : caractère de contrôle`);
    return `-D${cle}=${texte}`;
  });
}

/**
 * La commande à lancer pour un jeu de sondes. Pure : rien n'est exécuté.
 *
 * @param {object} cfg configuration validée (runner, gradle, bundleDir)
 * @param {object} demande
 * @param {string[]} demande.classes noms simples des classes de sonde
 * @param {Record<string,string>} demande.props propriétés `moovie.*`
 * @param {string} demande.racine racine du dépôt (cwd du mode gradle)
 * @returns {{cmd: string, args: string[], cwd: string}}
 */
function commandeSondes(cfg, { classes, props, racine }) {
  if (!Array.isArray(classes) || classes.length === 0) throw new Error('aucune sonde à lancer');
  for (const c of classes) {
    if (!NOM_CLASSE.test(c)) throw new Error(`nom de sonde refusé : ${c}`);
  }
  const dProps = proprietes(props ?? {});

  if (cfg.runner === 'bundle') {
    if (!cfg.bundleDir) throw new Error('runner « bundle » sans bundleDir');
    return {
      cmd: path.join(cfg.bundleDir, 'run-probes.sh'),
      args: [...classes, '--', ...dProps],
      cwd: cfg.bundleDir,
    };
  }
  if (cfg.runner === 'gradle') {
    return {
      cmd: cfg.gradle,
      args: [
        ':app:desktopTest',
        ...classes.flatMap((c) => ['--tests', `*${c}`]),
        // `--rerun` relance la seule tâche de test, sans recompiler tout le
        // graphe comme `--rerun-tasks`. app/build.gradle.kts la rend déjà non
        // cacheable avec moovie.probe : l'option garde la garantie même si
        // ce réglage venait à disparaître.
        '--rerun',
        ...dProps,
      ],
      cwd: racine,
    };
  }
  throw new Error(`runner inconnu : ${cfg.runner}`);
}

/**
 * Exécute une commande et rend sa sortie. Ne rejette jamais : un échec de
 * lancement (binaire absent, par exemple) revient dans `erreur`.
 *
 * Avec `delaiMs`, une exécution trop longue est arrêtée : SIGTERM, puis SIGKILL
 * après `graceMs`. Sans ce plafond, une JVM ou un Gradle bloqué garderait le
 * verrou des sondes jusqu'au redémarrage du service. La promesse se résout
 * alors avec `delaiDepasse: true`, même si le processus ne se ferme jamais.
 *
 * @returns {Promise<{code: number|null, sortie: string, erreur: string|null, delaiDepasse?: boolean}>}
 */
function executeCommande({ cmd, args, cwd }, { spawnImpl = spawn, delaiMs = 0, graceMs = 10000 } = {}) {
  return new Promise((resolve) => {
    let sortie = '';
    let fini = false;
    let delaiDepasse = false;
    const minuteries = [];
    const termine = (resultat) => {
      if (fini) return;
      fini = true;
      minuteries.forEach(clearTimeout);
      resolve(delaiDepasse
        ? { ...resultat, erreur: `délai maximal de ${Math.round(delaiMs / 1000)} s dépassé : sonde arrêtée`, delaiDepasse: true }
        : resultat);
    };
    const ajoute = (morceau) => {
      sortie += morceau;
      if (sortie.length > SORTIE_MAX) sortie = sortie.slice(-SORTIE_MAX);
    };
    let p;
    try {
      p = spawnImpl(cmd, args, { cwd, stdio: ['ignore', 'pipe', 'pipe'] });
    } catch (e) {
      return resolve({ code: null, sortie: '', erreur: e.message });
    }
    p.stdout.on('data', ajoute);
    p.stderr.on('data', ajoute);
    p.on('error', (e) => termine({ code: null, sortie, erreur: e.message }));
    p.on('close', (code) => termine({ code, sortie, erreur: null }));
    if (delaiMs > 0) {
      minuteries.push(setTimeout(() => {
        delaiDepasse = true;
        p.kill('SIGTERM');
        minuteries.push(setTimeout(() => {
          p.kill('SIGKILL');
          // Un descendant qui garde les tubes ouverts empêcherait `close` :
          // on rend la main quoi qu'il arrive, le verrou doit se libérer.
          minuteries.push(setTimeout(() => termine({ code: null, sortie, erreur: null }), graceMs));
        }, graceMs));
      }, delaiMs));
    }
  });
}

module.exports = { CLASSES_RELEVE, commandeSondes, executeCommande, proprietes };
