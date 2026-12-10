'use strict';

// Vérification Cloudflare Access, hors réseau : une vraie paire RSA générée
// pour chaque test, des clés publiques injectées à la place du téléchargement.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const { creeControleAcces } = require('./lib/cfaccess.js');

const EQUIPE = 'equipe.cloudflareaccess.com';
const AUD = 'aud-de-test';
const KID = 'cle-1';

function paire() {
  return crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
}

function jeton(cle, { charge = {}, entete = {}, kid = KID, alg = 'RS256' } = {}) {
  const h = Buffer.from(JSON.stringify({ alg, kid, ...entete })).toString('base64url');
  const p = Buffer.from(JSON.stringify({
    iss: `https://${EQUIPE}`,
    aud: [AUD],
    exp: Math.floor(Date.now() / 1000) + 600,
    ...charge,
  })).toString('base64url');
  const sig = crypto.sign('RSA-SHA256', Buffer.from(`${h}.${p}`), cle).toString('base64url');
  return `${h}.${p}.${sig}`;
}

/** Un téléchargement factice qui compte ses appels. */
function fauxTelechargement(cles) {
  const compteur = { n: 0 };
  const telecharge = async () => {
    compteur.n += 1;
    return cles;
  };
  return { telecharge, compteur };
}

function jwkDe(publique, kid = KID) {
  return { kid, kty: 'RSA', alg: 'RS256', use: 'sig', ...publique.export({ format: 'jwk' }) };
}

test('désactivé : toute requête passe', async () => {
  const c = creeControleAcces({ requis: false });
  assert.equal((await c.verifie({})).ok, true);
});

test('exigé : refus sans en-tête Cf-Access-Jwt-Assertion', async () => {
  const c = creeControleAcces({ requis: true });
  const r = await c.verifie({});
  assert.equal(r.ok, false);
  assert.match(r.raison, /Cf-Access-Jwt-Assertion absent/);
});

test('exigé sans équipe : la présence de l\'en-tête suffit (pas de signature à vérifier)', async () => {
  const c = creeControleAcces({ requis: true });
  assert.equal((await c.verifie({ 'cf-access-jwt-assertion': 'n\'importe.quoi.ici' })).ok, true);
});

test('jeton signé par la clé de l\'équipe, émetteur et audience justes : accepté', async () => {
  const { privateKey, publicKey } = paire();
  const { telecharge } = fauxTelechargement([jwkDe(publicKey)]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge });
  const r = await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey) });
  assert.deepEqual(r, { ok: true });
});

test('signature forgée (bonne clé annoncée, mauvaise clé de signature) : refusé', async () => {
  const bonne = paire();
  const forgee = paire();
  const { telecharge } = fauxTelechargement([jwkDe(bonne.publicKey)]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge });
  const r = await c.verifie({ 'cf-access-jwt-assertion': jeton(forgee.privateKey) });
  assert.equal(r.ok, false);
  assert.match(r.raison, /signature/);
});

test('jeton expiré : refusé', async () => {
  const { privateKey, publicKey } = paire();
  const { telecharge } = fauxTelechargement([jwkDe(publicKey)]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge });
  const expire = jeton(privateKey, { charge: { exp: Math.floor(Date.now() / 1000) - 3600 } });
  const r = await c.verifie({ 'cf-access-jwt-assertion': expire });
  assert.equal(r.ok, false);
  assert.match(r.raison, /expiré/);
});

test('mauvaise audience ou mauvais émetteur : refusés', async () => {
  const { privateKey, publicKey } = paire();
  const { telecharge } = fauxTelechargement([jwkDe(publicKey)]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge });

  const autreAud = await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey, { charge: { aud: ['autre'] } }) });
  assert.equal(autreAud.ok, false);
  assert.match(autreAud.raison, /audience/);

  const autreIss = await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey, { charge: { iss: 'https://ailleurs.example' } }) });
  assert.equal(autreIss.ok, false);
  assert.match(autreIss.raison, /émetteur/);
});

test('algorithme non RS256 (ex. none, HS256) : refusé sans rien vérifier', async () => {
  const { privateKey, publicKey } = paire();
  const { telecharge, compteur } = fauxTelechargement([jwkDe(publicKey)]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge });
  const r = await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey, { alg: 'HS256' }) });
  assert.equal(r.ok, false);
  assert.match(r.raison, /algorithme/);
  assert.equal(compteur.n, 0);
});

test('jeton mal formé : refusé', async () => {
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge: fauxTelechargement([]).telecharge });
  assert.equal((await c.verifie({ 'cf-access-jwt-assertion': 'pas.un.jeton.du.tout' })).ok, false);
  assert.equal((await c.verifie({ 'cf-access-jwt-assertion': 'deux.morceaux' })).ok, false);
});

test('clés injoignables : refus, jamais de passage par défaut', async () => {
  const { privateKey } = paire();
  const c = creeControleAcces({
    requis: true,
    equipe: EQUIPE,
    aud: AUD,
    telecharge: async () => { throw new Error('réseau coupé'); },
  });
  const r = await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey) });
  assert.equal(r.ok, false);
  assert.match(r.raison, /vérification impossible.*réseau coupé/);
});

test('cache des clés : une seule récupération pour plusieurs requêtes', async () => {
  const { privateKey, publicKey } = paire();
  const { telecharge, compteur } = fauxTelechargement([jwkDe(publicKey)]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge });
  for (let i = 0; i < 3; i++) {
    assert.equal((await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey) })).ok, true);
  }
  assert.equal(compteur.n, 1);
});

test('kid inconnu : une relance des clés, limitée à une par minute', async () => {
  const { privateKey, publicKey } = paire();
  let maintenant = 1_000_000;
  const { telecharge, compteur } = fauxTelechargement([jwkDe(publicKey, 'autre-kid')]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge, maintenant: () => maintenant });

  // Premier chargement, kid absent : pas de relance dans la même minute.
  const r1 = await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey) });
  assert.equal(r1.ok, false);
  assert.equal(compteur.n, 1);

  // Une minute plus tard, un kid toujours inconnu déclenche une relance.
  maintenant += 61_000;
  const r2 = await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey) });
  assert.equal(r2.ok, false);
  assert.equal(compteur.n, 2);

  // Mais pas une deuxième fois tant que la minute n'est pas écoulée.
  maintenant += 10_000;
  await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey) });
  assert.equal(compteur.n, 2);
});

test('cache expiré après une heure : les clés sont récupérées de nouveau', async () => {
  const { privateKey, publicKey } = paire();
  let maintenant = 1_000_000;
  const { telecharge, compteur } = fauxTelechargement([jwkDe(publicKey)]);
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge, maintenant: () => maintenant });
  await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey, { charge: { exp: Math.floor(maintenant / 1000) + 99999 } }) });
  maintenant += 61 * 60 * 1000;
  await c.verifie({ 'cf-access-jwt-assertion': jeton(privateKey, { charge: { exp: Math.floor(maintenant / 1000) + 99999 } }) });
  assert.equal(compteur.n, 2);
});

test('aucune clé chargée : un téléchargement en vol à la fois, délai minimal entre deux tentatives', async () => {
  const { privateKey } = paire();
  let t = 1_000_000;
  let appels = 0;
  let libere;
  const telecharge = () => {
    appels += 1;
    return new Promise((_, rejette) => { libere = () => rejette(new Error('réseau')); });
  };
  const c = creeControleAcces({ requis: true, equipe: EQUIPE, aud: AUD, telecharge, maintenant: () => t });
  const en = { 'cf-access-jwt-assertion': jeton(privateKey) };

  // Trois requêtes simultanées : un seul téléchargement.
  const simultanees = Promise.all([c.verifie(en), c.verifie(en), c.verifie(en)]);
  await new Promise((r) => setImmediate(r));
  assert.equal(appels, 1);
  libere();
  for (const r of await simultanees) assert.equal(r.ok, false);

  // Echec précédent : pas de nouvelle tentative avant le délai minimal.
  t += 10_000;
  const trop = await c.verifie(en);
  assert.equal(trop.ok, false);
  assert.equal(appels, 1);

  // Le délai écoulé, une nouvelle tentative a lieu.
  t += 60_000;
  const apres = c.verifie(en);
  await new Promise((r) => setImmediate(r));
  assert.equal(appels, 2);
  libere();
  await apres;
});
