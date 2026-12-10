'use strict';

// Le choix du lanceur et la forme exacte des commandes. Aucune sonde n'est
// lancée : le mode bundle est testé avec un faux run-probes.sh qui rend ses
// arguments, pour vérifier le contrat sans Gradle.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { commandeSondes, executeCommande, CLASSES_RELEVE, proprietes } = require('./lib/lanceur.js');
const { spawnSync } = require('node:child_process');

const SCRIPT_REEL = path.join(__dirname, 'probe', 'run-probes.sh');

/**
 * Un paquet de sondes factice, mais avec le vrai run-probes.sh : une classe
 * `FooProbeTest` compilée (fichier vide) et un faux `java` qui rend ses arguments.
 */
function faussePaquet() {
  const dossier = fs.mkdtempSync(path.join(os.tmpdir(), 'moovie-paquet-test-'));
  fs.copyFileSync(SCRIPT_REEL, path.join(dossier, 'run-probes.sh'));
  fs.chmodSync(path.join(dossier, 'run-probes.sh'), 0o755);
  fs.mkdirSync(path.join(dossier, 'classes', 'test', 'fr', 'moovie', 'tv'), { recursive: true });
  fs.mkdirSync(path.join(dossier, 'classes', 'main'), { recursive: true });
  fs.mkdirSync(path.join(dossier, 'lib'));
  fs.writeFileSync(path.join(dossier, 'classes', 'test', 'fr', 'moovie', 'tv', 'FooProbeTest.class'), '');
  const java = path.join(dossier, 'java-factice');
  fs.writeFileSync(
    java,
    '#!/usr/bin/env bash\n'
    + 'if [ "$1" = "-version" ]; then echo \'openjdk version "17"\' >&2; exit 0; fi\n'
    + 'for a in "$@"; do printf \'%s\\n\' "$a"; done\n',
  );
  fs.chmodSync(java, 0o755);
  return { dossier, java };
}

test('run-probes.sh réel : le contrat du lanceur (<classes> -- <-D…>) est accepté et transmis à la JVM', () => {
  const { dossier, java } = faussePaquet();
  const cfg = { runner: 'bundle', gradle: './gradlew', bundleDir: dossier };
  const c = commandeSondes(cfg, {
    classes: ['FooProbeTest'],
    props: { 'moovie.report': '/tmp/rapport-x' },
    racine: dossier,
  });
  const r = spawnSync(c.cmd, c.args, { cwd: c.cwd, encoding: 'utf8', env: { ...process.env, JAVA: java } });
  assert.equal(r.status, 0, r.stderr);
  const lignes = r.stdout.split('\n');
  assert.ok(lignes.includes('-Dmoovie.probe=1'), 'sonde activée par défaut');
  assert.ok(lignes.includes('-Dmoovie.report=/tmp/rapport-x'), 'propriété -D transmise');
  assert.ok(lignes.includes('org.junit.runner.JUnitCore'));
  assert.ok(lignes.includes('fr.moovie.tv.FooProbeTest'), 'la classe est résolue depuis son nom simple');
  assert.ok(!lignes.includes('--'), 'le séparateur ne va pas à la JVM');
});

test('run-probes.sh réel : --list liste les sondes du paquet', () => {
  const { dossier } = faussePaquet();
  const r = spawnSync(path.join(dossier, 'run-probes.sh'), ['--list'], { encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
  assert.equal(r.stdout.trim(), 'fr.moovie.tv.FooProbeTest');
});

test('run-probes.sh réel : après -- seul -D… est accepté, rien d\'autre', () => {
  const { dossier, java } = faussePaquet();
  const r = spawnSync(
    path.join(dossier, 'run-probes.sh'),
    ['FooProbeTest', '--', '-Dmoovie.x=1', 'FooProbeTest'],
    { encoding: 'utf8', env: { ...process.env, JAVA: java } },
  );
  assert.equal(r.status, 2);
  assert.match(r.stderr, /après -- : seules les propriétés -D/);
});

test('run-probes.sh réel : une sonde inconnue est refusée avant toute JVM', () => {
  const { dossier, java } = faussePaquet();
  const r = spawnSync(
    path.join(dossier, 'run-probes.sh'),
    ['InexistanteProbeTest', '--', '-Dmoovie.x=1'],
    { encoding: 'utf8', env: { ...process.env, JAVA: java } },
  );
  assert.equal(r.status, 2);
  assert.match(r.stderr, /sonde introuvable : InexistanteProbeTest/);
  assert.equal(r.stdout.includes('JUnitCore'), false, 'le faux java n\'a pas été lancé');
});

const RACINE = '/depot';
const GRADLE = { runner: 'gradle', gradle: './gradlew', bundleDir: '' };
const PROPS = { 'moovie.probe': '1', 'moovie.report': '/tmp/rapport' };

test('mode gradle : même commande qu\'avant, depuis la racine du dépôt', () => {
  const c = commandeSondes(GRADLE, { classes: ['HosterHealthProbeTest'], props: PROPS, racine: RACINE });
  assert.equal(c.cmd, './gradlew');
  assert.equal(c.cwd, RACINE);
  assert.deepEqual(c.args, [
    ':app:desktopTest',
    '--tests', '*HosterHealthProbeTest',
    '--rerun',
    '-Dmoovie.probe=1',
    '-Dmoovie.report=/tmp/rapport',
  ]);
});

test('mode bundle : run-probes.sh <classes> -- <propriétés>, dans le dossier du paquet', () => {
  const cfg = { runner: 'bundle', gradle: './gradlew', bundleDir: '/opt/probes' };
  const c = commandeSondes(cfg, { classes: CLASSES_RELEVE, props: PROPS, racine: RACINE });
  assert.equal(c.cmd, path.join('/opt/probes', 'run-probes.sh'));
  assert.equal(c.cwd, '/opt/probes');
  assert.deepEqual(c.args, [
    ...CLASSES_RELEVE,
    '--',
    '-Dmoovie.probe=1',
    '-Dmoovie.report=/tmp/rapport',
  ]);
});

test('les classes du relevé sont celles de la version Gradle, dans le même ordre', () => {
  assert.deepEqual(CLASSES_RELEVE, [
    'HosterHealthProbeTest',
    'ProviderHealthProbeTest',
    'QuickCoverageProbeTest',
    'DomainHealthProbeTest',
    'RedundancyReportProbeTest',
    'HosterUrlsProbeTest',
  ]);
});

test('mode bundle sans bundleDir refusé', () => {
  assert.throws(
    () => commandeSondes({ runner: 'bundle', gradle: './gradlew', bundleDir: '' }, { classes: ['X'], props: {}, racine: RACINE }),
    /sans bundleDir/,
  );
});

test('runner inconnu refusé', () => {
  assert.throws(
    () => commandeSondes({ runner: 'make', gradle: './gradlew', bundleDir: '' }, { classes: ['X'], props: {}, racine: RACINE }),
    /runner inconnu/,
  );
});

test('un nom de classe avec de la ponctuation est refusé', () => {
  for (const mauvais of ['Foo;rm', '../Foo', 'Foo Bar', '*Foo', '']) {
    assert.throws(
      () => commandeSondes(GRADLE, { classes: [mauvais], props: {}, racine: RACINE }),
      /nom de sonde refusé/,
      `« ${mauvais} » doit être refusé`,
    );
  }
});

test('une propriété hors de l\'espace moovie.* est refusée', () => {
  assert.throws(() => proprietes({ 'java.io.tmpdir': '/x' }), /propriété système refusée/);
  assert.throws(() => proprietes({ 'moovie.x y': '1' }), /propriété système refusée/);
});

test('une valeur avec caractère de contrôle est refusée', () => {
  assert.throws(() => proprietes({ 'moovie.title': 'a\nb' }), /caractère de contrôle/);
  assert.throws(() => proprietes({ 'moovie.title': 'a\u0000b' }), /caractère de contrôle/);
});

test('une valeur avec guillemets et point-virgule reste un seul argument', () => {
  const hostile = `"; rm -rf ~ ; echo "`;
  assert.deepEqual(proprietes({ 'moovie.title': hostile }), [`-Dmoovie.title=${hostile}`]);
});

test('executeCommande transmet les arguments sans shell : une valeur hostile reste intacte', async () => {
  // Un vrai exécutable, qui rend ses arguments en JSON : on vérifie ce que le
  // processus enfant reçoit, pas ce qu'un shell en aurait fait.
  const dossier = fs.mkdtempSync(path.join(os.tmpdir(), 'moovie-lanceur-test-'));
  const script = path.join(dossier, 'echo-args.js');
  fs.writeFileSync(script, 'process.stdout.write(JSON.stringify(process.argv.slice(2)));\n');
  const hostile = `"; touch pwned ; $(id) \`id\``;
  const r = await executeCommande({
    cmd: process.execPath,
    args: [script, 'HosterUrlsProbeTest', '--', ...proprietes({ 'moovie.title': hostile })],
    cwd: dossier,
  });
  assert.equal(r.code, 0);
  assert.deepEqual(JSON.parse(r.sortie), ['HosterUrlsProbeTest', '--', `-Dmoovie.title=${hostile}`]);
  assert.equal(fs.existsSync(path.join(dossier, 'pwned')), false);
});

test('executeCommande : un binaire absent rend une erreur, ne rejette pas', async () => {
  const r = await executeCommande({ cmd: '/chemin/inexistant/gradlew', args: [], cwd: os.tmpdir() });
  assert.equal(r.code, null);
  assert.match(r.erreur, /ENOENT|inexistant/);
});

test('executeCommande : au-delà du délai, SIGTERM arrête la sonde et une erreur claire revient', async () => {
  const debut = Date.now();
  const r = await executeCommande(
    { cmd: process.execPath, args: ['-e', 'console.log("parti"); setInterval(() => {}, 1000)'], cwd: os.tmpdir() },
    { delaiMs: 300, graceMs: 2000 },
  );
  assert.equal(r.delaiDepasse, true);
  assert.match(r.erreur, /délai maximal .* dépassé : sonde arrêtée/);
  assert.match(r.sortie, /parti/, 'la sortie déjà produite est gardée');
  assert.ok(Date.now() - debut < 2000, 'SIGTERM suffit ici, sans attendre la grâce');
});

test('executeCommande : un processus qui ignore SIGTERM est tué par SIGKILL', async () => {
  const r = await executeCommande(
    {
      cmd: process.execPath,
      args: ['-e', 'process.on("SIGTERM", () => {}); console.log("pret"); setInterval(() => {}, 1000)'],
      cwd: os.tmpdir(),
    },
    { delaiMs: 500, graceMs: 300 },
  );
  assert.equal(r.delaiDepasse, true);
  assert.match(r.erreur, /dépassé/);
});

test('executeCommande : sans dépassement, aucun délai ne s\'en mêle', async () => {
  const r = await executeCommande(
    { cmd: process.execPath, args: ['-e', 'console.log("ok")'], cwd: os.tmpdir() },
    { delaiMs: 10000 },
  );
  assert.equal(r.code, 0);
  assert.equal(r.erreur, null);
  assert.equal(r.delaiDepasse, undefined);
});
