'use strict';

// Refuse les URL qui visent le réseau interne de la maison.
//
// Le tableau de bord récupère, depuis le Raspberry Pi, les URL qu'un client MCP
// authentifié lui donne. Sans ce contrôle, une URL pointant vers le routeur, un
// NAS ou un service local serait visitée depuis le Pi. Règles :
//   - une adresse IP littérale est refusée : un nom de domaine public est exigé ;
//   - les noms locaux (localhost, *.local, *.lan, *.home, *.internal) et les
//     noms sans point sont refusés ;
//   - le nom est résolu avant tout envoi : si une de ses adresses est privée,
//     de bouclage, de lien local ou réservée, l'URL est refusée. Un nom qui ne
//     se résout pas est refusé aussi.
//
// Ce contrôle ne voit que le premier hôte. Les redirections, que la sonde suit
// (certains hébergeurs en enchaînent plus de vingt, on ne les désactive donc
// pas), sont couvertes côté JVM : le tableau de bord passe systématiquement
// `-Dmoovie.publicOnly=1` aux sondes lancées par le MCP (lib/sondes.js), et la
// passerelle HTTP de la sonde refuse alors, à chaque saut, tout nom qui résout
// vers une adresse non publique et toute IP littérale non publique (voir
// AdressesPubliques.kt). Ce filtre-là fait aussi foi pour le rebinding DNS : la
// résolution qui compte est celle de la connexion, pas celle d'ici.

const dns = require('node:dns');
const net = require('node:net');

/** Plages IPv4 non publiques (RFC 1918, bouclage, lien local, CGNAT, réservées). */
const PLAGES_V4 = [
  ['0.0.0.0', 8],
  ['10.0.0.0', 8],
  ['100.64.0.0', 10],
  ['127.0.0.0', 8],
  ['169.254.0.0', 16],
  ['172.16.0.0', 12],
  ['192.0.0.0', 24],
  ['192.0.2.0', 24],
  ['192.168.0.0', 16],
  ['198.18.0.0', 15],
  ['198.51.100.0', 24],
  ['203.0.113.0', 24],
  ['224.0.0.0', 4],
  ['240.0.0.0', 4],
];

/** Plages IPv6 non publiques, hors IPv4 embarquée (traitée à part). */
const PLAGES_V6 = [
  ['::', 128],
  ['::1', 128],
  ['100::', 64],
  ['fc00::', 7],
  ['fe80::', 10],
  ['fec0::', 10],
  ['ff00::', 8],
  ['2001:db8::', 32],
];

const LISTE_V4 = new net.BlockList();
for (const [adresse, prefixe] of PLAGES_V4) LISTE_V4.addSubnet(adresse, prefixe, 'ipv4');
const LISTE_V6 = new net.BlockList();
for (const [adresse, prefixe] of PLAGES_V6) LISTE_V6.addSubnet(adresse, prefixe, 'ipv6');

const SUFFIXES_LOCAUX = ['.localhost', '.local', '.lan', '.home', '.internal'];

/** Les huit groupes d'une IPv6 (valeurs entières), ou null si illisible. */
function groupesIpv6(adresse) {
  let s = adresse.toLowerCase();
  if (s.includes('.')) {
    // Queue décimale (::ffff:1.2.3.4) : on la remplace par deux groupes hexa.
    const i = s.lastIndexOf(':');
    const o = s.slice(i + 1).split('.').map(Number);
    s = `${s.slice(0, i + 1)}${((o[0] << 8) | o[1]).toString(16)}:${((o[2] << 8) | o[3]).toString(16)}`;
  }
  const morceaux = s.split('::');
  if (morceaux.length > 2) return null;
  const tete = morceaux[0] ? morceaux[0].split(':') : [];
  const queue = morceaux.length === 2 && morceaux[1] ? morceaux[1].split(':') : [];
  let groupes = tete;
  if (morceaux.length === 2) {
    const zeros = 8 - tete.length - queue.length;
    if (zeros < 0) return null;
    groupes = [...tete, ...Array(zeros).fill('0'), ...queue];
  }
  if (groupes.length !== 8) return null;
  return groupes.map((g) => parseInt(g, 16));
}

/**
 * L'IPv4 portée par une IPv6 : mappée (::ffff:a.b.c.d), NAT64 (64:ff9b::/96)
 * ou compatible (::a.b.c.d). Rend la forme pointée, ou null.
 */
function ipv4Embarquee(g) {
  const mappee = g.slice(0, 5).every((x) => x === 0) && g[5] === 0xffff;
  const nat64 = g[0] === 0x64 && g[1] === 0xff9b && g.slice(2, 6).every((x) => x === 0);
  const compatible = g.slice(0, 6).every((x) => x === 0);
  if (!mappee && !nat64 && !compatible) return null;
  return `${g[6] >> 8}.${g[6] & 255}.${g[7] >> 8}.${g[7] & 255}`;
}

/** Vrai si l'adresse n'est pas publique. Une adresse illisible est traitée comme interdite. */
function adresseInterdite(adresse) {
  if (net.isIPv4(adresse)) return LISTE_V4.check(adresse, 'ipv4');
  if (!net.isIPv6(adresse)) return true;
  const g = groupesIpv6(adresse);
  if (!g) return true;
  const v4 = ipv4Embarquee(g);
  if (v4) return LISTE_V4.check(v4, 'ipv4');
  return LISTE_V6.check(adresse, 'ipv6');
}

/** Raison de refus d'un nom d'hôte, sur sa seule forme, ou null. */
function refusNomSyntaxe(hote) {
  const h = hote.toLowerCase().replace(/\.$/, '');
  if (h === '') return 'hôte vide';
  if (net.isIP(h.replace(/^\[|\]$/g, ''))) {
    return 'adresse IP littérale refusée : seul un nom de domaine public est accepté';
  }
  if (h === 'localhost' || SUFFIXES_LOCAUX.some((s) => h.endsWith(s))) return 'nom local refusé';
  if (!h.includes('.')) return 'nom sans point refusé (hôte interne probable)';
  return null;
}

/** Résolution réelle : toutes les adresses du nom, comme les verra la sonde. */
function resolutionSysteme(nom) {
  return dns.promises.lookup(nom, { all: true, verbatim: true });
}

/**
 * Vérifie une liste d'URL. Rend null si toutes sont publiques, sinon
 * `{ error }` avec la première refusée. Les noms sont résolus une fois chacun.
 *
 * @param {string[]} urls URL déjà validées comme https
 * @param {object} [options]
 * @param {(nom: string) => Promise<{address: string}[]>} [options.resoudre] résolveur (injecté en test)
 */
async function verifieCibles(urls, { resoudre = resolutionSysteme } = {}) {
  const verdicts = new Map();
  for (const url of urls) {
    const hote = new URL(url).hostname;
    const nom = hote.replace(/^\[|\]$/g, '').replace(/\.$/, '');
    if (!verdicts.has(nom)) verdicts.set(nom, await verdictHote(nom, resoudre));
    const raison = verdicts.get(nom);
    if (raison) return { error: `URL refusée : ${hote} : ${raison}` };
  }
  return null;
}

async function verdictHote(nom, resoudre) {
  const refus = refusNomSyntaxe(nom);
  if (refus) return refus;
  let adresses;
  try {
    adresses = await resoudre(nom);
  } catch {
    return 'nom non résolu';
  }
  if (!Array.isArray(adresses) || adresses.length === 0) return 'nom non résolu';
  if (adresses.some((a) => adresseInterdite(a.address))) {
    return 'résout vers une adresse privée, de bouclage ou réservée';
  }
  return null;
}

module.exports = { verifieCibles, adresseInterdite, refusNomSyntaxe };
