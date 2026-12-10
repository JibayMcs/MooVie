'use strict';

// Les URL données par un client MCP ne doivent jamais viser le réseau interne
// de la maison. Résolveur injecté : aucun DNS réel n'est interrogé.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { verifieCibles, adresseInterdite, refusNomSyntaxe } = require('./lib/cibles.js');

const PUBLIQUE = async () => [{ address: '93.184.216.34', family: 4 }];

test('adresses non publiques : IPv4 privées, bouclage, lien local, CGNAT, réservées', () => {
  for (const a of [
    '0.0.0.0', '10.0.0.5', '100.64.0.1', '100.127.255.254', '127.0.0.1', '169.254.10.10',
    '172.16.0.1', '172.31.255.255', '192.0.0.8', '192.168.1.1', '198.18.0.1', '224.0.0.1',
    '240.0.0.1', '255.255.255.255',
  ]) {
    assert.equal(adresseInterdite(a), true, `${a} doit être refusée`);
  }
});

test('adresses non publiques : IPv6 (bouclage, unspecified, ULA, lien local, multicast)', () => {
  for (const a of ['::1', '::', 'fc00::1', 'fd12:3456::1', 'fe80::1', 'febf::1', 'ff02::1', '2001:db8::5', '100::1']) {
    assert.equal(adresseInterdite(a), true, `${a} doit être refusée`);
  }
});

test('IPv4 embarquée dans une IPv6 : mappée, NAT64, compatible, sous forme hexa ou pointée', () => {
  for (const a of ['::ffff:127.0.0.1', '::ffff:7f00:1', '::ffff:10.0.0.1', '::ffff:c0a8:101', '64:ff9b::a00:1', '::10.0.0.1']) {
    assert.equal(adresseInterdite(a), true, `${a} doit être refusée`);
  }
});

test('adresses publiques acceptées, y compris IPv6 et IPv4 mappée vers le public', () => {
  for (const a of ['93.184.216.34', '8.8.8.8', '172.32.0.1', '100.128.0.1', '2606:4700:4700::1111', '::ffff:8.8.8.8']) {
    assert.equal(adresseInterdite(a), false, `${a} doit être acceptée`);
  }
});

test('noms locaux, sans point et littéraux IP refusés sur leur seule forme', () => {
  for (const h of ['localhost', 'LOCALHOST.', 'app.localhost', 'nas.local', 'box.lan', 'a.home', 'svc.internal', 'intranet', '93.184.216.34', '[::1]']) {
    assert.notEqual(refusNomSyntaxe(h), null, `« ${h} » doit être refusé`);
  }
  assert.equal(refusNomSyntaxe('hoster.example'), null);
  assert.equal(refusNomSyntaxe('sub.hoster.example.'), null);
});

test('un nom public qui résout vers une adresse publique passe', async () => {
  assert.equal(await verifieCibles(['https://hoster.example/embed/1'], { resoudre: PUBLIQUE }), null);
});

test('un nom qui résout vers le réseau local est refusé', async () => {
  const resoudre = async () => [{ address: '192.168.1.1', family: 4 }];
  const r = await verifieCibles(['https://routeur.example/admin'], { resoudre });
  assert.match(r.error, /URL refusée : routeur\.example : .*privée/);
});

test('un nom à résolution mixte (une adresse publique, une privée) est refusé', async () => {
  const resoudre = async () => [{ address: '93.184.216.34', family: 4 }, { address: '10.0.0.7', family: 4 }];
  assert.notEqual(await verifieCibles(['https://mixte.example/x'], { resoudre }), null);
});

test('un nom IPv6 résolu vers ::1 ou vers une IPv4 mappée privée est refusé', async () => {
  const bouclage = async () => [{ address: '::1', family: 6 }];
  const mappe = async () => [{ address: '::ffff:192.168.0.9', family: 6 }];
  assert.notEqual(await verifieCibles(['https://a.example/x'], { resoudre: bouclage }), null);
  assert.notEqual(await verifieCibles(['https://b.example/x'], { resoudre: mappe }), null);
});

test('un nom qui ne se résout pas est refusé, sans rien envoyer', async () => {
  const resoudre = async () => { throw new Error('ENOTFOUND'); };
  const r = await verifieCibles(['https://inconnu.example/x'], { resoudre });
  assert.match(r.error, /non résolu/);
});

test('une IP littérale n\'est jamais résolue : refus immédiat', async () => {
  let appels = 0;
  const resoudre = async () => { appels++; return [{ address: '93.184.216.34', family: 4 }]; };
  for (const u of ['https://93.184.216.34/x', 'https://[2606:4700:4700::1111]/x', 'https://192.168.1.1/admin']) {
    const r = await verifieCibles([u], { resoudre });
    assert.match(r.error, /adresse IP littérale refusée/, u);
  }
  assert.equal(appels, 0);
});

test('verifieCibles : la première URL refusée est signalée, les noms ne sont résolus qu\'une fois', async () => {
  const noms = [];
  const resoudre = async (nom) => {
    noms.push(nom);
    return nom === 'interne.example' ? [{ address: '10.1.1.1', family: 4 }] : [{ address: '93.184.216.34', family: 4 }];
  };
  const urls = ['https://hoster.example/a', 'https://hoster.example/b', 'https://interne.example/c', 'https://interne.example/d'];
  const r = await verifieCibles(urls, { resoudre });
  assert.match(r.error, /URL refusée : interne\.example/);
  assert.deepEqual(noms, ['hoster.example', 'interne.example']);
});
