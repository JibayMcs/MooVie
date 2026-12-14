'use strict';

// Les sondes du tableau de bord : une seule exécution à la fois, lecture des
// rapports, bascule entre deux relevés. Le lanceur est remplacé par un faux qui
// dépose les JSON attendus dans le dossier passé en `-Dmoovie.report`.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { creeSondes, resumeLecture } = require('./lib/sondes.js');

const silencieux = { log() {}, error() {}, warn() {} };
/** Résolveur de test : tout nom est public. Évite le DNS réel dans les tests. */
const RESOLUTION_PUBLIQUE = async () => [{ address: '93.184.216.34', family: 4 }];

function dossier(prefixe) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefixe));
}

function configDeTest(dataDir) {
  return { dataDir, webhookUrl: '', runner: 'gradle', gradle: './gradlew', bundleDir: '', intervalHours: 6 };
}

/** Lit le `-Dmoovie.report=…` d'une commande. */
function rapportDe(commande) {
  const arg = commande.args.find((a) => a.startsWith('-Dmoovie.report='));
  return arg.slice('-Dmoovie.report='.length);
}

test('une seule sonde à la fois : un déclenchement pendant une exécution est refusé', async () => {
  let liberer;
  const enAttente = new Promise((r) => { liberer = r; });
  const lanceur = async () => {
    await enAttente;
    return { code: 0, sortie: 'TRACE', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux, resoudre: RESOLUTION_PUBLIQUE });

  const premier = sondes.trace({ tmdb: 1, titre: 'Film', type: 'film' });
  assert.equal(sondes.estOccupe(), true);

  const refus = await sondes.releve();
  assert.match(refus.error, /déjà en cours/);
  const refus2 = await sondes.verifieUrls(['https://a.example/x']);
  assert.match(refus2.error, /déjà en cours/);

  liberer();
  const fini = await premier;
  assert.equal(fini.output, 'TRACE');
  assert.equal(sondes.estOccupe(), false, 'le verrou se relâche à la fin, même réussie');
});

test('le verrou se relâche même si la sonde échoue', async () => {
  const lanceur = async () => ({ code: null, sortie: '', erreur: 'ENOENT' });
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux });
  const r = await sondes.trace({ tmdb: 1, titre: 'Film', type: 'film' });
  assert.match(r.error, /impossible de lancer les sondes : ENOENT/);
  assert.equal(sondes.estOccupe(), false);
});

test('une trace de série passe la saison, les épisodes et le titre à la sonde', async () => {
  let vue = null;
  const lanceur = async (commande) => {
    vue = commande;
    return { code: 0, sortie: 'ok', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux });
  await sondes.trace({ tmdb: 31917, titre: 'Pretty Little Liars', type: 'serie', saison: 7, episodes: [4, 5] });
  assert.deepEqual(vue.args.filter((a) => a.startsWith('-Dmoovie.')).sort(), [
    '-Dmoovie.episodes=4,5',
    '-Dmoovie.probe=1',
    '-Dmoovie.publicOnly=1',
    '-Dmoovie.report=' + rapportDe(vue),
    '-Dmoovie.season=7',
    '-Dmoovie.title=Pretty Little Liars',
    '-Dmoovie.tmdb=31917',
  ].sort());
  assert.ok(vue.args.includes('*EpisodeTraceProbeTest'));
});

test('un dossier de rapport temporaire est supprimé après chaque exécution', async () => {
  let dossierRapport = null;
  const lanceur = async (commande) => {
    dossierRapport = rapportDe(commande);
    return { code: 0, sortie: '', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux, resoudre: RESOLUTION_PUBLIQUE });
  await sondes.verifieUrls(['https://a.example/x']);
  assert.equal(fs.existsSync(dossierRapport), false);
});

test('verifieUrls écrit les URL dans un fichier, jamais sur la ligne de commande', async () => {
  let fichier = null;
  let contenu = null;
  const lanceur = async (commande) => {
    const arg = commande.args.find((a) => a.startsWith('-Dmoovie.stream='));
    fichier = arg.slice('-Dmoovie.stream='.length);
    contenu = fs.readFileSync(fichier, 'utf8');
    return { code: 0, sortie: 'HÉBERGEURS', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux, resoudre: RESOLUTION_PUBLIQUE });
  const r = await sondes.verifieUrls(['https://a.example/x', 'https://b.example/y']);
  assert.equal(r.output, 'HÉBERGEURS');
  assert.equal(contenu, 'https://a.example/x\nhttps://b.example/y\n');
});

test('relevé : premier passage sans alerte, puis une bascule est détectée au passage suivant', async () => {
  const dataDir = dossier('moovie-d-');
  let hebergeurs = [{ name: 'uqload', alive: true, playable: 1, resolved: 1, tested: 1 }];
  const lanceur = async (commande) => {
    const rapport = rapportDe(commande);
    fs.writeFileSync(path.join(rapport, 'hosters.json'), JSON.stringify({ hosters: hebergeurs }));
    fs.writeFileSync(path.join(rapport, 'providers.json'), JSON.stringify({ providers: [{ name: 'fstream', alive: true, titles: 3 }] }));
    return { code: 0, sortie: '', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dataDir), racine: dossier('moovie-r-'), lanceur, log: silencieux });

  const premier = await sondes.releve();
  assert.equal(premier.events.length, 0);
  assert.equal(sondes.litHistorique().length, 1);

  hebergeurs = [{ name: 'uqload', alive: false, playable: 0, resolved: 0, tested: 1 }];
  const second = await sondes.releve();
  const bascules = second.events.filter((e) => e.type === 'bascule');
  assert.equal(bascules.length, 1);
  assert.equal(bascules[0].name, 'uqload');
  assert.equal(bascules[0].alive, false);

  const resume = sondes.resume();
  assert.equal(resume.readings, 2);
  assert.equal(resume.lastReading.hebergeurs[0].alive, false);
  assert.equal(resume.alerts.length, 1, 'les alertes du dernier relevé sont exposées');
  assert.equal(resume.running, false);
  assert.equal('webhookUrl' in resume, false, 'aucune configuration dans le résumé');

  const historique = sondes.historiqueResume(10);
  assert.equal(historique.readings, 2);
  assert.equal(historique.alerts.length, 1);
});

test('relevé sans aucun rapport : erreur, jamais un relevé vide lu comme « tout est mort »', async () => {
  const dataDir = dossier('moovie-d-');
  const lanceur = async () => ({ code: 1, sortie: 'BUILD FAILED', erreur: null });
  const sondes = creeSondes({ config: configDeTest(dataDir), racine: dossier('moovie-r-'), lanceur, log: silencieux });
  const r = await sondes.releve();
  assert.equal(r.error, 'aucun rapport produit');
  assert.equal(sondes.litHistorique().length, 0);
});

test('verifieUrls refuse une URL qui résout vers le réseau interne, sans rien lancer', async () => {
  let lance = false;
  const lanceur = async () => {
    lance = true;
    return { code: 0, sortie: '', erreur: null };
  };
  const resoudre = async (nom) => (nom === 'routeur.example'
    ? [{ address: '192.168.1.1', family: 4 }]
    : [{ address: '93.184.216.34', family: 4 }]);
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux, resoudre });
  const r = await sondes.verifieUrls(['https://ok.example/x', 'https://routeur.example/admin']);
  assert.match(r.error, /URL refusée : routeur\.example/);
  assert.equal(lance, false, 'aucune sonde ne part vers une cible interne');
});

test('les sondes lancées par le MCP reçoivent toutes -Dmoovie.publicOnly=1', async () => {
  const vues = [];
  const lanceur = async (commande) => {
    vues.push(commande.args);
    return { code: 0, sortie: 'ok', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux, resoudre: RESOLUTION_PUBLIQUE });
  await sondes.trace({ tmdb: 1, titre: 'Film', type: 'film' });
  await sondes.trace({ tmdb: 2, titre: 'Serie', type: 'serie', saison: 1, episodes: [1] });
  await sondes.verifieUrls(['https://a.example/x']);
  assert.equal(vues.length, 3);
  for (const args of vues) assert.ok(args.includes('-Dmoovie.publicOnly=1'), args.join(' '));
});

test('le relevé planifié ne passe pas publicOnly : ses cibles sont celles de l\'application', async () => {
  let args = null;
  const lanceur = async (commande) => {
    args = commande.args;
    return { code: 1, sortie: '', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux });
  await sondes.releve();
  assert.equal(args.some((a) => a.startsWith('-Dmoovie.publicOnly')), false);
});

test('délai dépassé : erreur claire et verrou libéré ; chaque jeu reçoit son propre plafond', async () => {
  const delais = [];
  let depasse = true;
  const lanceur = async (_commande, options) => {
    delais.push(options.delaiMs);
    return depasse
      ? { code: null, sortie: 'bloqué', erreur: 'délai maximal de 60 s dépassé : sonde arrêtée', delaiDepasse: true }
      : { code: 0, sortie: 'ok', erreur: null };
  };
  const config = { ...configDeTest(dossier('moovie-d-')), readingTimeoutMinutes: 20, traceTimeoutMinutes: 5 };
  const sondes = creeSondes({ config, racine: dossier('moovie-r-'), lanceur, log: silencieux, resoudre: RESOLUTION_PUBLIQUE });

  const r = await sondes.trace({ tmdb: 1, titre: 'Film', type: 'film' });
  assert.match(r.error, /sonde arrêtée : délai maximal de 5 min dépassé/);
  assert.equal(sondes.estOccupe(), false, 'le verrou est libéré');

  depasse = false;
  const suivant = await sondes.verifieUrls(['https://a.example/x']);
  assert.equal(suivant.output, 'ok', 'une nouvelle exécution est acceptée');
  await sondes.releve();
  assert.deepEqual(delais, [5 * 60000, 5 * 60000, 20 * 60000]);
});

test('toute propriété moovie.* passée par le tableau de bord est relayée à la JVM de test par Gradle', async () => {
  // En mode gradle, -D… arrive au client Gradle, pas à la JVM des tests :
  // app/build.gradle.kts relaie une liste blanche. Une propriété absente de
  // cette liste (moovie.publicOnly l'a été) est perdue sans bruit.
  const gradle = fs.readFileSync(path.join(__dirname, '..', '..', 'app', 'build.gradle.kts'), 'utf8');
  const debut = gradle.indexOf('tasks.withType<Test>().configureEach {');
  assert.ok(debut >= 0, 'bloc de configuration des tests introuvable');
  const bloc = gradle.slice(debut, gradle.indexOf('\n}\n', debut));
  const relayees = new Set([...bloc.matchAll(/"(moovie\.[A-Za-z0-9.]+)"/g)].map((m) => m[1]));

  const vues = new Set();
  const lanceur = async (commande) => {
    for (const a of commande.args) {
      const m = /^-D(moovie\.[A-Za-z0-9.]+)=/.exec(a);
      if (m) vues.add(m[1]);
    }
    return { code: 0, sortie: '', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dossier('moovie-d-')), racine: dossier('moovie-r-'), lanceur, log: silencieux, resoudre: RESOLUTION_PUBLIQUE });
  await sondes.releve();
  await sondes.trace({ tmdb: 1, titre: 'Film', type: 'film' });
  await sondes.trace({ tmdb: 2, titre: 'Serie', type: 'serie', saison: 1, episodes: [1] });
  await sondes.verifieUrls(['https://a.example/x']);

  assert.ok(vues.has('moovie.publicOnly'));
  for (const cle of vues) assert.ok(relayees.has(cle), `${cle} n'est pas relayée par app/build.gradle.kts`);
});

test('résumé : hosterStates classe les hébergeurs, le MCP et l API status le reçoivent', async () => {
  const dataDir = dossier('moovie-d-');
  const hebergeurs = [
    { name: 'uqload', alive: true, playable: 1, resolved: 1, tested: 1, links: 2, supported: true, gated: false },
  ];
  let suivant = hebergeurs;
  const lanceur = async (commande) => {
    const rapport = rapportDe(commande);
    fs.writeFileSync(path.join(rapport, 'hosters.json'), JSON.stringify({ hosters: suivant }));
    return { code: 0, sortie: '', erreur: null };
  };
  const sondes = creeSondes({ config: configDeTest(dataDir), racine: dossier('moovie-r-'), lanceur, log: silencieux });
  await sondes.releve();

  suivant = [
    { name: 'uqload', alive: false, playable: 0, resolved: 0, tested: 1, links: 2, supported: true, gated: false },
    { name: 'filemoon', alive: false, playable: 0, resolved: 0, tested: 1, links: 7, supported: false, gated: true },
    { name: 'sendvid', alive: false, playable: 0, resolved: 0, tested: 1, links: 2, supported: false, gated: false },
  ];
  await sondes.releve();

  const etats = sondes.resume().hosterStates;
  assert.deepEqual(etats.tombe.map((x) => x.name), ['uqload']);
  assert.deepEqual(etats.en_panne, []);
  assert.deepEqual(etats.replies.map((x) => [x.name, x.etat]), [['filemoon', 'protege'], ['sendvid', 'non_pris_en_charge']]);
  assert.deepEqual(sondes.classement().tombe.map((x) => x.name), ['uqload']);
});

test('historique : plafonné à historyMax, les relevés les plus anciens sont retirés', async () => {
  const dataDir = dossier('moovie-d-');
  let n = 0;
  const lanceur = async (commande) => {
    n += 1;
    const rapport = rapportDe(commande);
    fs.writeFileSync(path.join(rapport, 'hosters.json'), JSON.stringify({ hosters: [{ name: 'uqload', alive: true, n }] }));
    fs.writeFileSync(path.join(rapport, 'providers.json'), JSON.stringify({ providers: [] }));
    return { code: 0, sortie: '', erreur: null };
  };
  const config = { ...configDeTest(dataDir), historyMax: 3 };
  const sondes = creeSondes({ config, racine: dossier('moovie-r-'), lanceur, log: silencieux });
  for (let i = 0; i < 5; i++) await sondes.releve();

  const hist = sondes.litHistorique();
  assert.deepEqual(hist.map((s) => s.hosters[0].n), [3, 4, 5]);
  const lignes = fs.readFileSync(path.join(dataDir, 'history.jsonl'), 'utf8').split('\n').filter(Boolean);
  assert.equal(lignes.length, 3, 'le fichier lui-même est borné');
  assert.equal(fs.existsSync(path.join(dataDir, 'history.jsonl.tmp')), false);

  // Une instance neuve relit le fichier borné.
  const relu = creeSondes({ config, racine: dossier('moovie-r-'), lanceur, log: silencieux });
  assert.equal(relu.litHistorique().length, 3);
});

test('historique : gardé en mémoire, relu si le fichier change, protégé des mutations', async () => {
  const dataDir = dossier('moovie-d-');
  const fichier = path.join(dataDir, 'history.jsonl');
  fs.writeFileSync(fichier, JSON.stringify({ at: 'a' }) + '\n');
  const sondes = creeSondes({ config: configDeTest(dataDir), racine: dossier('moovie-r-'), log: silencieux });

  const lu = sondes.litHistorique();
  assert.equal(lu.length, 1);
  lu.push({ at: 'intrus' });
  assert.equal(sondes.litHistorique().length, 1, 'modifier la copie rendue ne touche pas au cache');

  fs.appendFileSync(fichier, JSON.stringify({ at: 'b' }) + '\n');
  assert.deepEqual(sondes.litHistorique().map((s) => s.at), ['a', 'b'], 'un ajout hors du tableau de bord est vu');
});

test('resumeLecture : recopie challenged et deleted pour les hébergeurs', () => {
  const r = resumeLecture({
    at: 'x',
    hosters: [
      { name: 'a', alive: false, tested: 2, challenged: 0, deleted: 2 },
      { name: 'b', alive: true },
    ],
  });
  assert.equal(r.hebergeurs[0].deleted, 2);
  assert.equal(r.hebergeurs[0].challenged, 0);
  assert.equal(r.hebergeurs[1].deleted, null);
});
