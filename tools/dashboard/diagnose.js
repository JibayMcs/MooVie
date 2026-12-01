'use strict';

/**
 * Logique du tableau de bord, sans effet de bord : comparer deux relevés,
 * diagnostiquer une bascule, composer le message Discord.
 *
 * Rien ici ne lance une sonde, ne lit le disque ni n'envoie de requête. La
 * liste des fichiers `.kt` du dépôt est passée en argument : les tests tournent
 * ainsi hors réseau, sur des relevés fabriqués à la main.
 *
 * ## La bascule, jamais l'état
 *
 * Une alerte ne naît que d'un **changement** entre deux relevés. Un nom absent
 * d'un des deux relevés n'est pas une bascule : les catalogues ne rendent pas
 * exactement les mêmes hébergeurs à chaque passage, et une absence n'est pas une
 * décision.
 *
 * ## Un changement de mesure n'est pas un changement du monde
 *
 * Quand la forme des entrées d'un genre change entre deux relevés (par exemple
 * une sonde qui se met à compter autre chose), la comparaison **de ce genre**
 * est suspendue, et seulement celle-là : les autres genres continuent. Un
 * relevé ancien qui n'a pas de `domains` ne suspend donc rien.
 *
 * ## Clé d'un domaine
 *
 * Un domaine se compare par le couple `provider` + `origin` : le même domaine
 * peut servir plusieurs catalogues, et un catalogue peut en avoir plusieurs.
 */

const path = require('node:path');

/** Limite d'un message Discord, en caractères. */
const LIMITE_DISCORD = 2000;

const COMMANDE_ANNUAIRE = 'gh release upload v0.0.0-annuaire tools/domains.json --clobber';
const SANS_RELEASE = "(pas de release de l'app)";

/**
 * Les genres comparés. `cle` identifie une entrée d'un relevé à l'autre ;
 * `detail` ajoute à la bascule ce qu'il faut pour la diagnostiquer.
 */
const GENRES = [
  { genre: 'hosters', kind: 'hébergeur', cle: (x) => x.name, detail: () => ({}) },
  { genre: 'providers', kind: 'catalogue', cle: (x) => x.name, detail: () => ({}) },
  {
    genre: 'domains',
    kind: 'domaine',
    cle: (x) => cleDomaine(x.provider, x.origin),
    detail: (x) => ({ provider: x.provider, origin: x.origin, statut: x.status, redirectTo: x.redirectTo }),
  },
];

function cleDomaine(provider, origin) {
  return JSON.stringify([provider, origin]);
}

/**
 * Les mesures à comparaison propre (ni `alive`, ni une entrée par nom) : la
 * redondance par titre et par langue, la couverture des hébergeurs de Movix.
 * Elles obéissent aux mêmes règles que les genres : jamais d'alerte sans
 * référence, une entrée absente d'un côté est ignorée, une forme qui change
 * suspend ce genre seul.
 */
const MESURES = ['redundancy', 'hostercoverage'];

/** Seuil de redondance : une langue à ce nombre de catalogues ou moins est fragile. */
const SEUIL_FRAGILE = 1;

/**
 * Le rapport `redundancy.json` de la sonde, réduit à ce que garde le relevé :
 * une entrée par titre, le nombre de catalogues jouables et leur liste, par
 * langue. `null` si le rapport est absent ou illisible.
 */
function redondanceDe(rapport) {
  if (!rapport || !Array.isArray(rapport.titles)) return null;
  return rapport.titles.map((t) => {
    const languages = {};
    const catalogues = {};
    for (const [l, v] of Object.entries(t.languages ?? {})) {
      languages[l] = Number(v?.playableCatalogues ?? 0);
      catalogues[l] = Array.isArray(v?.catalogues) ? v.catalogues : [];
    }
    return { title: t.title, category: t.category ?? '', languages, catalogues };
  });
}

/**
 * Le rapport `hostercoverage.json`, réduit : par hébergeur, le nombre de liens
 * que Movix rend et leur verdict (revendiqué, reniflé, aucun extracteur, échec).
 */
function couvertureHebergeursDe(rapport) {
  if (!rapport || !Array.isArray(rapport.hosters)) return null;
  return rapport.hosters.map((h) => ({
    name: h.name,
    links: Number(h.links ?? 0),
    claimed: Number(h.claimed ?? 0),
    sniffed: Number(h.sniffed ?? 0),
    none: Number(h.none ?? 0),
    failed: Number(h.failed ?? 0),
  }));
}

/** Vrai si au moins un lien de cet hébergeur est lu par nos extracteurs. */
function estLu(h) {
  return (h.claimed ?? 0) + (h.sniffed ?? 0) > 0;
}

/** Les hébergeurs que l'on ne lit pas du tout, ceux qui nous manquent. */
function hebergeursManquants(couverture) {
  return (couverture ?? []).filter((h) => h.links > 0 && !estLu(h));
}

/**
 * La forme d'un relevé, déduite des champs de sa première entrée.
 *
 * Rien n'est persisté : la signature se recalcule depuis les données, ce qui la
 * rend valable aussi sur les relevés écrits avant qu'elle existe.
 *
 * `null` sur une liste absente ou vide : il n'y a alors rien à comparer, et la
 * traiter comme une forme à part suspendrait des comparaisons parfaitement
 * valides.
 */
function signatureDe(liste) {
  return Array.isArray(liste) && liste.length ? Object.keys(liste[0]).sort().join(',') : null;
}

/** Les genres dont la forme diffère entre les deux relevés. */
function genresSuspendus(avant, apres) {
  if (!avant || !apres) return [];
  return [...GENRES.map((g) => g.genre), ...MESURES]
    .filter((genre) => {
      const forme = signatureDe(avant[genre]);
      const formeApres = signatureDe(apres[genre]);
      return forme && formeApres && forme !== formeApres;
    });
}

/**
 * Le relevé de référence pour le relevé `hist[i]`.
 *
 * Hébergeurs et catalogues se comparent au relevé juste avant. Les domaines se
 * comparent au dernier relevé qui en porte : un relevé sans `domains` (ancien
 * format, ou sonde en échec) ne doit ni alerter ni effacer la référence. Même
 * règle pour la redondance et la couverture des hébergeurs.
 */
function reference(hist, i) {
  if (i < 1 || !hist[i]) return null;
  const ref = { ...hist[i - 1] };
  for (const genre of ['domains', ...MESURES]) {
    ref[genre] = null;
    for (let j = i - 1; j >= 0; j--) {
      if (Array.isArray(hist[j][genre])) {
        ref[genre] = hist[j][genre];
        break;
      }
    }
  }
  return ref;
}

/**
 * Les bascules entre deux relevés : une entrée qui change de `alive`, et qui
 * est présente dans les deux.
 */
function compare(avant, apres) {
  if (!avant || !apres) return [];
  const suspendus = genresSuspendus(avant, apres);
  const bascules = [];
  for (const { genre, kind, cle, detail } of GENRES) {
    if (suspendus.includes(genre)) continue;
    const ancien = new Map((avant[genre] ?? []).map((x) => [cle(x), x]));
    for (const item of apres[genre] ?? []) {
      const etait = ancien.get(cle(item));
      if (!etait || etait.alive === item.alive) continue;
      bascules.push({ kind, name: item.name ?? item.origin, alive: item.alive, ...detail(item) });
    }
  }
  if (!suspendus.includes('redundancy')) bascules.push(...comparRedondance(avant.redundancy, apres.redundancy));
  if (!suspendus.includes('hostercoverage')) {
    bascules.push(...comparCouverture(avant.hostercoverage, apres.hostercoverage));
  }
  return bascules;
}

/**
 * Bascules de redondance : un titre dont une langue passe de plus de
 * `SEUIL_FRAGILE` catalogue(s) jouable(s) à `SEUIL_FRAGILE` ou moins (ou
 * l'inverse). Un titre ou une langue absents d'un côté, ou un compte qui n'est
 * pas un nombre (ancienne forme), sont ignorés.
 */
function comparRedondance(avant, apres) {
  if (!Array.isArray(avant) || !Array.isArray(apres)) return [];
  const ancien = new Map(avant.map((t) => [t.title, t]));
  const sortie = [];
  for (const t of apres) {
    const etait = ancien.get(t.title);
    if (!etait) continue;
    for (const [langue, n] of Object.entries(t.languages ?? {})) {
      const avantN = etait.languages?.[langue];
      if (!Number.isFinite(avantN) || !Number.isFinite(n)) continue;
      const fragileAvant = avantN <= SEUIL_FRAGILE;
      const fragile = n <= SEUIL_FRAGILE;
      if (fragileAvant === fragile) continue;
      const listeAvant = etait.catalogues?.[langue] ?? [];
      const liste = t.catalogues?.[langue] ?? [];
      sortie.push({
        kind: 'redondance',
        name: `${t.title} ${langue}`,
        alive: !fragile,
        titre: t.title,
        langue,
        avant: avantN,
        apres: n,
        perdus: listeAvant.filter((c) => !liste.includes(c)),
        restants: liste,
      });
    }
  }
  return sortie;
}

/**
 * Bascules de couverture : un hébergeur lu au relevé précédent (au moins un
 * lien revendiqué ou reniflé) et qui ne l'est plus, alors que Movix en rend
 * encore des liens. Absent d'un côté : ignoré.
 */
function comparCouverture(avant, apres) {
  if (!Array.isArray(avant) || !Array.isArray(apres)) return [];
  const ancien = new Map(avant.map((h) => [h.name, h]));
  const sortie = [];
  for (const h of apres) {
    const etait = ancien.get(h.name);
    if (!etait || !(h.links > 0) || !(etait.links > 0)) continue;
    if (estLu(etait) === estLu(h)) continue;
    sortie.push({
      kind: 'couverture',
      name: h.name,
      alive: estLu(h),
      echecs: h.failed ?? 0,
      sansExtracteur: h.none ?? 0,
    });
  }
  return sortie;
}

// ── Le diagnostic ───────────────────────────────────────────────────────────

/**
 * Le fichier attendu pour une entrée, s'il existe dans le dépôt.
 *
 * `fichiers` : chemins relatifs à la racine, tels que les rend `listeFichiersKt`.
 * La comparaison ignore la casse et la ponctuation : `fstream` trouve
 * `FstreamProvider.kt`.
 */
function fichierAttendu(nom, suffixe, fichiers = []) {
  const norme = (s) => s.toLowerCase().replace(/[^a-z0-9]/g, '');
  const cible = norme(nom) + suffixe.toLowerCase();
  return fichiers.find((f) => norme(path.basename(f, '.kt')) === cible) ?? null;
}

/** « fichier app/…/FstreamProvider.kt » si présent, sinon le nom seul. */
function refFichier(nom, suffixe, libelle, fichiers) {
  const trouve = fichierAttendu(nom, suffixe, fichiers);
  return trouve ? `fichier ${trouve}` : `${libelle} « ${nom} »`;
}

function msgMortDomaine() {
  return `domaine mort : trouver le nouveau domaine, mettre à jour tools/domains.json puis \`${COMMANDE_ANNUAIRE}\` ${SANS_RELEASE}`;
}

function msgRedirection(provider, cible) {
  return `redirigé vers ${cible} : ajouter « ${cible} » en tête de la liste « ${provider} » dans tools/domains.json, puis \`${COMMANDE_ANNUAIRE}\` ${SANS_RELEASE}`;
}

function msgAntiBot(origine) {
  return `anti-bot sur ${origine} : probablement pas réparable sans backend`;
}

/** Le diagnostic d'un domaine, selon son statut. */
function diagnosticDomaine(statut, provider, origine, redirectTo) {
  if (statut === 'dead') return msgMortDomaine();
  if (statut === 'redirect' && redirectTo) return msgRedirection(provider, redirectTo);
  if (statut === 'challenge') return msgAntiBot(origine);
  return '';
}

/**
 * Le diagnostic d'un catalogue tombé, d'après ses domaines dans le relevé.
 *
 * Ordre : un domaine qui répond l'emporte (le code est à corriger), puis un
 * défi anti-bot, puis une redirection à ajouter, et enfin un domaine mort.
 */
function diagnosticCatalogue(nom, instantane, fichiers) {
  if (!Array.isArray(instantane.domains)) {
    return 'pas de diagnostic de domaine (relevé sans domaines)';
  }
  const doms = instantane.domains.filter((d) => d.provider === nom);
  const fichier = refFichier(nom, 'Provider', 'provider', fichiers);
  if (!doms.length) {
    return `aucun domaine suivi pour ce catalogue : ${fichier} à vérifier → release de l'app`;
  }

  const ok = doms.find((d) => d.status === 'ok');
  if (ok) {
    return `le site répond (${ok.origin}, HTTP ${ok.code}) : le code du provider est à corriger, ${fichier} → release de l'app`;
  }
  const defi = doms.find((d) => d.status === 'challenge');
  if (defi) return msgAntiBot(defi.origin);
  const redirige = doms.find((d) => d.status === 'redirect' && d.redirectTo);
  if (redirige) return msgRedirection(nom, redirige.redirectTo);
  return msgMortDomaine();
}

function diagnosticRedondance(b) {
  if (b.alive) return `${b.apres} catalogues jouables en ${b.langue} (${b.avant} avant)`;
  const perdus = b.perdus?.length ? `catalogue(s) perdu(s) : ${b.perdus.join(', ')}` : 'aucun catalogue perdu nommé';
  const reste = b.restants?.length ? `reste : ${b.restants.join(', ')}` : `aucun catalogue en ${b.langue}`;
  return `${b.langue} tombée à ${b.apres} catalogue(s) jouable(s) pour « ${b.titre} » (${b.avant} avant) : ${perdus} ; ${reste}. Vérifier ces catalogues (provider, domaine) ou en ajouter un pour cette langue → release de l'app`;
}

function diagnosticCouverture(b, fichiers) {
  if (b.alive) return 'de nouveau lu par nos extracteurs';
  const cause = b.echecs > 0
    ? 'extracteur revendiqué qui échoue'
    : 'plus aucun extracteur ne le revendique ni ne le renifle';
  const nom = String(b.name).split('.')[0];
  return `hébergeur de Movix qu'on ne lit plus (${cause}) : ${refFichier(nom, 'Extractor', 'hébergeur', fichiers)} → release de l'app`;
}

/**
 * La piste d'une bascule : ce qu'il faut faire, en une ligne.
 *
 * Un retour en vie n'appelle pas d'action, sauf pour un hébergeur : c'est le
 * signe qu'il faut le retirer de `UNSUPPORTED_HOSTERS`.
 */
function diagnostique(b, instantane, fichiers = []) {
  if (b.kind === 'redondance') return diagnosticRedondance(b);
  if (b.kind === 'couverture') return diagnosticCouverture(b, fichiers);
  if (b.alive) {
    return b.kind === 'hébergeur' ? `piste : retirer « ${b.name} » de UNSUPPORTED_HOSTERS` : '';
  }
  if (b.kind === 'hébergeur') {
    return `extracteur à vérifier : ${refFichier(b.name, 'Extractor', 'hébergeur', fichiers)} → release de l'app`;
  }
  if (b.kind === 'domaine') return diagnosticDomaine(b.statut, b.provider, b.origin, b.redirectTo);
  return diagnosticCatalogue(b.name, instantane, fichiers);
}

/**
 * Les redirections **nouvelles** d'un relevé : un domaine en `redirect` vers
 * une origine qu'aucun relevé antérieur ne citait pour ce catalogue.
 *
 * Une cible n'est proposée qu'une fois. Rien n'est proposé sans relevé de
 * domaines antérieur : le premier relevé avec domaines pose la référence sans
 * alerter. Une cible déjà présente dans l'annuaire n'est pas proposée à
 * nouveau.
 */
function nouvellesRedirections(historique, instantane) {
  if (!Array.isArray(instantane.domains)) return [];
  if (!historique.some((s) => Array.isArray(s.domains))) return [];

  const connues = new Set();
  for (const s of historique) {
    for (const d of s.domains ?? []) {
      if (d.status === 'redirect' && d.redirectTo) connues.add(cleDomaine(d.provider, d.redirectTo));
    }
  }
  const dejaSuivis = new Set(instantane.domains.map((d) => cleDomaine(d.provider, d.origin)));

  const sortie = [];
  const vus = new Set();
  for (const d of instantane.domains) {
    if (d.status !== 'redirect' || !d.redirectTo) continue;
    const cle = cleDomaine(d.provider, d.redirectTo);
    if (connues.has(cle) || dejaSuivis.has(cle) || vus.has(cle)) continue;
    vus.add(cle);
    sortie.push({
      type: 'redirection',
      provider: d.provider,
      origin: d.origin,
      target: d.redirectTo,
      action: msgRedirection(d.provider, d.redirectTo),
    });
  }
  return sortie;
}

/** Tous les événements du relevé `hist[i]`, bascules puis redirections. */
function evenementsDe(hist, i, fichiers = []) {
  const instantane = hist[i];
  if (!instantane) return [];
  const bascules = compare(reference(hist, i), instantane).map((b) => ({
    type: 'bascule',
    at: instantane.at,
    ...b,
    action: diagnostique(b, instantane, fichiers),
  }));
  const redirections = nouvellesRedirections(hist.slice(0, i), instantane)
    .map((r) => ({ at: instantane.at, ...r }));
  return [...bascules, ...redirections];
}

/** Tous les événements de l'historique, le plus récent d'abord. */
function evenements(hist, fichiers = []) {
  const sortie = [];
  for (let i = 1; i < hist.length; i++) sortie.push(...evenementsDe(hist, i, fichiers));
  return sortie.reverse();
}

// ── Le message ──────────────────────────────────────────────────────────────

/** Les couples titre/langue à `SEUIL_FRAGILE` catalogue(s) ou moins, `null` sans mesure. */
function fragilesDe(redondance) {
  if (!Array.isArray(redondance)) return null;
  const sortie = [];
  for (const t of redondance) {
    for (const [langue, n] of Object.entries(t.languages ?? {})) {
      if (Number.isFinite(n) && n <= SEUIL_FRAGILE) sortie.push({ title: t.title, langue, n });
    }
  }
  return sortie;
}

function libelle(e) {
  return e.kind === 'domaine' ? `${e.provider} ${e.origin}` : e.name;
}

/**
 * Tronque `texte` à `max` caractères, en coupant de préférence entre deux
 * lignes. Une ligne unique trop longue est coupée brutalement, sans scinder une
 * paire de substitution.
 */
function tronque(texte, max = LIMITE_DISCORD) {
  if (texte.length <= max) return texte;
  const suite = '\n… (message tronqué)';
  const budget = max - suite.length;

  let sortie = '';
  for (const ligne of texte.split('\n')) {
    const suivant = sortie ? `${sortie}\n${ligne}` : ligne;
    if (suivant.length > budget) break;
    sortie = suivant;
  }
  if (!sortie) {
    sortie = texte.slice(0, budget);
    const dernier = sortie.charCodeAt(sortie.length - 1);
    if (dernier >= 0xd800 && dernier <= 0xdbff) sortie = sortie.slice(0, -1);
  }
  return sortie + suite;
}

/**
 * Le message Discord d'un relevé. `null` quand il n'y a rien à dire, ce qui
 * n'arrive jamais à un premier relevé : il n'a pas d'événements.
 */
function composeAlerte(evts, instantane) {
  if (!evts.length) return null;
  const tombes = evts.filter((e) => e.type === 'bascule' && !e.alive);
  const revenus = evts.filter((e) => e.type === 'bascule' && e.alive);
  const redirections = evts.filter((e) => e.type === 'redirection');

  const lignes = [];
  if (tombes.length) {
    lignes.push('🔴 **Tombé**');
    for (const e of tombes) lignes.push(`• ${libelle(e)} (${e.kind}) : ${e.action}`);
  }
  if (revenus.length) {
    lignes.push('🟢 **De retour**');
    for (const e of revenus) {
      lignes.push(`• ${libelle(e)} (${e.kind})${e.action ? ` : ${e.action}` : ''}`);
    }
  }
  if (redirections.length) {
    lignes.push('🧭 **Redirection à ajouter**');
    for (const e of redirections) lignes.push(`• ${e.provider} ${e.origin} : ${e.action}`);
  }

  lignes.push('');
  const fragiles = fragilesDe(instantane.redundancy);
  if (fragiles) lignes.push(`Redondance : **${fragiles.length}** couple(s) titre/langue à 1 catalogue ou moins`);
  const manquants = hebergeursManquants(instantane.hostercoverage);
  if (instantane.hostercoverage) lignes.push(`Hébergeurs Movix non lus : **${manquants.length}**`);
  const vivants = instantane.hosters.filter((h) => h.alive).length;
  lignes.push(`Hébergeurs vivants : **${vivants}/${instantane.hosters.length}**`);
  if (instantane.coverage) {
    lignes.push(`Couverture : **${instantane.coverage.covered}/${instantane.coverage.total}** titres`);
  }
  if (Array.isArray(instantane.domains)) {
    const vivantsDomaines = instantane.domains.filter((d) => d.alive).length;
    lignes.push(`Domaines vivants : **${vivantsDomaines}/${instantane.domains.length}**`);
  }
  return tronque(lignes.join('\n'));
}

module.exports = {
  LIMITE_DISCORD,
  COMMANDE_ANNUAIRE,
  SEUIL_FRAGILE,
  redondanceDe,
  couvertureHebergeursDe,
  hebergeursManquants,
  estLu,
  fragilesDe,
  signatureDe,
  genresSuspendus,
  reference,
  compare,
  fichierAttendu,
  diagnostique,
  nouvellesRedirections,
  evenementsDe,
  evenements,
  composeAlerte,
  tronque,
};
