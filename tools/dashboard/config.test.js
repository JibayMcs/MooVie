'use strict';

// Configuration : fichier puis variables d'environnement, validation au démarrage.
// Hors réseau : des dossiers temporaires, aucun processus.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { chargeConfig } = require('./lib/config.js');

function dossierVide() {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'moovie-cfg-test-'));
}

const RACINE = '/depot';

test('sans fichier ni variable : défauts du poste de dev (gradle, 127.0.0.1)', () => {
  const cfg = chargeConfig({ env: {}, ici: dossierVide(), racine: RACINE });
  assert.equal(cfg.host, '127.0.0.1');
  assert.equal(cfg.port, 7788);
  assert.equal(cfg.runner, 'gradle');
  assert.equal(cfg.gradle, './gradlew');
  assert.equal(cfg.dataDir, path.join(RACINE, 'tools', 'reports'));
  assert.equal(cfg.requireCfAccess, false);
});

test('toutes les variables d\'environnement sont prises en compte, sans fichier', () => {
  const cfg = chargeConfig({
    env: {
      MOOVIE_SOURCES_HOST: '0.0.0.0',
      MOOVIE_SOURCES_PORT: '8080',
      MOOVIE_SOURCES_INTERVAL_HOURS: '2',
      MOOVIE_SOURCES_RUN_ON_START: '0',
      MOOVIE_SOURCES_WEBHOOK_URL: 'https://discord.example/hook',
      MOOVIE_SOURCES_RUNNER: 'bundle',
      MOOVIE_SOURCES_BUNDLE_DIR: '/opt/probes',
      MOOVIE_SOURCES_DATA_DIR: '/var/lib/moovie',
      MOOVIE_SOURCES_REQUIRE_CF_ACCESS: '1',
      MOOVIE_SOURCES_CF_TEAM_DOMAIN: 'equipe.cloudflareaccess.com',
      MOOVIE_SOURCES_CF_AUD: 'abc123',
    },
    ici: dossierVide(),
    racine: RACINE,
  });
  assert.equal(cfg.host, '0.0.0.0');
  assert.equal(cfg.port, 8080);
  assert.equal(cfg.intervalHours, 2);
  assert.equal(cfg.runOnStart, false);
  assert.equal(cfg.webhookUrl, 'https://discord.example/hook');
  assert.equal(cfg.runner, 'bundle');
  assert.equal(cfg.bundleDir, '/opt/probes');
  assert.equal(cfg.dataDir, '/var/lib/moovie');
  assert.equal(cfg.requireCfAccess, true);
  assert.equal(cfg.cfTeamDomain, 'equipe.cloudflareaccess.com');
  assert.equal(cfg.cfAud, 'abc123');
});

test('la variable d\'environnement l\'emporte sur config.json', () => {
  const ici = dossierVide();
  fs.writeFileSync(path.join(ici, 'config.json'), JSON.stringify({ port: 9000, runner: 'gradle' }));
  const cfg = chargeConfig({ env: { MOOVIE_SOURCES_PORT: '9100' }, ici, racine: RACINE });
  assert.equal(cfg.port, 9100);
  assert.equal(cfg.runner, 'gradle');
});

test('une variable vide est traitée comme absente', () => {
  const cfg = chargeConfig({ env: { MOOVIE_SOURCES_PORT: '', MOOVIE_SOURCES_RUNNER: '' }, ici: dossierVide(), racine: RACINE });
  assert.equal(cfg.port, 7788);
  assert.equal(cfg.runner, 'gradle');
});

test('config.example.json sert de repli quand config.json est absent', () => {
  const ici = dossierVide();
  fs.writeFileSync(path.join(ici, 'config.example.json'), JSON.stringify({ intervalHours: 12 }));
  assert.equal(chargeConfig({ env: {}, ici, racine: RACINE }).intervalHours, 12);
});

test('runner inconnu refusé', () => {
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_RUNNER: 'docker' }, ici: dossierVide(), racine: RACINE }),
    /runner : « gradle » ou « bundle »/,
  );
});

test('le mode bundle exige bundleDir', () => {
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_RUNNER: 'bundle' }, ici: dossierVide(), racine: RACINE }),
    /exige bundleDir/,
  );
});

test('port non entier ou hors plage refusé', () => {
  for (const port of ['abc', '-1', '70000', '1.5']) {
    assert.throws(
      () => chargeConfig({ env: { MOOVIE_SOURCES_PORT: port }, ici: dossierVide(), racine: RACINE }),
      /port|MOOVIE_SOURCES_PORT/,
      `port « ${port} » doit être refusé`,
    );
  }
});

test('booléen mal écrit refusé plutôt qu\'ignoré', () => {
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_REQUIRE_CF_ACCESS: 'oui' }, ici: dossierVide(), racine: RACINE }),
    /booléen attendu/,
  );
});

test('clé inconnue dans config.json refusée (une faute de frappe ne doit pas passer)', () => {
  const ici = dossierVide();
  fs.writeFileSync(path.join(ici, 'config.json'), JSON.stringify({ runnner: 'bundle' }));
  assert.throws(() => chargeConfig({ env: {}, ici, racine: RACINE }), /clé inconnue « runnner »/);
});

test('domaine d\'équipe sans AUD (ou l\'inverse) refusé', () => {
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_CF_TEAM_DOMAIN: 'equipe.cloudflareaccess.com' }, ici: dossierVide(), racine: RACINE }),
    /ensemble/,
  );
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_CF_AUD: 'abc' }, ici: dossierVide(), racine: RACINE }),
    /ensemble/,
  );
});

test('dataDir relatif résolu depuis la racine du dépôt', () => {
  const cfg = chargeConfig({ env: { MOOVIE_SOURCES_DATA_DIR: 'donnees' }, ici: dossierVide(), racine: RACINE });
  assert.equal(cfg.dataDir, path.join(RACINE, 'donnees'));
});

test('requireCfAccess sans équipe ni audience : configuration refusée', () => {
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_REQUIRE_CF_ACCESS: '1' }, ici: dossierVide(), racine: RACINE }),
    /requireCfAccess exige cfTeamDomain et cfAud/,
  );
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_REQUIRE_CF_ACCESS: '1', MOOVIE_SOURCES_CF_TEAM_DOMAIN: 'e.cloudflareaccess.com' }, ici: dossierVide(), racine: RACINE }),
    /requireCfAccess exige cfTeamDomain et cfAud/,
  );
});

test('le serveur s\'arrête avec un code non nul, avant d\'écouter, sans équipe Access', () => {
  const { spawnSync } = require('node:child_process');
  const serveur = require('node:path').join(__dirname, 'server.js');
  const r = spawnSync(process.execPath, [serveur], {
    env: { MOOVIE_SOURCES_REQUIRE_CF_ACCESS: '1', MOOVIE_SOURCES_PORT: '17788' },
    encoding: 'utf8',
    timeout: 10000,
  });
  assert.equal(r.status, 2);
  assert.match(r.stderr, /\[config\].*requireCfAccess exige cfTeamDomain et cfAud/);
});

test('cfTeamDomain : https:// et barre oblique finale retirés', () => {
  const cfg = chargeConfig({
    env: { MOOVIE_SOURCES_CF_TEAM_DOMAIN: ' https://Equipe.cloudflareaccess.com/ ', MOOVIE_SOURCES_CF_AUD: 'abc' },
    ici: dossierVide(),
    racine: RACINE,
  });
  assert.equal(cfg.cfTeamDomain, 'equipe.cloudflareaccess.com');
});

test('cfTeamDomain avec chemin ou autre schéma : refus clair au démarrage', () => {
  for (const mauvais of ['http://equipe.cloudflareaccess.com', 'equipe.cloudflareaccess.com/cdn-cgi', 'https://equipe.cloudflareaccess.com:443', 'equipe']) {
    assert.throws(
      () => chargeConfig({ env: { MOOVIE_SOURCES_CF_TEAM_DOMAIN: mauvais, MOOVIE_SOURCES_CF_AUD: 'abc' }, ici: dossierVide(), racine: RACINE }),
      /cfTeamDomain : nom d'hôte attendu/,
      mauvais,
    );
  }
});

test('allowedHosts : bouclage sur le port par défaut, liste séparée par des virgules en variable', () => {
  const defaut = chargeConfig({ env: { MOOVIE_SOURCES_PORT: '9001' }, ici: dossierVide(), racine: RACINE });
  assert.deepEqual(defaut.allowedHosts, ['127.0.0.1:9001', 'localhost:9001', '[::1]:9001']);
  const cfg = chargeConfig({ env: { MOOVIE_SOURCES_ALLOWED_HOSTS: 'A.example:7788, b.example ,' }, ici: dossierVide(), racine: RACINE });
  assert.deepEqual(cfg.allowedHosts, ['a.example:7788', 'b.example']);
});

test('délais des sondes : défauts 20 et 5 min, configurables, refusés si nuls', () => {
  const defaut = chargeConfig({ env: {}, ici: dossierVide(), racine: RACINE });
  assert.equal(defaut.readingTimeoutMinutes, 20);
  assert.equal(defaut.traceTimeoutMinutes, 5);
  const cfg = chargeConfig({
    env: { MOOVIE_SOURCES_READING_TIMEOUT_MINUTES: '30', MOOVIE_SOURCES_TRACE_TIMEOUT_MINUTES: '2.5' },
    ici: dossierVide(),
    racine: RACINE,
  });
  assert.equal(cfg.readingTimeoutMinutes, 30);
  assert.equal(cfg.traceTimeoutMinutes, 2.5);
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_TRACE_TIMEOUT_MINUTES: '0' }, ici: dossierVide(), racine: RACINE }),
    /traceTimeoutMinutes : nombre strictement positif/,
  );
});

test('historyMax : 2000 par défaut, configurable, refusé sous 2', () => {
  assert.equal(chargeConfig({ env: {}, ici: dossierVide(), racine: RACINE }).historyMax, 2000);
  const cfg = chargeConfig({ env: { MOOVIE_SOURCES_HISTORY_MAX: '500' }, ici: dossierVide(), racine: RACINE });
  assert.equal(cfg.historyMax, 500);
  assert.throws(
    () => chargeConfig({ env: { MOOVIE_SOURCES_HISTORY_MAX: '1' }, ici: dossierVide(), racine: RACINE }),
    /historyMax : entier supérieur ou égal à 2/,
  );
});
