'use strict';

// Vérification optionnelle de Cloudflare Access.
//
// Le service est censé se trouver derrière Access : cloudflared le joint, et
// seul le trafic authentifié par Access atteint l'application. Cette couche
// est une seconde ligne, activée par `requireCfAccess` :
//   - sans `cfTeamDomain` / `cfAud` : on exige la présence de l'en-tête
//     `Cf-Access-Jwt-Assertion`. Suffisant si rien ne peut joindre le port en
//     contournant Cloudflare (conteneur sans port publié), pas davantage ;
//   - avec `cfTeamDomain` et `cfAud` : on vérifie en plus la signature RS256 du
//     JWT contre les clés publiques de l'équipe, son émetteur, son audience et
//     son expiration. C'est la seule forme qui ne fait confiance à aucun
//     client qui sait écrire un en-tête.
//
// `/healthz` n'est jamais soumis à ce contrôle : le conteneur doit pouvoir
// répondre à sa sonde de santé sans jeton.

const crypto = require('node:crypto');
const https = require('node:https');

const EN_TETE = 'cf-access-jwt-assertion';
const CACHE_CLES_MS = 60 * 60 * 1000;
/** Délai minimal entre deux téléchargements des clés, pour un kid inconnu. */
const RELANCE_MIN_MS = 60 * 1000;
const TOLERANCE_S = 60;

function telechargeCles(equipe) {
  return new Promise((resolve, reject) => {
    const req = https.get(`https://${equipe}/cdn-cgi/access/certs`, { timeout: 5000 }, (res) => {
      if (res.statusCode !== 200) {
        res.resume();
        return reject(new Error(`clés Access : HTTP ${res.statusCode}`));
      }
      let corps = '';
      res.setEncoding('utf8');
      res.on('data', (d) => {
        corps += d;
        if (corps.length > 256 * 1024) req.destroy(new Error('clés Access trop volumineuses'));
      });
      res.on('end', () => {
        try {
          resolve(JSON.parse(corps).keys ?? []);
        } catch (e) {
          reject(e);
        }
      });
    });
    req.on('timeout', () => req.destroy(new Error('clés Access : délai dépassé')));
    req.on('error', reject);
  });
}

function decodeSegment(seg) {
  return JSON.parse(Buffer.from(seg, 'base64url').toString('utf8'));
}

/**
 * @returns {{ verifie: (headers: object) => Promise<{ok: boolean, raison?: string}> }}
 */
function creeControleAcces({
  requis = false,
  equipe = '',
  aud = '',
  telecharge = telechargeCles,
  maintenant = () => Date.now(),
} = {}) {
  let cles = new Map();
  let chargeeLe = 0;
  let derniereRelance = 0;
  let enVol = null;

  async function chargeCles(forcer) {
    const age = maintenant() - chargeeLe;
    if (!forcer && chargeeLe && age < CACHE_CLES_MS) return;
    // Un seul téléchargement à la fois : les requêtes concurrentes attendent le même.
    if (enVol) return enVol;
    // Délai minimal entre deux tentatives, y compris quand aucune clé n'a
    // encore été chargée : une première tentative échouée ne doit pas ouvrir
    // un téléchargement par requête. Le premier essai (derniereRelance à 0) passe.
    if (derniereRelance && maintenant() - derniereRelance < RELANCE_MIN_MS) {
      if (!chargeeLe) throw new Error('clés Access indisponibles, nouvelle tentative différée');
      return;
    }
    derniereRelance = maintenant();
    enVol = (async () => {
      const liste = await telecharge(equipe);
      const nouvelles = new Map();
      for (const k of liste) {
        if (k && k.kid && k.kty === 'RSA') nouvelles.set(k.kid, k);
      }
      cles = nouvelles;
      chargeeLe = maintenant();
    })();
    try {
      await enVol;
    } finally {
      enVol = null;
    }
  }

  async function clePour(kid) {
    await chargeCles(false);
    if (!cles.has(kid)) await chargeCles(true);
    const jwk = cles.get(kid);
    if (!jwk) return null;
    return crypto.createPublicKey({ key: { kty: 'RSA', n: jwk.n, e: jwk.e }, format: 'jwk' });
  }

  async function verifieJwt(jeton) {
    const morceaux = jeton.split('.');
    if (morceaux.length !== 3) return { ok: false, raison: 'jeton Access mal formé' };
    let entete;
    let charge;
    try {
      entete = decodeSegment(morceaux[0]);
      charge = decodeSegment(morceaux[1]);
    } catch {
      return { ok: false, raison: 'jeton Access illisible' };
    }
    if (entete.alg !== 'RS256' || typeof entete.kid !== 'string') {
      return { ok: false, raison: 'algorithme ou clé du jeton non acceptés' };
    }
    const cle = await clePour(entete.kid);
    if (!cle) return { ok: false, raison: 'clé de signature inconnue' };
    const signature = Buffer.from(morceaux[2], 'base64url');
    const signeOk = crypto.verify(
      'RSA-SHA256',
      Buffer.from(`${morceaux[0]}.${morceaux[1]}`),
      cle,
      signature,
    );
    if (!signeOk) return { ok: false, raison: 'signature du jeton invalide' };

    const maintS = Math.floor(maintenant() / 1000);
    if (typeof charge.exp !== 'number' || maintS > charge.exp + TOLERANCE_S) {
      return { ok: false, raison: 'jeton Access expiré' };
    }
    if (typeof charge.nbf === 'number' && maintS + TOLERANCE_S < charge.nbf) {
      return { ok: false, raison: 'jeton Access pas encore valide' };
    }
    if (charge.iss !== `https://${equipe}`) return { ok: false, raison: 'émetteur du jeton inattendu' };
    const audiences = Array.isArray(charge.aud) ? charge.aud : [charge.aud];
    if (!audiences.includes(aud)) return { ok: false, raison: 'audience du jeton inattendue' };
    return { ok: true };
  }

  return {
    actif: requis,
    async verifie(headers) {
      if (!requis) return { ok: true };
      const jeton = headers[EN_TETE];
      if (typeof jeton !== 'string' || jeton === '') {
        return { ok: false, raison: 'accès refusé : en-tête Cf-Access-Jwt-Assertion absent' };
      }
      if (!equipe) return { ok: true };
      try {
        const r = await verifieJwt(jeton);
        return r.ok ? r : { ok: false, raison: `accès refusé : ${r.raison}` };
      } catch (e) {
        // Clés injoignables : on refuse, on ne laisse pas passer sans preuve.
        return { ok: false, raison: `accès refusé : vérification impossible (${e.message})` };
      }
    },
  };
}

module.exports = { creeControleAcces, EN_TETE };
