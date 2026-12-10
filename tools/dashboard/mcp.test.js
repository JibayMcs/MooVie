'use strict';

// L'endpoint MCP, hors réseau : le protocole, la validation des paramètres des
// cinq outils, puis la couche HTTP (porte Cloudflare Access, /healthz ouvert,
// type de contenu exigé). Les sondes sont remplacées par un faux : aucune
// sonde n'est lancée.

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { traiteMcp } = require('./mcp.js');
const { creeOutils } = require('./mcp-outils.js');
const { creeServeur } = require('./server.js');
const { creeControleAcces } = require('./lib/cfaccess.js');
const { valide, enJsonSchema, entier, texte, objet, requis, liste, url, optionnel } = require('./lib/parametres.js');

const INFO = { name: 'moovie-sources', version: 'test' };

/** Faux sondes : enregistre les appels, rend des réponses fixes. */
function fauxSondes(surcharge = {}) {
  const appels = [];
  return {
    appels,
    resume: () => ({ running: false, lastReading: null, alerts: [] }),
    historiqueResume: (limite) => ({ limite, releves: [] }),
    releve: async () => ({ snapshot: { at: 'x' }, events: [] }),
    trace: async (p) => {
      appels.push(['trace', p]);
      return { exitCode: 0, output: 'TRACE OK' };
    },
    verifieUrls: async (urls) => {
      appels.push(['urls', urls]);
      return { exitCode: 0, output: 'URLS OK' };
    },
    litHistorique: () => [],
    evenements: () => [],
    estOccupe: () => false,
    ...surcharge,
  };
}

async function rpc(sondes, message) {
  return traiteMcp(message, { outils: creeOutils(sondes), info: INFO });
}

async function appel(sondes, name, args) {
  return rpc(sondes, { jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: args } });
}

test('initialize : répond avec la révision demandée si elle est connue, sinon la plus récente', async () => {
  const sondes = fauxSondes();
  const a = await rpc(sondes, { jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-03-26' } });
  assert.equal(a.result.protocolVersion, '2025-03-26');
  assert.deepEqual(a.result.capabilities, { tools: { listChanged: false } });
  assert.equal(a.result.serverInfo.name, 'moovie-sources');

  const b = await rpc(sondes, { jsonrpc: '2.0', id: 2, method: 'initialize', params: { protocolVersion: '1999-01-01' } });
  assert.equal(b.result.protocolVersion, '2025-06-18');
});

test('une notification ne reçoit aucune réponse', async () => {
  const sondes = fauxSondes();
  assert.equal(await rpc(sondes, { jsonrpc: '2.0', method: 'notifications/initialized' }), null);
});

test('ping répond un objet vide', async () => {
  const r = await rpc(fauxSondes(), { jsonrpc: '2.0', id: 'p', method: 'ping' });
  assert.deepEqual(r, { jsonrpc: '2.0', id: 'p', result: {} });
});

test('tools/list annonce exactement les cinq outils, avec un schéma d\'entrée strict', async () => {
  const r = await rpc(fauxSondes(), { jsonrpc: '2.0', id: 1, method: 'tools/list' });
  const noms = r.result.tools.map((t) => t.name).sort();
  assert.deepEqual(noms, ['check_hoster_urls', 'run_reading', 'sources_history', 'sources_status', 'trace_title']);
  for (const t of r.result.tools) {
    assert.equal(t.inputSchema.type, 'object');
    assert.equal(t.inputSchema.additionalProperties, false, `${t.name} doit refuser les propriétés inconnues`);
    assert.ok(t.description.length > 20);
  }
  const trace = r.result.tools.find((t) => t.name === 'trace_title');
  assert.deepEqual(trace.inputSchema.required, ['tmdb', 'titre']);
  assert.equal(trace.inputSchema.properties.tmdb.type, 'integer');
});

test('méthode inconnue : erreur JSON-RPC -32601', async () => {
  const r = await rpc(fauxSondes(), { jsonrpc: '2.0', id: 3, method: 'resources/list' });
  assert.equal(r.error.code, -32601);
  assert.equal(r.id, 3);
});

test('message qui n\'est pas du JSON-RPC 2.0 : erreur -32600', async () => {
  const r = await rpc(fauxSondes(), { id: 4, method: 'ping' });
  assert.equal(r.error.code, -32600);
});

test('JSON qui n\'est pas un objet (chaîne, nombre, null, booléen) : -32600, jamais une exception', async () => {
  for (const v of ['hello', 42, null, true]) {
    const r = await rpc(fauxSondes(), v);
    assert.equal(r.error.code, -32600, `${JSON.stringify(v)} doit être refusé`);
  }
});

test('un lot : une réponse par requête, pas pour les notifications', async () => {
  const r = await rpc(fauxSondes(), [
    { jsonrpc: '2.0', id: 1, method: 'ping' },
    { jsonrpc: '2.0', method: 'notifications/initialized' },
  ]);
  assert.equal(r.length, 1);
  assert.equal(r[0].id, 1);
});

test('tools/call sur un outil inconnu : -32602', async () => {
  const r = await appel(fauxSondes(), 'supprime_tout', {});
  assert.equal(r.error.code, -32602);
});

test('sources_status rend le résultat en texte JSON', async () => {
  const r = await appel(fauxSondes(), 'sources_status', {});
  assert.equal(r.result.isError, undefined);
  const donnees = JSON.parse(r.result.content[0].text);
  assert.equal(donnees.running, false);
  assert.deepEqual(donnees.alerts, []);
});

test('sources_status refuse un argument qu\'il n\'attend pas', async () => {
  const r = await appel(fauxSondes(), 'sources_status', { force: true });
  assert.equal(r.error.code, -32602);
  assert.match(r.error.message, /propriété inconnue/);
});

test('sources_history : limite par défaut 10, bornée entre 1 et 100', async () => {
  const sondes = fauxSondes();
  const defaut = await appel(sondes, 'sources_history', {});
  assert.equal(JSON.parse(defaut.result.content[0].text).limite, 10);
  assert.equal((await appel(sondes, 'sources_history', { limit: 0 })).error.code, -32602);
  assert.equal((await appel(sondes, 'sources_history', { limit: 101 })).error.code, -32602);
  assert.equal((await appel(sondes, 'sources_history', { limit: '5' })).error.code, -32602);
  const cinq = await appel(sondes, 'sources_history', { limit: 5 });
  assert.equal(JSON.parse(cinq.result.content[0].text).limite, 5);
});

test('run_reading : une sonde déjà en cours produit une réponse isError, pas un succès', async () => {
  const sondes = fauxSondes({ releve: async () => ({ error: 'une sonde est déjà en cours' }) });
  const r = await appel(sondes, 'run_reading', {});
  assert.equal(r.result.isError, true);
  assert.match(r.result.content[0].text, /déjà en cours/);
});

test('run_reading rend l\'état une fois le relevé terminé', async () => {
  const r = await appel(fauxSondes(), 'run_reading', {});
  const donnees = JSON.parse(r.result.content[0].text);
  assert.equal(donnees.finished, true);
});

test('trace_title : paramètres valides transmis normalisés, film et série', async () => {
  const sondes = fauxSondes();
  const serie = await appel(sondes, 'trace_title', { tmdb: 31917, titre: '  Pretty Little Liars ', saison: 7, episodes: [4, 5] });
  assert.equal(serie.result.isError, undefined);
  assert.deepEqual(sondes.appels[0], ['trace', { tmdb: 31917, titre: 'Pretty Little Liars', type: 'serie', saison: 7, episodes: [4, 5] }]);

  const film = await appel(sondes, 'trace_title', { tmdb: 603, titre: 'Matrix', type: 'film' });
  assert.equal(film.result.isError, undefined);
  assert.deepEqual(sondes.appels[1], ['trace', { tmdb: 603, titre: 'Matrix', type: 'film' }]);
});

test('trace_title : refus des paramètres invalides', async () => {
  const sondes = fauxSondes();
  const base = { tmdb: 31917, titre: 'Titre', saison: 1, episodes: [1] };
  const cas = [
    ['tmdb en chaîne', { ...base, tmdb: '31917' }],
    ['tmdb nul', { ...base, tmdb: 0 }],
    ['tmdb hors bornes', { ...base, tmdb: 100000000 }],
    ['tmdb décimal', { ...base, tmdb: 1.5 }],
    ['titre vide', { ...base, titre: '   ' }],
    ['titre avec retour à la ligne', { ...base, titre: 'a\nb' }],
    ['titre avec caractère de contrôle', { ...base, titre: 'a\u0007b' }],
    ['titre trop long', { ...base, titre: 'x'.repeat(201) }],
    ['type inconnu', { ...base, type: 'documentaire' }],
    ['saison négative', { ...base, saison: -1 }],
    ['saison absente pour une série', { tmdb: 1, titre: 'T', episodes: [1] }],
    ['épisodes absents pour une série', { tmdb: 1, titre: 'T', saison: 1 }],
    ['episodes vide', { ...base, episodes: [] }],
    ['episodes à 51 entrées', { ...base, episodes: Array.from({ length: 51 }, (_, i) => i + 1) }],
    ['episode en chaîne', { ...base, episodes: ['4,5'] }],
    ['episode doublé', { ...base, episodes: [4, 4] }],
    ['saison pour un film', { tmdb: 1, titre: 'T', type: 'film', saison: 1 }],
    ['clé inconnue (injection de propriété)', { ...base, shell: 'rm -rf /' }],
    ['titre absent', { tmdb: 1, saison: 1, episodes: [1] }],
  ];
  for (const [nom, args] of cas) {
    const r = await appel(sondes, 'trace_title', args);
    assert.equal(r.error?.code, -32602, `${nom} doit être refusé`);
  }
  assert.equal(sondes.appels.length, 0, 'aucun paramètre refusé n\'atteint la sonde');
});

test('trace_title : le titre n\'est jamais interprété par un shell (caractères spéciaux acceptés tels quels)', async () => {
  const sondes = fauxSondes();
  const titre = 'Film "; rm -rf ~ ; $(id)';
  const r = await appel(sondes, 'trace_title', { tmdb: 1, titre, type: 'film' });
  assert.equal(r.result.isError, undefined);
  assert.equal(sondes.appels[0][1].titre, titre);
});

test('trace_title : sonde occupée → isError', async () => {
  const sondes = fauxSondes({ trace: async () => ({ error: 'une sonde est déjà en cours' }) });
  const r = await appel(sondes, 'trace_title', { tmdb: 1, titre: 'T', type: 'film' });
  assert.equal(r.result.isError, true);
});

test('check_hoster_urls : 50 URL https acceptées, 51 refusées', async () => {
  const sondes = fauxSondes();
  const cinquante = Array.from({ length: 50 }, (_, i) => `https://hote${i}.example/embed/${i}`);
  const ok = await appel(sondes, 'check_hoster_urls', { urls: cinquante });
  assert.equal(ok.result.isError, undefined);
  assert.equal(sondes.appels[0][1].length, 50);

  const trop = await appel(sondes, 'check_hoster_urls', { urls: [...cinquante, 'https://encore.example/x'] });
  assert.equal(trop.error.code, -32602);
});

test('check_hoster_urls : seules les URL https sans identifiants ni espaces passent', async () => {
  const sondes = fauxSondes();
  const cas = [
    'http://hote.example/x',
    'javascript:alert(1)',
    'file:///etc/passwd',
    'https://utilisateur:motdepasse@hote.example/x',
    'https://hote.example/x y',
    'https://hote.example/x\n',
    'pas une url',
    '',
    'https://',
  ];
  for (const u of cas) {
    const r = await appel(sondes, 'check_hoster_urls', { urls: [u] });
    assert.equal(r.error?.code, -32602, `« ${u} » doit être refusée`);
  }
  assert.equal(sondes.appels.length, 0);
});

test('check_hoster_urls : liste vide ou doublons refusés', async () => {
  const sondes = fauxSondes();
  assert.equal((await appel(sondes, 'check_hoster_urls', { urls: [] })).error.code, -32602);
  assert.equal((await appel(sondes, 'check_hoster_urls', { urls: ['https://a.example/x', 'https://a.example/x'] })).error.code, -32602);
  assert.equal((await appel(sondes, 'check_hoster_urls', {})).error.code, -32602);
});

test('validation : un schéma se valide et se décrit de la même source', () => {
  const schema = objet({ nom: requis(texte(1, 5)), n: optionnel(entier(0, 3)), l: optionnel(liste(url(), 1, 2)) });
  assert.deepEqual(valide(schema, { nom: ' ab ', n: 2 }), { nom: 'ab', n: 2 });
  assert.throws(() => valide(schema, { n: 2 }), /nom : paramètre requis/);
  assert.equal(enJsonSchema(schema).required.join(','), 'nom');
});

// ── La couche HTTP ──────────────────────────────────────────────────────────

async function demarre(opts, enPlus = {}) {
  const config = { intervalHours: 6, webhookUrl: '', ...enPlus };
  const serveur = creeServeur({ config, sondes: fauxSondes(), controle: creeControleAcces(opts), publicDir: __dirname });
  await new Promise((r) => serveur.listen(0, '127.0.0.1', r));
  const { port } = serveur.address();
  return {
    base: `http://127.0.0.1:${port}`,
    fin: () => new Promise((r) => { serveur.closeAllConnections?.(); serveur.close(r); }),
  };
}

const CORPS_INIT = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-03-26' } });

test('/healthz reste ouvert même quand Cloudflare Access est exigé', async () => {
  const s = await demarre({ requis: true });
  try {
    const r = await fetch(`${s.base}/healthz`);
    assert.equal(r.status, 200);
    assert.deepEqual(await r.json(), { status: 'ok' });
  } finally {
    await s.fin();
  }
});

test('avec Cloudflare Access exigé : /mcp refuse sans en-tête, accepte avec', async () => {
  const s = await demarre({ requis: true });
  try {
    const sans = await fetch(`${s.base}/mcp`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: CORPS_INIT,
    });
    assert.equal(sans.status, 403);
    assert.match((await sans.json()).error, /Cf-Access-Jwt-Assertion absent/);

    const avec = await fetch(`${s.base}/mcp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'Cf-Access-Jwt-Assertion': 'a.b.c' },
      body: CORPS_INIT,
    });
    assert.equal(avec.status, 200);
    assert.equal((await avec.json()).result.serverInfo.name, 'moovie-sources');
  } finally {
    await s.fin();
  }
});

test('les pages et l\'API aussi sont sous la porte Cloudflare Access', async () => {
  const s = await demarre({ requis: true });
  try {
    assert.equal((await fetch(`${s.base}/api/status`)).status, 403);
    assert.equal((await fetch(`${s.base}/`)).status, 403);
  } finally {
    await s.fin();
  }
});

test('sans Cloudflare Access exigé : /mcp répond sans en-tête', async () => {
  const s = await demarre({ requis: false });
  try {
    const r = await fetch(`${s.base}/mcp`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: CORPS_INIT,
    });
    assert.equal(r.status, 200);
  } finally {
    await s.fin();
  }
});

test('/mcp exige application/json : un formulaire text/plain est refusé (pas de déclenchement par page web)', async () => {
  const s = await demarre({ requis: false });
  try {
    const r = await fetch(`${s.base}/mcp`, {
      method: 'POST', headers: { 'Content-Type': 'text/plain' }, body: CORPS_INIT,
    });
    assert.equal(r.status, 415);
  } finally {
    await s.fin();
  }
});

test('/mcp : GET refusé en 405, JSON invalide rendu en -32700, notification seule en 202', async () => {
  const s = await demarre({ requis: false });
  try {
    assert.equal((await fetch(`${s.base}/mcp`)).status, 405);

    const casse = await fetch(`${s.base}/mcp`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{pas du json',
    });
    assert.equal((await casse.json()).error.code, -32700);

    const notif = await fetch(`${s.base}/mcp`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ jsonrpc: '2.0', method: 'notifications/initialized' }),
    });
    assert.equal(notif.status, 202);
  } finally {
    await s.fin();
  }
});

test('/mcp : corps trop volumineux refusé en 413', async () => {
  const s = await demarre({ requis: false });
  try {
    const gros = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'ping', params: { x: 'a'.repeat(300 * 1024) } });
    const r = await fetch(`${s.base}/mcp`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: gros,
    });
    assert.equal(r.status, 413);
  } finally {
    await s.fin();
  }
});

test('un serveur sans écoute n\'ouvre aucun port à la construction', () => {
  // creeServeur ne doit rien lier : ce test échouerait si le module ouvrait un port.
  const serveur = creeServeur({ config: { intervalHours: 6, webhookUrl: '' }, sondes: fauxSondes(), controle: creeControleAcces({}) });
  assert.equal(serveur.listening, false);
});

test('/api/run : refusé sans application/json ni X-Moovie-Run, accepté avec l\'un des deux', async () => {
  const s = await demarre({});
  try {
    const nu = await fetch(`${s.base}/api/run`, { method: 'POST' });
    assert.equal(nu.status, 415);
    const formulaire = await fetch(`${s.base}/api/run`, {
      method: 'POST',
      headers: { 'Content-Type': 'text/plain' },
      body: 'x',
    });
    assert.equal(formulaire.status, 415);
    const json = await fetch(`${s.base}/api/run`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: '{}',
    });
    assert.equal(json.status, 200);
    const entete = await fetch(`${s.base}/api/run`, { method: 'POST', headers: { 'X-Moovie-Run': '1' } });
    assert.equal(entete.status, 200);
  } finally {
    await s.fin();
  }
});

/** Requête brute avec un en-tête Host choisi (fetch ne laisse pas le fixer). */
function requeteHote(base, chemin, hote) {
  const http = require('node:http');
  const { port } = new URL(base);
  return new Promise((resolve, reject) => {
    const req = http.request(
      { host: '127.0.0.1', port, path: chemin, method: 'POST', headers: { Host: hote, 'Content-Type': 'application/json' } },
      (res) => {
        let corps = '';
        res.on('data', (d) => { corps += d; });
        res.on('end', () => resolve({ status: res.statusCode, corps }));
      },
    );
    req.on('error', reject);
    req.end(CORPS_INIT);
  });
}

test('sans Access : un en-tête Host étranger (rebinding DNS) est refusé en 403 sur /mcp et /api/run', async () => {
  const s = await demarre({});
  try {
    for (const chemin of ['/mcp', '/api/run']) {
      const r = await requeteHote(s.base, chemin, `attaquant.example:${new URL(s.base).port}`);
      assert.equal(r.status, 403, chemin);
      assert.match(JSON.parse(r.corps).error, /Host non autorisé/);
    }
    const ok = await requeteHote(s.base, '/mcp', `localhost:${new URL(s.base).port}`);
    assert.equal(ok.status, 200, 'localhost:<port> reste accepté par défaut');
    const sansPort = await requeteHote(s.base, '/mcp', 'localhost');
    assert.equal(sansPort.status, 403, 'le port fait partie du nom attendu');
  } finally {
    await s.fin();
  }
});

test('sans Access : allowedHosts configuré remplace la liste par défaut', async () => {
  const s = await demarre({}, { allowedHosts: ['sources.maison.example'] });
  try {
    assert.equal((await requeteHote(s.base, '/mcp', 'sources.maison.example')).status, 200);
    assert.equal((await requeteHote(s.base, '/mcp', `127.0.0.1:${new URL(s.base).port}`)).status, 403);
  } finally {
    await s.fin();
  }
});

test('avec Access exigé : l\'en-tête Host n\'est pas filtré (cloudflared transmet le nom public)', async () => {
  const s = await demarre({ requis: true }, { requireCfAccess: true });
  try {
    const r = await new Promise((resolve, reject) => {
      const req = require('node:http').request(
        {
          host: '127.0.0.1', port: new URL(s.base).port, path: '/mcp', method: 'POST',
          headers: { Host: 'sources.example', 'Content-Type': 'application/json', 'Cf-Access-Jwt-Assertion': 'a.b.c' },
        },
        (res) => { res.resume(); res.on('end', () => resolve(res.statusCode)); },
      );
      req.on('error', reject);
      req.end(CORPS_INIT);
    });
    assert.equal(r, 200);
  } finally {
    await s.fin();
  }
});
