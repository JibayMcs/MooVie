'use strict';

// Les cinq outils MCP du tableau de bord. Chacun est une fine couche au-dessus
// de `sondes` : la validation est déclarée dans le schéma, l'exécution délègue.
//
// Les sondes prennent du temps (plusieurs minutes pour un relevé complet) : les
// appels sont synchrones, la réponse arrive à la fin. Un client MCP qui coupe
// avant ne stoppe pas la sonde : elle termine, et `sources_status` la montre
// `running` puis rend son résultat.

const p = require('./lib/parametres.js');

/** @returns {import('./mcp.js').Outil[]} */
function creeOutils(sondes) {
  return [
    {
      name: 'sources_status',
      description:
        'Latest reading of the Moo-vie source probes: catalogues, hosters, domains, '
        + 'per-language redundancy, hoster coverage, and the actionable alerts (diagnosis '
        + 'of each flip, in French). hosterStates classifies every hoster in six states, given as '
        + 'etat: vivant (alive), tombe (fell: supported, readable in an earlier reading, not now), '
        + 'en_panne (supported, never readable in the history), supprime (every unplayable page is a '
        + '"file not found" page from the hoster: dead links on the catalogue side, not a failure), protege (refused on purpose by an '
        + 'access control), non_pris_en_charge (no extractor). Only tombe and en_panne are failures. '
        + 'The lists vivant, tombe, en_panne and supprime are sorted by name; replies holds protege and '
        + 'non_pris_en_charge, sorted by links served. Tells whether a reading is running right now.',
      schema: p.objet({}),
      execute: () => sondes.resume(),
    },
    {
      name: 'sources_history',
      description:
        'The last N readings (default 10), summarised, with the flips and comebacks they produced, newest first.',
      schema: p.objet({
        limit: p.optionnel(p.entier(1, 100, 'number of readings to return')),
      }),
      execute: (args) => sondes.historiqueResume(args.limit ?? 10),
    },
    {
      name: 'run_reading',
      description:
        'Run a full source reading now (takes several minutes). Refused with an error if a probe '
        + 'is already running. Returns the status once the reading is finished.',
      schema: p.objet({}),
      execute: async () => {
        const r = await sondes.releve();
        if (r.error) throw new Error(r.error);
        return { finished: true, ...sondes.resume() };
      },
    },
    {
      name: 'trace_title',
      description:
        'Trace where a title is playable: runs EpisodeTraceProbeTest for a TMDB id (a series '
        + 'with season and episodes, or a film). Reports each provider, each link, and whether '
        + 'it resolves to a stream. Refused if a probe is already running.',
      schema: p.objet({
        tmdb: p.requis(p.entier(1, 99999999, 'TMDB id')),
        titre: p.requis(p.texte(1, 200, 'title, used by catalogues that search by name')),
        type: p.optionnel(p.choix(['serie', 'film'], 'defaults to serie')),
        saison: p.optionnel(p.entier(0, 99, 'season number, required for a series')),
        episodes: p.optionnel(p.liste(
          p.entier(1, 999, 'episode number'),
          1,
          50,
          'episode numbers of the season, required for a series',
          { unique: true },
        )),
      }),
      valideArgs(args) {
        const type = args.type ?? 'serie';
        if (type === 'film') {
          if (args.saison !== undefined || args.episodes !== undefined) {
            throw new p.ParamInvalide('saison et episodes ne s\'appliquent qu\'à une série');
          }
        } else {
          if (args.saison === undefined) throw new p.ParamInvalide('saison : requise pour une série');
          if (args.episodes === undefined) throw new p.ParamInvalide('episodes : requis pour une série');
        }
        return { ...args, type };
      },
      execute: async (args) => {
        const r = await sondes.trace(args);
        if (r.error) throw new Error(r.error);
        return { tmdb: args.tmdb, titre: args.titre, type: args.type, ...r };
      },
    },
    {
      name: 'check_hoster_urls',
      description:
        'Run the hoster extractors on a list of https URLs (HosterUrlsProbeTest): one verdict per '
        + 'URL (claimed, sniffed, none, failed) and its playability. At most 50 URLs. Refused if a '
        + 'probe is already running.',
      schema: p.objet({
        urls: p.requis(p.liste(p.url('https URL of a hoster page'), 1, 50, 'URLs to test', { unique: true })),
      }),
      execute: async (args) => {
        const r = await sondes.verifieUrls(args.urls);
        if (r.error) throw new Error(r.error);
        return { urls: args.urls.length, ...r };
      },
    },
  ];
}

module.exports = { creeOutils };
