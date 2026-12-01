'use strict';

// Tests hors réseau de la comparaison et du diagnostic : des relevés fabriqués
// à la main, aucune sonde, aucun disque, aucun webhook.
//   node --test tools/dashboard/

const { test } = require('node:test');
const assert = require('node:assert/strict');
const diag = require('./diagnose.js');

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
    { kind: 'catalogue', name: 'wiflix', alive: false },
    releve('t', { domains: [d('wiflix', 'https://apis.wavewatch.cc', 'challenge')] }),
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

test("hébergeur de retour : la piste UNSUPPORTED_HOSTERS, les autres retours restent nus", () => {
  const retour = diag.diagnostique({ kind: 'hébergeur', name: 'voe', alive: true }, releve('t'), []);
  assert.ok(retour.includes('retirer « voe » de UNSUPPORTED_HOSTERS'));
  assert.equal(diag.diagnostique({ kind: 'catalogue', name: 'fstream', alive: true }, releve('t'), []), '');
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
    [{ name: 'voe.sx', links: 2, claimed: 1, sniffed: 0, none: 0, failed: 0 }]);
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
  assert.match(msg, /Hébergeurs Movix non lus : \*\*1\*\*/);
});
