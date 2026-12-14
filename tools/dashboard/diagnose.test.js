'use strict';

// Tests hors réseau de la comparaison et du diagnostic : des relevés fabriqués
// à la main, aucune sonde, aucun disque, aucun webhook.
//   node --test tools/dashboard/

const { test } = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const diag = require('./diagnose.js');
const { connaissancesHebergeurs, listeNonPrisEnCharge } = require('./lib/hebergeurs.js');

/** Ce que le code de l'app dit des hébergeurs, en réduit. */
const CONNUS = { extracteurs: new Set(['dood', 'uqload', 'voe']), nonPris: new Set(['netu']) };

const FICHIER_FSTREAM = 'app/src/commonMain/kotlin/fr/moovie/tv/data/sources/FstreamProvider.kt';
const FICHIER_UQLOAD = 'app/src/jvmCommon/kotlin/fr/moovie/tv/data/sources/host/UqloadExtractor.kt';

const h = (name, alive) => ({ name, alive, playable: 1, resolved: 1, tested: 1 });
const p = (name, alive) => ({ name, alive, titles: 3 });
const d = (provider, origine, statut, extra = {}) => ({
  provider,
  origin: origine,
  source: 'compile',
  status: statut,
  code: statut === 'dead' ? null : 200,
  redirectTo: null,
  error: null,
  alive: statut === 'ok' || statut === 'challenge',
  ...extra,
});

/** Un relevé. Sans `domains` tant qu'on ne le demande pas : l'ancien format. */
function releve(at, { hosters = [h('uqload', true)], providers = [p('fstream', true)], domains } = {}) {
  const s = { at, hosters, providers, coverage: null };
  if (domains) s.domains = domains;
  return s;
}

const evts = (hist, fichiers = []) => diag.evenements(hist, fichiers);

// ── Compatibilité des anciens instantanés ──────────────────────────────────

test('un ancien instantané sans domains ne déclenche aucune alerte domaine', () => {
  const ancien = releve('2026-11-01T00:00:00Z');
  const nouveau = releve('2026-11-01T06:00:00Z', {
    hosters: [h('uqload', false)],
    domains: [d('fstream', 'https://fs26.lol', 'dead')],
  });
  const hist = [ancien, nouveau];

  assert.deepEqual(diag.genresSuspendus(diag.reference(hist, 1), nouveau), []);
  const bascules = diag.compare(diag.reference(hist, 1), nouveau);
  assert.deepEqual(bascules.map((b) => b.kind), ['hébergeur']);

  const tous = evts(hist);
  assert.equal(tous.length, 1);
  assert.equal(tous[0].kind, 'hébergeur');
});

test("l'arrivée des domaines ne suspend ni les hébergeurs ni les catalogues", () => {
  const ancien = releve('2026-11-01T00:00:00Z');
  const nouveau = releve('2026-11-01T06:00:00Z', {
    hosters: [h('uqload', false)],
    providers: [p('fstream', false)],
    domains: [d('fstream', 'https://fs26.lol', 'ok')],
  });
  const bascules = diag.compare(diag.reference([ancien, nouveau], 1), nouveau);
  assert.deepEqual(bascules.map((b) => `${b.kind}:${b.name}`).sort(), ['catalogue:fstream', 'hébergeur:uqload']);
});

test('le premier relevé avec domaines pose la référence sans alerter, même sur une redirection', () => {
  const ancien = releve('2026-11-01T00:00:00Z');
  const premier = releve('2026-11-01T06:00:00Z', {
    domains: [
      d('fstream', 'https://french-stream.net', 'redirect', { redirectTo: 'https://nouveau.example', alive: false }),
      d('fstream', 'https://fs26.lol', 'dead'),
    ],
  });
  const hist = [ancien, premier];
  assert.deepEqual(diag.compare(diag.reference(hist, 1), premier), []);
  assert.deepEqual(diag.nouvellesRedirections(hist.slice(0, 1), premier), []);
  assert.deepEqual(evts(hist), []);
});

test("un changement de forme d'un genre ne suspend que ce genre", () => {
  const ancien = releve('2026-11-01T00:00:00Z', { hosters: [h('uqload', true)], providers: [p('fstream', true)] });
  // Les hébergeurs changent de forme ; les catalogues non.
  const nouveau = {
    at: '2026-11-01T06:00:00Z',
    hosters: [{ name: 'uqload', alive: false, tested: 1 }],
    providers: [p('fstream', false)],
    coverage: null,
  };
  const hist = [ancien, nouveau];
  assert.deepEqual(diag.genresSuspendus(ancien, nouveau), ['hosters']);
  const bascules = diag.compare(ancien, nouveau);
  assert.deepEqual(bascules.map((b) => b.kind), ['catalogue']);
});

// ── Diagnostic des catalogues ──────────────────────────────────────────────

test('catalogue tombé et tous ses domaines morts : domaine mort, annuaire, pas de release', () => {
  const hist = [
    releve('2026-11-01T00:00:00Z', { domains: [d('fstream', 'https://fs26.lol', 'ok')] }),
    releve('2026-11-01T06:00:00Z', {
      providers: [p('fstream', false)],
      domains: [d('fstream', 'https://fs26.lol', 'dead'), d('fstream', 'https://french-stream.net', 'dead')],
    }),
  ];
  const e = evts(hist).find((x) => x.kind === 'catalogue');
  assert.equal(e.kind, 'catalogue');
  assert.equal(e.alive, false);
  assert.match(e.action, /^domaine mort : trouver le nouveau domaine/);
  assert.ok(e.action.includes('tools/domains.json'));
  assert.ok(e.action.includes('gh release upload v0.0.0-annuaire tools/domains.json --clobber'));
  assert.ok(e.action.includes("pas de release de l'app"));
});

test('catalogue tombé avec un domaine qui répond : le code est à corriger, fichier nommé', () => {
  const hist = [
    releve('2026-11-01T00:00:00Z', { domains: [d('fstream', 'https://fs26.lol', 'ok')] }),
    releve('2026-11-01T06:00:00Z', {
      providers: [p('fstream', false)],
      domains: [d('fstream', 'https://fs26.lol', 'ok'), d('fstream', 'https://french-stream.net', 'dead')],
    }),
  ];
  const e = evts(hist, [FICHIER_FSTREAM]).find((x) => x.kind === 'catalogue');
  assert.ok(e.action.includes('le site répond'));
  assert.ok(e.action.includes('le code du provider est à corriger'));
  assert.ok(e.action.includes(FICHIER_FSTREAM));
  assert.ok(e.action.includes("→ release de l'app"));
});

test('sans fichier trouvé, le code du provider est nommé seul', () => {
  const e = diag.diagnostique(
    { kind: 'catalogue', name: 'fstream', alive: false },
    releve('t', { domains: [d('fstream', 'https://fs26.lol', 'ok')] }),
    [],
  );
  assert.ok(e.includes("provider « fstream »"));
  assert.ok(!e.includes('.kt'));
});

test('catalogue tombé dont le domaine est en défi : anti-bot, sans backend', () => {
  const e = diag.diagnostique(
    { kind: 'catalogue', name: 'catalogue-factice', alive: false },
    releve('t', { domains: [d('catalogue-factice', 'https://catalogue-factice.example', 'challenge')] }),
    [],
  );
  assert.ok(e.includes('anti-bot'));
  assert.ok(e.includes('probablement pas réparable sans backend'));
});

test('catalogue tombé sans relevé de domaines : le diagnostic le dit', () => {
  const e = diag.diagnostique({ kind: 'catalogue', name: 'fstream', alive: false }, releve('t'), []);
  assert.equal(e, 'pas de diagnostic de domaine (relevé sans domaines)');
});

// ── Hébergeurs et retours ──────────────────────────────────────────────────

test("hébergeur tombé : extracteur à vérifier, fichier nommé si présent", () => {
  const e = diag.diagnostique({ kind: 'hébergeur', name: 'uqload', alive: false }, releve('t'), [FICHIER_UQLOAD]);
  assert.ok(e.startsWith('extracteur à vérifier'));
  assert.ok(e.includes(FICHIER_UQLOAD));
  assert.ok(e.includes("→ release de l'app"));
});

test('hébergeur de retour : la piste UNSUPPORTED_HOSTERS seulement pour un nom de la liste', () => {
  const retour = (name, connus) => diag.diagnostique({ kind: 'hébergeur', name, alive: true }, releve('t'), [], connus);
  assert.ok(retour('netu', CONNUS).includes('retirer « netu » de UNSUPPORTED_HOSTERS'));
  assert.equal(retour('voe', CONNUS), '');
  assert.equal(retour('netu'), '', 'liste non lue : aucune piste');
  assert.equal(diag.diagnostique({ kind: 'catalogue', name: 'fstream', alive: true }, releve('t'), [], CONNUS), '');
});

test('fichierAttendu ignore la casse et la ponctuation', () => {
  assert.equal(diag.fichierAttendu('fstream', 'Provider', [FICHIER_FSTREAM]), FICHIER_FSTREAM);
  assert.equal(diag.fichierAttendu('uqload', 'Extractor', [FICHIER_UQLOAD]), FICHIER_UQLOAD);
  assert.equal(diag.fichierAttendu('uqload', 'Provider', [FICHIER_UQLOAD]), null);
});

// ── Redirections ───────────────────────────────────────────────────────────

test('redirection vers une autre origine : entrée proposée en tête de la liste', () => {
  const hist = [
    releve('2026-11-01T00:00:00Z', { domains: [d('fstream', 'https://french-stream.net', 'dead')] }),
    releve('2026-11-01T06:00:00Z', {
      domains: [d('fstream', 'https://french-stream.net', 'redirect', { redirectTo: 'https://fstream.nouveau', code: 301 })],
    }),
  ];
  const [r] = evts(hist);
  assert.equal(r.type, 'redirection');
  assert.equal(r.target, 'https://fstream.nouveau');
  assert.ok(r.action.includes('ajouter « https://fstream.nouveau » en tête de la liste « fstream » dans tools/domains.json'));
});

test('une cible de redirection n est proposée qu une fois, puis une seule fois par nouvelle cible', () => {
  const base = releve('t0', { domains: [d('fstream', 'https://french-stream.net', 'dead')] });
  const vers = (cible, at) => releve(at, {
    domains: [d('fstream', 'https://french-stream.net', 'redirect', { redirectTo: cible, code: 301 })],
  });
  const hist = [base, vers('https://a.example', 't1'), vers('https://a.example', 't2'), vers('https://b.example', 't3')];
  const cibles = evts(hist).filter((e) => e.type === 'redirection').map((e) => e.target);
  assert.deepEqual(cibles.sort(), ['https://a.example', 'https://b.example']);
});

test('une cible déjà présente dans l annuaire n est pas proposée à nouveau', () => {
  const hist = [
    releve('t0', { domains: [d('fstream', 'https://fs26.lol', 'ok'), d('fstream', 'https://french-stream.net', 'dead')] }),
    releve('t1', {
      domains: [
        d('fstream', 'https://french-stream.net', 'redirect', { redirectTo: 'https://fs26.lol', code: 301 }),
        d('fstream', 'https://fs26.lol', 'ok'),
      ],
    }),
  ];
  assert.equal(evts(hist).filter((e) => e.type === 'redirection').length, 0);
});

// ── Message Discord ────────────────────────────────────────────────────────

test('tronque à 2000 caractères, en coupant entre deux lignes', () => {
  const texte = Array.from({ length: 400 }, (_, i) => `ligne ${i} ${'x'.repeat(20)}`).join('\n');
  const sortie = diag.tronque(texte);
  assert.ok(sortie.length <= diag.LIMITE_DISCORD);
  assert.ok(sortie.endsWith('(message tronqué)'));
  // Chaque ligne conservée est entière.
  for (const ligne of sortie.split('\n').slice(0, -1)) assert.match(ligne, /^ligne \d+ x{20}$/);
});

test('un texte court n est pas touché, une ligne unique trop longue est coupée sans scinder une paire', () => {
  assert.equal(diag.tronque('court'), 'court');
  const long = '😀'.repeat(1500); // 3000 unités de code, 2 par emoji
  const sortie = diag.tronque(long);
  assert.ok(sortie.length <= diag.LIMITE_DISCORD);
  // Pas de demi-paire en fin de partie conservée.
  const avantSuite = sortie.slice(0, sortie.indexOf('\n…'));
  assert.equal(avantSuite.length % 2, 0);
});

test("le message d'un relevé très chargé reste sous la limite Discord", () => {
  const hosters = Array.from({ length: 120 }, (_, i) => h(`hebergeur${i}`, false));
  const hist = [
    releve('t0', { hosters: hosters.map((x) => ({ ...x, alive: true })) }),
    releve('t1', { hosters }),
  ];
  const instantane = hist[1];
  const msg = diag.composeAlerte(evts(hist), instantane);
  assert.ok(msg.length <= diag.LIMITE_DISCORD);
  assert.ok(msg.includes('Tombé'));
});

test('composeAlerte : une redirection seule suffit à produire un message', () => {
  const hist = [
    releve('t0', { domains: [d('fstream', 'https://french-stream.net', 'dead')] }),
    releve('t1', {
      domains: [d('fstream', 'https://french-stream.net', 'redirect', { redirectTo: 'https://fstream.nouveau', code: 301 })],
    }),
  ];
  const msg = diag.composeAlerte(evts(hist), hist[1]);
  assert.ok(msg.includes('Redirection à ajouter'));
  assert.ok(msg.includes('Domaines vivants : **0/1**'));
});

test("composeAlerte n'écrit rien quand il n'y a aucun événement", () => {
  const hist = [releve('t0'), releve('t1')];
  assert.equal(diag.composeAlerte(evts(hist), hist[1]), null);
});

// ── Redondance par langue et couverture des hébergeurs ─────────────────────

const red = (title, langues, catalogues = {}) => ({ title, category: 'film', languages: langues, catalogues });
const cov = (name, claimed, extra = {}) => ({ name, links: 3, claimed, sniffed: 0, none: 0, failed: 0, ...extra });

function avecMesures(at, { redundancy, hostercoverage } = {}) {
  const s = releve(at);
  if (redundancy) s.redundancy = redundancy;
  if (hostercoverage) s.hostercoverage = hostercoverage;
  return s;
}

test('redondanceDe et couvertureHebergeursDe réduisent les rapports des sondes', () => {
  const r = diag.redondanceDe({
    titles: [{ title: 'Dune', category: 'film récent', languages: { VF: { playableCatalogues: 2, catalogues: ['a', 'b'] } } }],
  });
  assert.deepEqual(r, [{ title: 'Dune', category: 'film récent', languages: { VF: 2 }, catalogues: { VF: ['a', 'b'] } }]);
  assert.equal(diag.redondanceDe(null), null);
  assert.equal(diag.couvertureHebergeursDe({}), null);
  assert.deepEqual(diag.couvertureHebergeursDe({ hosters: [{ name: 'voe.sx', links: 2, claimed: 1 }] }),
    [{ name: 'voe.sx', links: 2, claimed: 1, sniffed: 0, none: 0, failed: 0, challenged: 0, deleted: 0 }]);
});

test('une langue qui tombe à 1 catalogue alerte, avec les catalogues perdus', () => {
  const hist = [
    avecMesures('t0', { redundancy: [red('Dune', { VF: 3, VO: 2 }, { VF: ['a', 'b', 'c'], VO: ['a', 'b'] })] }),
    avecMesures('t1', { redundancy: [red('Dune', { VF: 3, VO: 1 }, { VF: ['a', 'b', 'c'], VO: ['a'] })] }),
  ];
  const e = evts(hist);
  assert.equal(e.length, 1);
  assert.equal(e[0].kind, 'redondance');
  assert.equal(e[0].alive, false);
  assert.equal(e[0].langue, 'VO');
  assert.deepEqual(e[0].perdus, ['b']);
  assert.match(e[0].action, /catalogue\(s\) perdu\(s\) : b/);
  const msg = diag.composeAlerte(e, hist[1]);
  assert.match(msg, /Dune VO \(redondance\)/);
});

test("pas d'alerte tant que la langue reste fragile ou redondante, retour signalé", () => {
  const f = (n) => avecMesures('t', { redundancy: [red('Dune', { VO: n })] });
  assert.equal(evts([f(1), f(0)]).length, 0);
  assert.equal(evts([f(3), f(2)]).length, 0);
  const retour = evts([f(1), f(2)]);
  assert.equal(retour.length, 1);
  assert.equal(retour[0].alive, true);
});

test('un ancien historique sans redondance ni couverture ne produit aucune fausse alerte', () => {
  const ancien = releve('t0');
  const nouveau = avecMesures('t1', {
    redundancy: [red('Dune', { VF: 0 })],
    hostercoverage: [cov('voe.sx', 0, { none: 3 })],
  });
  assert.deepEqual(diag.genresSuspendus(diag.reference([ancien, nouveau], 1), nouveau), []);
  assert.equal(evts([ancien, nouveau]).length, 0);
});

test('un relevé sans mesure entre deux relevés avec mesure ne perd pas la référence', () => {
  const avec = (n) => avecMesures('t', { redundancy: [red('Dune', { VF: n })] });
  const hist = [avec(3), releve('t1'), avec(0)];
  const e = evts(hist);
  assert.equal(e.length, 1);
  assert.equal(e[0].kind, 'redondance');
});

test("l'arrivée de la redondance ne suspend pas les hébergeurs", () => {
  const ancien = releve('t0');
  const nouveau = { ...releve('t1', { hosters: [h('uqload', false)] }), redundancy: [red('Dune', { VF: 0 })] };
  const e = evts([ancien, nouveau]);
  assert.deepEqual(e.map((x) => x.kind), ['hébergeur']);
});

test('un changement de forme de la redondance suspend ce genre seul', () => {
  const ancien = avecMesures('t0', { redundancy: [red('Dune', { VF: 3 })] });
  const nouveau = avecMesures('t1', { redundancy: [{ title: 'Dune', counts: { VF: 0 } }] });
  nouveau.hosters = [h('uqload', false)];
  assert.deepEqual(diag.genresSuspendus(diag.reference([ancien, nouveau], 1), nouveau), ['redundancy']);
  assert.deepEqual(evts([ancien, nouveau]).map((x) => x.kind), ['hébergeur']);
});

test('un titre ou une langue absents du relevé précédent sont ignorés', () => {
  const a = avecMesures('t0', { redundancy: [red('Dune', { VF: 3 })] });
  const b = avecMesures('t1', { redundancy: [red('Dune', { VF: 3, VO: 0 }), red('Autre', { VF: 0 })] });
  assert.equal(evts([a, b]).length, 0);
});

test("un hébergeur jusque-là lu qui ne l'est plus alerte, son retour aussi", () => {
  const lu = avecMesures('t0', { hostercoverage: [cov('voe.sx', 2), cov('vidara.so', 1)] });
  const perdu = avecMesures('t1', { hostercoverage: [cov('voe.sx', 0, { failed: 3 }), cov('vidara.so', 1)] });
  const e = evts([lu, perdu], [FICHIER_UQLOAD]);
  assert.equal(e.length, 1);
  assert.equal(e[0].kind, 'couverture');
  assert.equal(e[0].alive, false);
  assert.match(e[0].action, /extracteur revendiqué qui échoue/);
  assert.match(diag.composeAlerte(e, perdu), /voe\.sx \(couverture\)/);

  const retour = evts([perdu, lu]);
  assert.equal(retour[0].alive, true);
});

test('un hébergeur jamais lu ou absent du relevé précédent ne déclenche rien', () => {
  const a = avecMesures('t0', { hostercoverage: [cov('inconnu.io', 0, { none: 2 })] });
  const b = avecMesures('t1', { hostercoverage: [cov('inconnu.io', 0, { none: 4 }), cov('nouveau.tv', 0, { none: 1 })] });
  assert.equal(evts([a, b]).length, 0);
  assert.deepEqual(diag.hebergeursManquants(b.hostercoverage).map((x) => x.name), ['inconnu.io', 'nouveau.tv']);
});

test('un hébergeur lu par reniflage compte comme lu', () => {
  assert.equal(diag.estLu(cov('x.io', 0, { sniffed: 1 })), true);
  assert.equal(diag.estLu(cov('x.io', 0, { none: 1 })), false);
});

test("le message d'alerte résume la redondance et les hébergeurs manquants", () => {
  const a = avecMesures('t0', { redundancy: [red('Dune', { VF: 2 })], hostercoverage: [cov('x.io', 0, { none: 1 })] });
  const b = avecMesures('t1', { redundancy: [red('Dune', { VF: 1 })], hostercoverage: [cov('x.io', 0, { none: 1 })] });
  b.hosters = [h('uqload', false)];
  const msg = diag.composeAlerte(evts([a, b]), b);
  assert.match(msg, /Redondance : \*\*1\*\*/);
  assert.match(msg, /Hébergeurs servis non lus : \*\*1\*\*/);
});

test("le message d'alerte ne compte pas un hébergeur sous défi Cloudflare parmi les non lus", () => {
  const couv = [cov('x.io', 0, { none: 1 }), cov('defi.io', 0, { challenged: 3 })];
  const a = avecMesures('t0', { redundancy: [red('Dune', { VF: 2 })], hostercoverage: couv });
  const b = avecMesures('t1', { redundancy: [red('Dune', { VF: 1 })], hostercoverage: couv });
  b.hosters = [h('uqload', false)];
  assert.deepEqual(diag.hebergeursManquants(b.hostercoverage).map((x) => x.name), ['x.io']);
  const msg = diag.composeAlerte(evts([a, b]), b);
  assert.match(msg, /Hébergeurs servis non lus : \*\*1\*\*/);
  // Un défi mêlé à une vraie erreur reste compté.
  const mele = [cov('x.io', 0, { none: 1 }), cov('mele.io', 0, { challenged: 1, failed: 2 })];
  assert.equal(diag.hebergeursManquants(mele).length, 2);
});

// ── Les cinq états des hébergeurs ──────────────────────────────────────────

/** Un hébergeur tel que la sonde le rend, avec ses mesures de prise en charge. */
const hb = (name, alive, extra = {}) => ({ name, alive, playable: alive ? 1 : 0, resolved: 0, tested: 1, links: 1, supported: true, gated: false, ...extra });

test('etatHebergeur : vivant, tombé, en panne, protégé, non pris en charge', () => {
  const passe = [{ at: 't0', hosters: [hb('voe', true)] }];
  assert.equal(diag.etatHebergeur(hb('voe', true), passe), 'vivant');
  assert.equal(diag.etatHebergeur(hb('voe', false), passe), 'tombe', 'lisible avant, plus maintenant');
  assert.equal(diag.etatHebergeur(hb('voe', false), []), 'en_panne', 'jamais lisible dans l historique');
  assert.equal(diag.etatHebergeur(hb('voe', false, { supported: false }), passe), 'non_pris_en_charge');
  assert.equal(diag.etatHebergeur(hb('filemoon', false, { supported: false, gated: true }), passe), 'protege');
});

test('etatHebergeur : une entrée sans supported ni gated (ancienne sonde) garde l ancien classement', () => {
  const ancienne = { name: 'voe', alive: false, playable: 0, resolved: 0, tested: 1 };
  assert.equal(diag.etatHebergeur(ancienne, []), 'en_panne');
  assert.equal(diag.etatHebergeur(ancienne, [{ hosters: [{ name: 'voe', alive: true }] }]), 'tombe');
});

test('supprimeSeul : toutes les pages non jouables sont supprimées, défis compris', () => {
  assert.equal(diag.supprimeSeul(hb('playmogo', false, { deleted: 3, tested: 3 })), true);
  assert.equal(diag.supprimeSeul(hb('playmogo', false, { deleted: 2, challenged: 1, tested: 3 })), true);
  assert.equal(diag.supprimeSeul(hb('playmogo', false, { deleted: 2, tested: 3 })), false, 'une page sans réponse : pas seul');
  assert.equal(diag.supprimeSeul(hb('playmogo', true, { deleted: 3, tested: 3 })), false, 'vivant');
  assert.equal(diag.supprimeSeul(hb('playmogo', false, { tested: 3 })), false, 'relevé ancien, sans deleted');
});

test('etatHebergeur : toutes les pages supprimées, défis compris : supprime, ni tombé ni en panne', () => {
  const passe = [{ at: 't0', hosters: [hb('playmogo', true)] }];
  assert.equal(diag.etatHebergeur(hb('playmogo', false, { deleted: 2, challenged: 1, tested: 3 }), passe), 'supprime');
  assert.equal(diag.etatHebergeur(hb('playmogo', false, { deleted: 3, tested: 3 }), []), 'supprime', 'jamais lisible : pas en_panne');
  assert.equal(diag.etatHebergeur(hb('playmogo', false, { deleted: 2, tested: 3 }), passe), 'tombe', 'une erreur réelle reste une panne');
});

test('etatHebergeur : la prise en charge passe avant défi et fichier supprimé', () => {
  const passe = [{ at: 't0', hosters: [hb('sendvid', true)] }];
  assert.equal(diag.etatHebergeur(hb('sendvid', false, { supported: false, challenged: 1, tested: 1 }), passe), 'non_pris_en_charge');
  assert.equal(diag.etatHebergeur(hb('sendvid', false, { supported: false, deleted: 1, tested: 1 }), passe), 'non_pris_en_charge');
  assert.equal(diag.etatHebergeur(hb('voe', false, { challenged: 1, tested: 1 }), passe), 'protege', 'pris en charge : défi seul reste protégé');
});

test('un hébergeur dont toutes les pages sont supprimées ne bascule pas et ne déclenche pas « extracteur à vérifier »', () => {
  const avant = [{ at: 't0', hosters: [hb('playmogo', true)] }];
  const apres = { at: 't1', hosters: [hb('playmogo', false, { deleted: 2, challenged: 1, tested: 3, links: 3 })] };
  assert.deepEqual(diag.evenementsDe([...avant, apres], 1, []), [], 'aucune bascule');
  const action = diag.diagnostique({ kind: 'hébergeur', name: 'playmogo', alive: false, etat: 'supprime' }, apres, []);
  assert.equal(action, diag.MSG_SUPPRIME);
  assert.doesNotMatch(action, /extracteur à vérifier/);
});

test('un hébergeur protégé se range hors du rouge, même après avoir été lisible', () => {
  const avant = [{ at: 't0', hosters: [hb('filemoon', true)] }];
  const apres = { at: 't1', hosters: [hb('filemoon', false, { supported: false, gated: true, links: 4 })] };
  const e = diag.evenementsDe([...avant, apres], 1, []);
  assert.equal(e.length, 1);
  assert.equal(e[0].etat, 'protege');
  assert.match(e[0].action, /contrôle d'accès documenté/);
  const message = diag.composeAlerte(e, apres);
  assert.match(message, /🔒 \*\*Protégé\*\*/);
  assert.doesNotMatch(message, /Tombé/, 'pas de rouge pour un refus volontaire');
});

test('un hébergeur tombé alerte sous « Tombé », avec son diagnostic d extracteur', () => {
  const avant = [{ at: 't0', hosters: [hb('voe', true)] }];
  const apres = { at: 't1', hosters: [hb('voe', false)] };
  const e = diag.evenementsDe([...avant, apres], 1, [FICHIER_UQLOAD]);
  assert.equal(e[0].etat, 'tombe');
  assert.match(e[0].action, /extracteur à vérifier/);
  assert.match(diag.composeAlerte(e, apres), /🔴 \*\*Tombé\*\*/);
});

test('un hébergeur non pris en charge ou en panne ne bascule jamais sans être passé par vivant', () => {
  const a = { at: 't0', hosters: [hb('sendvid', false, { supported: false, links: 9 }), hb('vidoza', false)] };
  const b = { at: 't1', hosters: [hb('sendvid', false, { supported: false, links: 12 }), hb('vidoza', false)] };
  assert.equal(evts([a, b]).length, 0);
});

test('classeHebergeurs : tombé et en panne d abord, protégés et non pris en charge repliés par liens servis', () => {
  const hist = [
    { at: 't0', hosters: [hb('uqload', true), hb('voe', true), hb('vidoza', true)] },
    {
      at: 't1',
      hosters: [
        hb('uqload', false),
        hb('voe', true),
        hb('vidhide', false),
        hb('sendvid', false, { supported: false, links: 3 }),
        hb('filemoon', false, { supported: false, gated: true, links: 12 }),
        hb('netu', false, { supported: false, links: 40 }),
      ],
    },
  ];
  const c = diag.classeHebergeurs(hist, 1);
  assert.deepEqual(c.tombe.map((x) => x.name), ['uqload']);
  assert.deepEqual(c.en_panne.map((x) => x.name), ['vidhide']);
  assert.deepEqual(c.vivant.map((x) => x.name), ['voe']);
  assert.deepEqual(c.replies.map((x) => x.name), ['netu', 'filemoon', 'sendvid'], 'par liens servis, décroissants');
  assert.deepEqual(c.replies.map((x) => x.etat), ['non_pris_en_charge', 'protege', 'non_pris_en_charge']);
  assert.equal(diag.classeHebergeurs([], 0), null);
});

test('composeAlerte : le total des hébergeurs ne compte que ceux pris en charge', () => {
  const avant = [{ at: 't0', hosters: [hb('voe', true)] }];
  const apres = {
    at: 't1',
    hosters: [hb('voe', false), hb('sendvid', false, { supported: false }), hb('filemoon', false, { supported: false, gated: true })],
  };
  const message = diag.composeAlerte(diag.evenementsDe([...avant, apres], 1, [FICHIER_UQLOAD]), apres) ?? '';
  assert.match(message, /Hébergeurs vivants : \*\*0\/1\*\* \(pris en charge\)/, 'sendvid et filemoon ne comptent pas');
});

// ── Notification : seulement les chutes confirmées ─────────────────────────

test('une chute ne notifie qu au relevé suivant, et seulement si elle dure', () => {
  const ok = releve('t0', { providers: [p('fstream', true), p('autre', true)] });
  const tombe = releve('t1', { providers: [p('fstream', false), p('autre', true)] });
  const dure = releve('t2', { providers: [p('fstream', false), p('autre', true)] });
  const encore = releve('t3', { providers: [p('fstream', false), p('autre', true)] });
  const hist = [ok, tombe, dure, encore];
  assert.deepEqual(diag.chutesConfirmees(hist, 1), [], 'pas de message au premier relevé en panne');
  const c = diag.chutesConfirmees(hist, 2);
  assert.deepEqual(c.map((e) => e.name), ['fstream']);
  assert.match(diag.composeAlerte(c, dure), /🔴 \*\*Tombé\*\*/);
  assert.deepEqual(diag.chutesConfirmees(hist, 3), [], 'une panne qui dure ne renotifie pas');
});

test('une chute isolée suivie d un retour ne notifie rien, le retour non plus', () => {
  const hist = [
    releve('t0', { providers: [p('fstream', true)] }),
    releve('t1', { providers: [p('fstream', false)] }),
    releve('t2', { providers: [p('fstream', true)] }),
  ];
  assert.deepEqual(diag.chutesConfirmees(hist, 1), []);
  assert.deepEqual(diag.chutesConfirmees(hist, 2), []);
});

test('tout au vert sans bascule : aucune notification', () => {
  const hist = [releve('t0'), releve('t1'), releve('t2')];
  assert.deepEqual(diag.chutesConfirmees(hist, 2), []);
});

test('une redondance perdue à cause d un catalogue retiré du code ne notifie pas', () => {
  const r = (at, n, cats, providers) => {
    const s = avecMesures(at, { redundancy: [red('Dune', { VF: n }, { VF: cats })] });
    s.providers = providers;
    return s;
  };
  const avec = [p('ancien', true), p('reste', true)];
  const sans = [p('reste', true)];
  const hist = [
    r('t0', 2, ['ancien', 'reste'], avec),
    r('t1', 1, ['reste'], sans),
    r('t2', 1, ['reste'], sans),
  ];
  assert.equal(diag.catalogueRetire(diag.evenementsDe(hist, 1)[0], hist[1]), true);
  assert.deepEqual(diag.chutesConfirmees(hist, 2), []);

  // Le même titre qui perd un catalogue toujours présent mais muet, lui, notifie.
  const panne = [
    r('t0', 2, ['a', 'reste'], [p('a', true), p('reste', true)]),
    r('t1', 1, ['reste'], [p('a', true), p('reste', true)]),
    r('t2', 1, ['reste'], [p('a', true), p('reste', true)]),
  ];
  assert.deepEqual(diag.chutesConfirmees(panne, 2).map((e) => e.kind), ['redondance']);
});

// ── Hébergeur en panne chez lui (pages en 5xx) ─────────────────────────────

test("un hébergeur dont toutes les pages répondent 5xx : panne chez lui, pas d'extracteur à vérifier", () => {
  const vivant = { ...h('vidzy', true), pageDown: 0 };
  const panne = { ...h('vidzy', false), playable: 0, resolved: 0, tested: 3, pageDown: 3 };
  const hist = [
    { ...releve('t0', { hosters: [vivant] }), hostercoverage: [cov('vidzy.org', 3)] },
    { ...releve('t1', { hosters: [panne] }), hostercoverage: [cov('vidzy.org', 0, { failed: 3 })] },
  ];
  const e = evts(hist, [FICHIER_UQLOAD]);
  const heb = e.find((x) => x.kind === 'hébergeur');
  const couv = e.find((x) => x.kind === 'couverture');
  assert.match(heb.action, /serveur de l'hébergeur en panne/);
  assert.match(couv.action, /serveur de l'hébergeur en panne/);
  assert.doesNotMatch(heb.action, /extracteur à vérifier/);
});

test("une seule page en 5xx, ou un relevé ancien sans pageDown : l'extracteur reste à vérifier", () => {
  assert.equal(diag.hebergeurEnPanneChezLui({ resolved: 0, tested: 3, pageDown: 1 }), false);
  assert.equal(diag.hebergeurEnPanneChezLui({ resolved: 0, tested: 3 }), false);
  assert.equal(diag.hebergeurEnPanneChezLui({ resolved: 1, tested: 3, pageDown: 3 }), false);
  assert.equal(diag.hebergeurEnPanneChezLui({ resolved: 0, tested: 3, pageDown: 3 }), true);
});

// ── Fausses bascules du 10/12/2026 ─────────────────────────────────────────

const NOMS = ['dood', 'uqload', 'voe'];
const tous = (alive, extra) => NOMS.map((n) => hb(n, alive, extra));
const sequence = (milieu) => [
  { at: 't0', hosters: tous(true), providers: [] },
  { at: 't1', hosters: milieu, providers: [] },
  { at: 't2', hosters: tous(true), providers: [] },
];

for (const [cas, milieu] of [
  ['absent du relevé', []],
  ['sans aucun lien servi ni testé', tous(false, { links: 0, tested: 0, supported: false })],
  ['aux liens non revendiqués (non_pris_en_charge)', tous(false, { supported: false })],
]) {
  test(`vivant, ${cas}, vivant : aucune bascule ni notification`, () => {
    const hist = sequence(milieu);
    for (const connus of [CONNUS, undefined]) {
      assert.deepEqual(diag.evenements(hist, [], connus), []);
      assert.deepEqual(diag.chutesConfirmees(hist, 2, [], connus), []);
    }
  });
}

test('un hébergeur qui a un extracteur reste supported, jamais non_pris_en_charge', () => {
  const hist = sequence(tous(false, { supported: false }));
  const c = diag.classeHebergeurs(hist, 1, CONNUS);
  assert.deepEqual(c.replies, []);
  assert.deepEqual(c.tombe.map((x) => [x.name, x.supported]), NOMS.map((n) => [n, true]));
});

test('un nom de UNSUPPORTED_HOSTERS ou protégé n est pas requalifié par un extracteur', () => {
  const connus = { extracteurs: new Set(['netu', 'filemoon']), nonPris: new Set(['netu']) };
  assert.equal(diag.priseEnCharge(hb('netu', false, { supported: false }), connus), false);
  assert.equal(diag.priseEnCharge(hb('filemoon', false, { supported: false, gated: true }), connus), false);
});

test('un nom de la liste qui revit bascule, avec sa piste', () => {
  const hist = [
    { at: 't0', hosters: [hb('netu', false, { supported: false })] },
    { at: 't1', hosters: [hb('netu', true, { supported: false })] },
  ];
  const e = diag.evenements(hist, [], CONNUS);
  assert.equal(e.length, 1);
  assert.match(e[0].action, /retirer « netu » de UNSUPPORTED_HOSTERS/);
});

test('une vraie chute d un hébergeur pris en charge se confirme toujours au relevé suivant', () => {
  const hist = [
    { at: 't0', hosters: [hb('voe', true)] },
    { at: 't1', hosters: [hb('voe', false)] },
    { at: 't2', hosters: [hb('voe', false)] },
  ];
  assert.deepEqual(diag.chutesConfirmees(hist, 2, [], CONNUS).map((e) => e.name), ['voe']);
});

// ── Lecture des sources Kotlin ─────────────────────────────────────────────

test('les sources du dépôt : dood, uqload et voe ont un extracteur et ne sont pas dans la liste', () => {
  const racine = path.resolve(__dirname, '..', '..');
  const base = 'app/src/commonMain/kotlin/fr/moovie/tv';
  const fichiers = [
    `${base}/core/sources/usecase/HosterSupport.kt`,
    `${base}/data/sources/DoodStreamExtractor.kt`,
    `${base}/data/sources/UqloadExtractor.kt`,
    `${base}/data/sources/VoeExtractor.kt`,
  ];
  const connus = connaissancesHebergeurs(racine, fichiers);
  for (const nom of NOMS) {
    assert.ok(connus.extracteurs.has(nom), nom);
    assert.ok(!connus.nonPris.has(nom), nom);
    assert.equal(diag.priseEnCharge(hb(nom, false, { supported: false }), connus), true);
  }
  assert.ok(connus.nonPris.has('netu'));
  assert.ok(connus.nonPris.has('video'), 'la liste est lue jusqu au bout, parenthèses des commentaires comprises');
});

// ── Défi Cloudflare (contrôle d'accès) : protégé, jamais tombé ─────────────

/** Un hébergeur dont toutes les pages testées répondent un défi Cloudflare. */
const defi = (name, n = 3) => ({ name, alive: false, playable: 0, resolved: 0, tested: n, links: n, supported: true, gated: false, challenged: n });

test('tout défi Cloudflare : hébergeur protégé, ni bascule ni alerte', () => {
  const hist = [
    releve('t0', { hosters: [hb('playmogo', true)] }),
    releve('t1', { hosters: [defi('playmogo')] }),
    releve('t2', { hosters: [defi('playmogo')] }),
  ];
  assert.deepEqual(evts(hist).filter((e) => e.kind === 'hébergeur'), []);
  assert.equal(diag.composeAlerte(evts(hist), hist[2]), null, 'aucun message Discord');
  const c = diag.classeHebergeurs(hist, 2);
  assert.deepEqual(c.replies.map((x) => [x.name, x.etat]), [['playmogo', 'protege']]);
  assert.deepEqual(c.tombe, []);
  assert.deepEqual(c.en_panne, []);
});

test("défi mêlé à une vraie erreur : seule la vraie panne alerte, le défi est nommé à part", () => {
  const mixte = { ...hb('vidzy', false), tested: 3, links: 3, challenged: 2 };
  const hist = [
    releve('t0', { hosters: [hb('playmogo', true), hb('vidzy', true)] }),
    releve('t1', { hosters: [defi('playmogo'), mixte] }),
  ];
  const e = evts(hist).filter((x) => x.kind === 'hébergeur');
  assert.deepEqual(e.map((x) => x.name), ['vidzy']);
  assert.match(e[0].action, /2 page\(s\) sous défi Cloudflare, non comptées/);
  const message = diag.composeAlerte(evts(hist), hist[1]);
  assert.match(message, /vidzy/);
  assert.doesNotMatch(message, /playmogo/);
});

test("couverture : un défi seul ne bascule pas, un échec réel mêlé à un défi bascule", () => {
  const hist = [
    { ...releve('t0'), hostercoverage: [cov('playmogo.com', 3), cov('vidzy.org', 3)] },
    { ...releve('t1'), hostercoverage: [
      cov('playmogo.com', 0, { challenged: 3 }),
      cov('vidzy.org', 0, { failed: 1, challenged: 2 }),
    ] },
  ];
  const c = evts(hist).filter((x) => x.kind === 'couverture');
  assert.deepEqual(c.map((x) => x.name), ['vidzy.org']);
  assert.equal(c[0].echecs, 1);
});

test("couverture : des liens sans extracteur mêlés à des défis restent comptés non lus et basculent", () => {
  const mixte = cov('mixte.io', 0, { none: 1, challenged: 2 });
  assert.equal(diag.defiSeulCouverture(mixte), false);
  assert.deepEqual(diag.hebergeursManquants([mixte]).map((x) => x.name), ['mixte.io']);
  const hist = [
    { ...releve('t0'), hostercoverage: [cov('mixte.io', 3)] },
    { ...releve('t1'), hostercoverage: [mixte] },
  ];
  const c = evts(hist).filter((x) => x.kind === 'couverture');
  assert.deepEqual(c.map((x) => x.name), ['mixte.io']);
  assert.equal(c[0].alive, false);
  assert.equal(c[0].sansExtracteur, 1);
});

test('après un défi, une vraie panne se voit quand même (la référence remonte à la dernière lecture)', () => {
  const hist = [
    releve('t0', { hosters: [hb('playmogo', true)] }),
    releve('t1', { hosters: [defi('playmogo')] }),
    releve('t2', { hosters: [hb('playmogo', false)] }),
  ];
  const e = evts(hist).filter((x) => x.kind === 'hébergeur' && x.alive === false);
  assert.equal(e.length, 1);
  assert.equal(e[0].name, 'playmogo');
  assert.equal(e[0].etat, 'tombe');
});

test("un défi ne suspend ni les hébergeurs ni la couverture : le champ challenged n'est pas une forme", () => {
  const sans = [{ name: 'voe', alive: false, playable: 0, resolved: 0, tested: 1 }];
  const avec = [{ ...sans[0], challenged: 0 }];
  assert.equal(diag.signatureDe(sans), diag.signatureDe(avec));
  const avant = { at: 't0', hosters: [hb('voe', true)], hostercoverage: [cov('voe.sx', 3)] };
  const apres = { at: 't1', hosters: [defi('voe')], hostercoverage: [cov('voe.sx', 0, { challenged: 3 })] };
  assert.deepEqual(diag.genresSuspendus(avant, apres), []);
});

test("relevé ancien sans challenged : une panne reste une panne, un échec de couverture reste un échec", () => {
  assert.equal(diag.defiSeul(h('voe', false)), false);
  assert.equal(diag.defiSeulCouverture(cov('voe.sx', 0, { failed: 3 })), false);
  const hist = [releve('t0', { hosters: [h('voe', true)] }), releve('t1', { hosters: [h('voe', false)] })];
  const e = evts(hist).filter((x) => x.kind === 'hébergeur');
  assert.equal(e.length, 1);
  assert.equal(e[0].alive, false);
  assert.equal(e[0].etat, 'tombe');
});

test('un défi seul se nomme « protégé » dans le diagnostic, sans piste de release', () => {
  const instantane = { hosters: [defi('playmogo')] };
  const action = diag.diagnostique({ kind: 'hébergeur', name: 'playmogo', alive: false, etat: 'protege' }, instantane, []);
  assert.equal(action, "défi Cloudflare (contrôle d'accès) : protégé, rien à corriger, pas de release");
  assert.equal(action, diag.MSG_DEFI);
});

test('listeNonPrisEnCharge ignore les noms cités en commentaire ; liste introuvable : vide', () => {
  const source = `val UNSUPPORTED_HOSTERS: Set<String> = setOf(
    // retiré (voir "voe")
    "Netu",
)`;
  assert.deepEqual(listeNonPrisEnCharge(source), ['netu']);
  assert.deepEqual(listeNonPrisEnCharge(''), []);
});

// ── Cause probable d'un catalogue dont l'accueil répond ─────────────────────

/** Un catalogue qui tombe alors que son accueil répond, avec son résumé d'échecs. */
function catalogueTombeAvec(echecs) {
  return [
    releve('2026-11-01T00:00:00Z', { domains: [d('fstream', 'https://fs26.lol', 'ok')] }),
    releve('2026-11-01T06:00:00Z', {
      providers: [{ ...p('fstream', false), echecs }],
      domains: [d('fstream', 'https://fs26.lol', 'ok')],
    }),
  ];
}

const actionCatalogue = (hist) => evts(hist, [FICHIER_FSTREAM]).find((x) => x.kind === 'catalogue').action;

test('catalogue tombé, accueil ok, majorité de 429 : limitation passagère, pas de release', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'api.fstream.test': { 429: 9, 403: 1 } }));
  assert.ok(action.includes('le site répond'));
  assert.ok(action.includes('limitation de débit du site, passager, pas de release'));
  assert.ok(action.includes('HTTP 429 : 9 échec(s) sur 10, surtout api.fstream.test'));
  assert.ok(!action.includes('le code du provider est à corriger'));
});

test('catalogue tombé, accueil ok, défi Cloudflare en majorité : contrôle d\'accès, pas de contournement', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { defi: 5, 403: 1, '5xx': 1 } }));
  assert.ok(action.includes("contrôle d'accès, protégé, pas de contournement, pas de release"));
  assert.ok(!action.includes('le code du provider est à corriger'));
});

test('catalogue tombé, accueil ok, 5xx en majorité : panne côté site', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { '5xx': 4, reseau: 1, 404: 1 } }));
  assert.ok(action.includes('panne côté site'));
  assert.ok(action.includes('HTTP 5xx : 4 échec(s) sur 6'));
  assert.ok(action.includes('rien à corriger dans le code, pas de release'));
  assert.ok(!action.includes('le code du provider est à corriger'));
});

test('catalogue tombé, accueil ok, échecs réseau en majorité : cause non établie, jamais « panne côté site » ni « pas de release »', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { reseau: 4, '5xx': 1 } }));
  assert.ok(action.includes('pas de réponse (réseau ou DNS), cause non établie'));
  assert.ok(action.includes('sans réponse (réseau ou DNS) : 4 échec(s) sur 5, surtout fs.test'));
  assert.ok(action.includes('à vérifier'));
  assert.ok(action.includes(FICHIER_FSTREAM));
  assert.ok(!action.includes('panne côté site'));
  assert.ok(!action.includes('pas de release'));
  assert.ok(!action.includes('rien à corriger'));
});

test('catalogue tombé, accueil ok, 404 seuls : codes cités, code du provider à vérifier, jamais « panne côté site » ni « pas de release »', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { 404: 4 } }));
  assert.ok(action.includes('HTTP 404 : 4, sur 4 échec(s), surtout fs.test'));
  assert.ok(action.includes('code du provider à vérifier'));
  assert.ok(action.includes(FICHIER_FSTREAM));
  assert.ok(action.includes("→ release de l'app"));
  assert.ok(!action.includes('panne côté site'));
  assert.ok(!action.includes('pas de release'));
  assert.ok(!action.includes('protégé'));
  assert.ok(!action.includes('le code du provider est à corriger'));
});

test('catalogue tombé, accueil ok, 403 sans défi en majorité : pas de « contrôle d\'accès », codes cités', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { 403: 5, 404: 1 } }));
  assert.ok(action.includes('HTTP 403 : 5, HTTP 404 : 1, sur 6 échec(s)'));
  assert.ok(action.includes('code du provider à vérifier'));
  assert.ok(action.includes("→ release de l'app"));
  assert.ok(!action.includes("contrôle d'accès"));
  assert.ok(!action.includes('protégé'));
  assert.ok(!action.includes('pas de release'));
  assert.ok(!action.includes('panne côté site'));
});

test('un défi mêlé à des 403 : seul le défi est nommé protégé, les 403 restent neutres', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { defi: 4, 403: 1 } }));
  assert.ok(action.includes("contrôle d'accès, protégé, pas de contournement, pas de release"));
  assert.ok(action.includes('défi Cloudflare : 4 échec(s) sur 5'));
});

test('catalogue tombé, accueil ok, tout en 200 : le message d\'origine est gardé', () => {
  const action = actionCatalogue(catalogueTombeAvec({}));
  assert.ok(action.includes('le code du provider est à corriger'));
  assert.ok(action.includes(FICHIER_FSTREAM));
  assert.ok(action.includes("→ release de l'app"));
});

test('catalogue tombé, accueil ok, relevé ancien sans le champ echecs : message d\'origine', () => {
  const hist = [
    releve('2026-11-01T00:00:00Z', { domains: [d('fstream', 'https://fs26.lol', 'ok')] }),
    releve('2026-11-01T06:00:00Z', {
      providers: [p('fstream', false)],
      domains: [d('fstream', 'https://fs26.lol', 'ok')],
    }),
  ];
  const action = actionCatalogue(hist);
  assert.ok(action.includes('le code du provider est à corriger'));
});

test('catalogue tombé, accueil ok, echecs: null (non mesuré) : message d\'origine, comme un relevé ancien', () => {
  const action = actionCatalogue(catalogueTombeAvec(null));
  assert.ok(action.includes('le code du provider est à corriger'));
  assert.ok(action.includes(FICHIER_FSTREAM));
  assert.ok(action.includes("→ release de l'app"));
});

test('echecs: null ne suspend pas la comparaison des catalogues', () => {
  const hist = [
    releve('2026-11-01T00:00:00Z', { providers: [{ ...p('fstream', true), echecs: { 'fs.test': { 429: 1 } } }] }),
    releve('2026-11-01T06:00:00Z', { providers: [{ ...p('fstream', false), echecs: null }] }),
  ];
  assert.ok(evts(hist).some((x) => x.kind === 'catalogue' && x.alive === false));
});

test('causes mêlées sans majorité : on le dit, sans accuser le code', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { 429: 2, 404: 2 } }));
  assert.ok(action.includes('échecs de causes mêlées, aucune dominante'));
  assert.ok(action.includes('HTTP 429 : 2'));
  assert.ok(action.includes('à lire sur le site avant toute release'));
  assert.ok(!action.includes('le code du provider est à corriger'));
});

test('un statut inconnu (autre 4xx) ne désigne aucune cause : pas de majorité, causes mêlées', () => {
  const action = actionCatalogue(catalogueTombeAvec({ 'fs.test': { autre: 3, 429: 1 } }));
  assert.ok(action.includes('échecs de causes mêlées'));
  assert.ok(action.includes('autres : 3'));
});

test('le champ echecs est optionnel : son apparition ne suspend pas la comparaison des catalogues', () => {
  const hist = [
    releve('2026-11-01T00:00:00Z', { providers: [p('fstream', true)] }),
    releve('2026-11-01T06:00:00Z', { providers: [{ ...p('fstream', false), echecs: { 'fs.test': { 429: 1 } } }] }),
  ];
  assert.ok(evts(hist).some((x) => x.kind === 'catalogue' && x.alive === false));
});

// ── Fichier supprimé chez l'hébergeur : lien mort, jamais une panne ─────────

test('couverture : le champ deleted est lu, et vaut 0 dans un relevé ancien qui ne le porte pas', () => {
  const nouveau = diag.couvertureHebergeursDe({ hosters: [{ name: 'playmogo.com', links: 3, deleted: 3 }] });
  assert.equal(nouveau[0].deleted, 3);
  const ancien = diag.couvertureHebergeursDe({ hosters: [{ name: 'voe.sx', links: 2, failed: 1 }] });
  assert.equal(ancien[0].deleted, 0);
});

test('tous les liens non lus sont des fichiers supprimés : ni bascule, ni hébergeur non lu', () => {
  const mort = cov('playmogo.com', 0, { deleted: 3 });
  assert.equal(diag.supprimeSeulCouverture(mort), true);
  assert.deepEqual(diag.hebergeursManquants([mort]), []);
  const hist = [
    { ...releve('t0'), hostercoverage: [cov('playmogo.com', 3)] },
    { ...releve('t1'), hostercoverage: [mort] },
  ];
  assert.deepEqual(evts(hist).filter((x) => x.kind === 'couverture'), []);
});

test('fichiers supprimés mêlés à des défis : toujours sans bascule ni comptage', () => {
  const mort = cov('mixte.io', 0, { deleted: 2, challenged: 1 });
  assert.equal(diag.supprimeSeulCouverture(mort), true);
  assert.deepEqual(diag.hebergeursManquants([mort]), []);
});

test('fichiers supprimés mêlés à une vraie erreur : seule l erreur compte et bascule', () => {
  const mixte = cov('mixte.io', 0, { deleted: 2, failed: 1 });
  assert.equal(diag.supprimeSeulCouverture(mixte), false);
  assert.deepEqual(diag.hebergeursManquants([mixte]).map((x) => x.name), ['mixte.io']);
  const hist = [
    { ...releve('t0'), hostercoverage: [cov('mixte.io', 3)] },
    { ...releve('t1'), hostercoverage: [mixte] },
  ];
  const c = evts(hist).filter((x) => x.kind === 'couverture');
  assert.deepEqual(c.map((x) => x.name), ['mixte.io']);
  assert.equal(c[0].echecs, 1, 'seuls les failed sont comptés');
});

test('fichiers supprimés mêlés à un lien sans extracteur : restent comptés non lus', () => {
  const mixte = cov('mixte.io', 0, { deleted: 2, none: 1 });
  assert.equal(diag.supprimeSeulCouverture(mixte), false);
  assert.deepEqual(diag.hebergeursManquants([mixte]).map((x) => x.name), ['mixte.io']);
});

test('après une suppression, le retour de l hébergeur ne bascule pas, et une vraie panne reste visible', () => {
  const hist = [
    { ...releve('t0'), hostercoverage: [cov('playmogo.com', 3)] },
    { ...releve('t1'), hostercoverage: [cov('playmogo.com', 0, { deleted: 3 })] },
    { ...releve('t2'), hostercoverage: [cov('playmogo.com', 3)] },
  ];
  assert.deepEqual(evts(hist).filter((x) => x.kind === 'couverture'), [], 'la référence remonte à la dernière lecture');
});

test("message : un fichier supprimé est nommé, sans release, et n'est pas compté parmi les non lus", () => {
  const avant = [cov('mort.io', 3), cov('x.io', 3)];
  const apres = [cov('mort.io', 0, { deleted: 3 }), cov('x.io', 0, { failed: 1 })];
  const hist = [
    { ...releve('t0'), hostercoverage: avant },
    { ...releve('t1'), hostercoverage: apres },
  ];
  const msg = diag.composeAlerte(evts(hist), hist[1]);
  assert.match(msg, /Hébergeurs servis non lus : \*\*1\*\*/);
  assert.match(msg, /Fichiers supprimés chez l'hébergeur \(mort\.io\) : liens morts côté catalogue, rien à corriger, pas de release/);
  assert.doesNotMatch(msg, /mort\.io[^\n]*extracteur à vérifier/);
});

test('sans fichier supprimé, le message ne dit rien de tel', () => {
  const hist = [
    { ...releve('t0'), hostercoverage: [cov('x.io', 3)] },
    { ...releve('t1'), hostercoverage: [cov('x.io', 0, { failed: 1 })] },
  ];
  assert.doesNotMatch(diag.composeAlerte(evts(hist), hist[1]), /Fichiers supprimés/);
});

test('relevé ancien sans deleted : la couverture se compare comme avant', () => {
  assert.equal(diag.supprimeSeulCouverture(cov('x.io', 0, { failed: 3 })), false);
  const hist = [
    { ...releve('t0'), hostercoverage: [cov('x.io', 3)] },
    { ...releve('t1'), hostercoverage: [cov('x.io', 0, { failed: 3 })] },
  ];
  const c = evts(hist).filter((x) => x.kind === 'couverture');
  assert.deepEqual(c.map((x) => x.name), ['x.io']);
  assert.equal(c[0].echecs, 3);
});
