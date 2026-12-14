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
 * décision. Il en va de même d'un hébergeur présent dont rien n'a été mesuré
 * (aucun lien servi ou testé), ou dont aucun lien servi n'est revendiqué par un
 * extracteur (voir `basculeHebergeurReelle`).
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
 * redondance par titre et par langue, la couverture des hébergeurs
 * servis par nos catalogues.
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
 * que nos catalogues rendent et leur verdict (revendiqué, reniflé, aucun extracteur,
 * échec, défi Cloudflare, fichier supprimé). `challenged` et `deleted` sont absents
 * des anciens rapports : 0.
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
    challenged: Number(h.challenged ?? 0),
    deleted: Number(h.deleted ?? 0),
  }));
}

/** Vrai si au moins un lien de cet hébergeur est lu par nos extracteurs. */
function estLu(h) {
  return (h.claimed ?? 0) + (h.sniffed ?? 0) > 0;
}

/** Les hébergeurs que l'on ne lit pas du tout, ceux qui nous manquent. */
function hebergeursManquants(couverture) {
  return (couverture ?? []).filter(
    (h) => h.links > 0 && !estLu(h) && !defiSeulCouverture(h) && !supprimeSeulCouverture(h),
  );
}

/**
 * Un hébergeur dont **toutes** les pages testées répondent un défi Cloudflare
 * (contrôle d'accès) et qui ne joue rien : protégé, ni tombé ni à réparer. Un
 * défi mêlé à une vraie erreur ne suffit pas : `challenged` est alors inférieur à
 * `tested`. Un relevé ancien, sans `challenged`, rend faux.
 */
function defiSeul(h) {
  const defis = Number(h.challenged ?? 0);
  return !h.alive && defis > 0 && defis === Number(h.tested ?? -1);
}

/**
 * Un hébergeur dont **toutes** les pages non jouables sont des fichiers supprimés
 * (page « fichier introuvable » rendue par l'hébergeur), défis Cloudflare compris :
 * lien mort côté catalogue, ni tombé ni en panne. Une erreur réelle (`failed`, ou
 * une page sans réponse) fait que la somme ne couvre pas `tested`. Un relevé
 * ancien, sans `deleted`, rend faux.
 */
function supprimeSeul(h) {
  const supprimes = Number(h.deleted ?? 0);
  const defis = Number(h.challenged ?? 0);
  return !h.alive && supprimes > 0 && supprimes + defis === Number(h.tested ?? -1);
}

/**
 * Une ligne de couverture dont **tout** lien non lu est un défi : rien n'est lu,
 * aucun lien n'a échoué autrement (`failed` ne compte que les vraies erreurs) et
 * aucun n'est servi sans extracteur (`none`, un vrai « non lu » qui doit rester
 * compté et basculer).
 */
function defiSeulCouverture(h) {
  return (
    !estLu(h) &&
    Number(h.challenged ?? 0) > 0 &&
    Number(h.failed ?? 0) === 0 &&
    Number(h.none ?? 0) === 0
  );
}

/**
 * Une ligne de couverture dont les liens non lus sont des **fichiers supprimés**
 * chez l'hébergeur (page « fichier introuvable » rendue par l'hébergeur, lien mort
 * côté catalogue), éventuellement mêlés à des défis. Rien n'est lu, aucun lien n'a
 * échoué (`failed` ne compte que les vraies erreurs) et aucun n'est servi sans
 * extracteur (`none`). Un fichier supprimé n'est pas un échec d'extracteur : ni
 * bascule, ni hébergeur non lu, ni release. Un relevé ancien, sans `deleted`, rend faux.
 */
function supprimeSeulCouverture(h) {
  return (
    !estLu(h) &&
    Number(h.deleted ?? 0) > 0 &&
    Number(h.failed ?? 0) === 0 &&
    Number(h.none ?? 0) === 0
  );
}

/** Une ligne de couverture qu'il ne faut pas lire comme une mesure : défi seul, ou fichiers supprimés seuls. */
function sansMesureCouverture(h) {
  return defiSeulCouverture(h) || supprimeSeulCouverture(h);
}

// ── Les cinq états d'un hébergeur ───────────────────────────────────────────

/**
 * Les six états d'un hébergeur, dans l'ordre d'affichage.
 *
 * - `vivant` : au moins un lien jouable à ce relevé ;
 * - `tombe` : pris en charge, lisible à un relevé antérieur, plus à celui-ci ;
 * - `en_panne` : pris en charge, jamais lisible dans l'historique ;
 * - `protege` : refus volontaire (contrôle d'accès documenté), ce n'est pas une panne ;
 * - `supprime` : toutes les pages non jouables sont des fichiers supprimés chez
 *   l'hébergeur, lien mort côté catalogue : ni panne ni protection ;
 * - `non_pris_en_charge` : aucun extracteur ne le revendique.
 *
 * Seuls `tombe` et `en_panne` sont des pannes.
 */
const ETATS_HEBERGEUR = ['vivant', 'tombe', 'en_panne', 'protege', 'supprime', 'non_pris_en_charge'];

/**
 * L'état d'une entrée `h` de hébergeurs, d'après ce que dit la sonde (`supported`,
 * `gated`), les extracteurs présents dans le code (`connus`) et l'historique `historique` (les relevés antérieurs à celui de `h`).
 *
 * `supported` et `gated` absents : relevé d'une sonde qui ne les mesurait pas.
 * On ne devine pas une prise en charge : l'état tombe alors sur `tombe` ou
 * `en_panne`, comme avant.
 */
function etatHebergeur(h, historique = [], connus = SANS_CONNAISSANCES) {
  if (h.alive) return 'vivant';
  if (h.gated === true) return 'protege';
  // Avant défi et fichier supprimé : un hébergeur sans extracteur ne se range pas en « protégé » ni en « supprimé ».
  if (priseEnCharge(h, connus) === false) return 'non_pris_en_charge';
  if (defiSeul(h)) return 'protege';
  if (supprimeSeul(h)) return 'supprime';
  const dejaLu = historique.some((s) => (s.hosters ?? []).some((x) => x.name === h.name && x.alive));
  return dejaLu ? 'tombe' : 'en_panne';
}

// ── Ce que le code de l'app dit d'un hébergeur ──────────────────────────────

/**
 * `extracteurs` : les noms qui ont un extracteur ; `nonPris` : ceux de
 * `UNSUPPORTED_HOSTERS`. Lus dans les sources Kotlin par `lib/hebergeurs.js`.
 * Vides par défaut : on n'affirme rien qu'on n'a pas lu.
 */
const SANS_CONNAISSANCES = Object.freeze({ extracteurs: new Set(), nonPris: new Set() });

function estListeNonPris(nom, connus) {
  return connus.nonPris.has(String(nom).toLowerCase());
}

/**
 * La prise en charge d'une entrée : vraie si un extracteur porte son nom (et
 * qu'elle n'est ni protégée ni dans `UNSUPPORTED_HOSTERS`), même quand la sonde
 * dit faux parce qu'aucune URL servie à ce relevé n'était reconnue. Sinon la
 * mesure de la sonde, `null` si elle ne la donne pas.
 */
function priseEnCharge(h, connus = SANS_CONNAISSANCES) {
  const extracteur = connus.extracteurs.has(String(h.name).toLowerCase());
  if (extracteur && h.gated !== true && !estListeNonPris(h.name, connus)) return true;
  return h.supported ?? null;
}

/** Rien de mesuré : aucun lien servi ou testé, ce qui vaut une absence. */
function sansMesure(h) {
  return !h.alive && (h.links === 0 || h.tested === 0);
}

/** Rien de jouable, et aucun des liens servis n'est revendiqué par un extracteur. */
function nonRevendique(h) {
  return !h.alive && h.supported === false && h.gated !== true;
}

/**
 * Vrai si le changement d'`alive` d'un hébergeur dit quelque chose de lui.
 *
 * Lit la mesure brute de la sonde, pas `priseEnCharge` : un relevé où les
 * catalogues n'ont servi que des liens non reconnus n'a pas observé notre
 * extracteur, il ne peut ni le dire tombé, ni le dire revenu ensuite. Seule
 * exception au retour : un nom de `UNSUPPORTED_HOSTERS`, qu'on veut voir revivre.
 */
function basculeHebergeurReelle(avant, apres, connus) {
  if (sansMesure(avant) || sansMesure(apres) || nonRevendique(apres)) return false;
  return !nonRevendique(avant) || estListeNonPris(apres.name, connus);
}

/** Tri par nom, sans tenir compte de la casse. */
function parNom(a, b) {
  return String(a.name).localeCompare(String(b.name));
}

/**
 * Le classement des hébergeurs du relevé `hist[i]`.
 *
 * `vivant`, `tombe` et `en_panne` : par nom. `replies` : les hébergeurs protégés
 * et non pris en charge réunis, par liens servis décroissants (ce sont eux qui
 * indiquent les prochains extracteurs à écrire). `null` sans relevé.
 */
function classeHebergeurs(hist, i, connus = SANS_CONNAISSANCES) {
  const rel = hist[i];
  if (!rel) return null;
  const historique = hist.slice(0, i);
  const sortie = { vivant: [], tombe: [], en_panne: [], supprime: [], replies: [] };
  for (const h of rel.hosters ?? []) {
    const etat = etatHebergeur(h, historique, connus);
    const entree = {
      name: h.name,
      etat,
      alive: Boolean(h.alive),
      links: Number(h.links ?? 0),
      playable: h.playable ?? null,
      resolved: h.resolved ?? null,
      tested: h.tested ?? null,
      supported: priseEnCharge(h, connus),
      gated: h.gated ?? null,
    };
    if (etat === 'protege' || etat === 'non_pris_en_charge') sortie.replies.push(entree);
    else sortie[etat].push(entree);
  }
  for (const groupe of ['vivant', 'tombe', 'en_panne', 'supprime']) sortie[groupe].sort(parNom);
  sortie.replies.sort((a, b) => (b.links - a.links) || parNom(a, b));
  return sortie;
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
  return Array.isArray(liste) && liste.length
    ? Object.keys(liste[0]).filter((c) => !CHAMPS_OPTIONNELS.has(c)).sort().join(',')
    : null;
}

/**
 * Champs ajoutés après coup, absents des anciens relevés : leur présence ne fait
 * pas une autre forme, sinon le premier relevé d'après la mise à jour suspendrait
 * la comparaison des hébergeurs et de la couverture. `deleted` (fichiers supprimés)
 * s'ajoute à `challenged`, sans changer la forme.
 */
const CHAMPS_OPTIONNELS = new Set(['challenged', 'deleted', 'echecs']);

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
  ref.hosters = sansDefi(ref.hosters, hist, i, 'hosters', (h) => defiSeul(h) || supprimeSeul(h));
  ref.hostercoverage = sansDefi(ref.hostercoverage, hist, i, 'hostercoverage', sansMesureCouverture);
  return ref;
}

/**
 * La référence d'une entrée sous défi seul n'est pas une lecture de l'hébergeur :
 * un défi ne dit ni qu'il est tombé ni qu'il est revenu. On remonte donc à sa
 * dernière lecture sans défi, pour qu'une vraie panne survenue pendant le défi se
 * voie quand même. Sans telle lecture, l'entrée reste telle quelle.
 */
function sansDefi(liste, hist, i, genre, estDefi) {
  if (!Array.isArray(liste)) return liste;
  return liste.map((h) => {
    if (!estDefi(h)) return h;
    for (let j = i - 1; j >= 0; j--) {
      const passe = Array.isArray(hist[j][genre]) ? hist[j][genre] : [];
      const x = passe.find((y) => y.name === h.name);
      if (x && !estDefi(x)) return x;
    }
    return h;
  });
}

/**
 * Les bascules entre deux relevés : une entrée qui change de `alive`, et qui
 * est présente dans les deux.
 */
function compare(avant, apres, connus = SANS_CONNAISSANCES) {
  if (!avant || !apres) return [];
  const suspendus = genresSuspendus(avant, apres);
  const bascules = [];
  for (const { genre, kind, cle, detail } of GENRES) {
    if (suspendus.includes(genre)) continue;
    const ancien = new Map((avant[genre] ?? []).map((x) => [cle(x), x]));
    for (const item of apres[genre] ?? []) {
      const etait = ancien.get(cle(item));
      if (!etait || etait.alive === item.alive) continue;
      // Un hébergeur sous défi seul est protégé : ce n'est ni une chute ni un retour.
      if (genre === 'hosters' && (defiSeul(item) || supprimeSeul(item))) continue;
      if (genre === 'hosters' && !basculeHebergeurReelle(etait, item, connus)) continue;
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
 * lien revendiqué ou reniflé) et qui ne l'est plus, alors que nos catalogues
 * en rendent encore des liens. Absent d'un côté : ignoré.
 */
function comparCouverture(avant, apres) {
  if (!Array.isArray(avant) || !Array.isArray(apres)) return [];
  const ancien = new Map(avant.map((h) => [h.name, h]));
  const sortie = [];
  for (const h of apres) {
    const etait = ancien.get(h.name);
    if (!etait || !(h.links > 0) || !(etait.links > 0)) continue;
    // Tous les échecs sont des défis Cloudflare : contrôle d'accès, pas une bascule.
    if (defiSeulCouverture(h)) continue;
    // Tous les liens non lus sont des fichiers supprimés chez l'hébergeur : lien mort, pas une panne.
    if (supprimeSeulCouverture(h)) continue;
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
 * Statut relevé par la sonde (`echecs`, voir ProviderHealthProbeTest) -> cause.
 * Un 3xx n'est jamais un échec : la sonde ne le compte pas.
 */
const CAUSE_PAR_STATUT = {
  429: 'limitation',
  // Seul un défi Cloudflare (marque `cf-mitigated` ou interstitiel) est un contrôle d'accès.
  defi: 'defi',
  '5xx': 'panne',
  // Un échec sans réponse (timeout, connexion refusée, DNS) n'est pas un code HTTP : il peut
  // venir de notre réseau ou de notre DNS (blocage FAI). Aucune cause n'est établie côté site.
  reseau: 'reseau',
  // Un 403 sans marque de défi, ou un 404, n'établit aucune cause côté site : un chemin,
  // un identifiant ou une requête mal formée de notre part restent possibles. Message neutre.
  403: 'neutre',
  404: 'neutre',
};

const LIBELLE_CAUSE = {
  limitation: 'HTTP 429',
  defi: 'défi Cloudflare',
  panne: 'HTTP 5xx',
  reseau: 'sans réponse (réseau ou DNS)',
};

const MESSAGE_CAUSE = {
  limitation: (precis) => `limitation de débit du site, passager, pas de release (${precis})`,
  defi: (precis) => `contrôle d'accès, protégé, pas de contournement, pas de release (${precis})`,
  panne: (precis) => `panne côté site (${precis}), rien à corriger dans le code, pas de release`,
};

/** Échecs sans réponse : ni le site ni notre code ne sont désignés, la piste reste ouverte. */
const MESSAGE_RESEAU = (precis, fichier) =>
  `pas de réponse (réseau ou DNS), cause non établie (${precis}) : connexion, DNS et code du provider à vérifier, ${fichier}`;

/** Codes 403 et 404 sans défi : on cite ce qui a été reçu, et on garde la piste de notre code. */
const MESSAGE_NEUTRE = (precis, fichier) =>
  `codes HTTP reçus par le catalogue (${precis}) : code du provider à vérifier, ${fichier} → release de l'app`;

/**
 * La cause probable des échecs d'un catalogue dont l'accueil répond, d'après le
 * résumé `echecs` de son relevé (hôte -> statut -> nombre de réponses non réussies).
 *
 * Renvoie null sans résumé (relevé ancien), avec `echecs: null` (catalogue non
 * mesuré par la sonde, absent de CONSTRUCTEURS_CATALOGUES) ou sans aucun échec :
 * le message d'origine s'applique alors. Une cause n'est nommée que si elle fait **plus de
 * la moitié** des échecs ; sinon les causes sont mêlées, et on le dit sans
 * désigner notre code. Une cause **neutre** (403 sans défi, 404) ne désigne jamais
 * le site : elle cite les codes reçus et renvoie vers le code du provider.
 */
function causeEchecs(echecs, fichier) {
  // null : non mesuré. Rien à en déduire, le message d'origine reste.
  if (echecs === null || echecs === undefined || typeof echecs !== 'object') return null;
  const parCause = { limitation: 0, defi: 0, panne: 0, reseau: 0, neutre: 0 };
  const parHote = { limitation: {}, defi: {}, panne: {}, reseau: {}, neutre: {} };
  const parStatut = {};
  let total = 0;
  let autres = 0;
  for (const [hote, statuts] of Object.entries(echecs)) {
    for (const [statut, brut] of Object.entries(statuts ?? {})) {
      const n = Number(brut) || 0;
      if (n <= 0) continue;
      total += n;
      const cause = CAUSE_PAR_STATUT[statut];
      if (!cause) {
        autres += n;
        continue;
      }
      parCause[cause] += n;
      parHote[cause][hote] = (parHote[cause][hote] ?? 0) + n;
      if (cause === 'neutre') parStatut[statut] = (parStatut[statut] ?? 0) + n;
    }
  }
  if (total === 0) return null;

  // Ordre d'égalité sans objet : une cause seule peut dépasser la moitié.
  const [cause, n] = Object.entries(parCause).sort((a, b) => b[1] - a[1])[0];
  if (n * 2 > total) {
    const [hote] = Object.entries(parHote[cause]).sort((a, b) => b[1] - a[1])[0] ?? [];
    const surtout = hote ? `, surtout ${hote}` : '';
    if (cause === 'neutre') {
      const codes = Object.entries(parStatut).map(([s, k]) => `HTTP ${s} : ${k}`).join(', ');
      return MESSAGE_NEUTRE(`${codes}, sur ${total} échec(s)${surtout}`, fichier);
    }
    if (cause === 'reseau') {
      return MESSAGE_RESEAU(`${LIBELLE_CAUSE[cause]} : ${n} échec(s) sur ${total}${surtout}`, fichier);
    }
    return MESSAGE_CAUSE[cause](`${LIBELLE_CAUSE[cause]} : ${n} échec(s) sur ${total}${surtout}`);
  }
  const details = [];
  for (const [c, k] of Object.entries(parCause)) {
    if (k <= 0) continue;
    if (c === 'neutre') {
      for (const [s, m] of Object.entries(parStatut)) details.push(`HTTP ${s} : ${m}`);
    } else {
      details.push(`${LIBELLE_CAUSE[c]} : ${k}`);
    }
  }
  if (autres > 0) details.push(`autres : ${autres}`);
  return `échecs de causes mêlées, aucune dominante (${details.join(', ')}) : à lire sur le site avant toute release`;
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
    const page = `le site répond (${ok.origin}, HTTP ${ok.code})`;
    // L'accueil répond : on cherche ce que disent les pages de contenu avant d'accuser notre code.
    const cause = causeEchecs(instantane.providers?.find((x) => x.name === nom)?.echecs, fichier);
    if (cause) return `${page} : ${cause}`;
    return `${page} : le code du provider est à corriger, ${fichier} → release de l'app`;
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

/**
 * Vrai quand la sonde a vu **toutes** les pages testées d'un hébergeur répondre
 * en 5xx (Cloudflare 52x compris) sans rien résoudre : c'est son serveur qui
 * est en panne, pas notre extracteur. Un relevé ancien, sans `pageDown`, rend
 * faux : on ne devine pas une panne.
 */
function hebergeurEnPanneChezLui(h) {
  return Boolean(h) && h.resolved === 0 && h.tested > 0 && h.pageDown === h.tested;
}

/** L'hébergeur d'une entrée de couverture (`vidzy.org`, `strm8.uqload.vc`), s'il est dans le relevé. */
function hebergeurDuDomaine(domaine, instantane) {
  const morceaux = String(domaine).toLowerCase().split('.');
  return (instantane?.hosters ?? []).find((h) => morceaux.includes(String(h.name).toLowerCase())) ?? null;
}

/** Un défi Cloudflare, toutes pages touchées : un contrôle d'accès, rien à corriger chez nous. */
const MSG_DEFI = "défi Cloudflare (contrôle d'accès) : protégé, rien à corriger, pas de release";
const MSG_SUPPRIME = "fichier supprimé chez l'hébergeur : lien mort côté catalogue, rien à corriger, pas de release";

const PANNE_CHEZ_LUI =
  "serveur de l'hébergeur en panne (ses pages répondent 5xx) : rien à corriger chez nous, attendre son retour (pas de release)";

function diagnosticCouverture(b, fichiers, instantane) {
  if (b.alive) return 'de nouveau lu par nos extracteurs';
  if (hebergeurEnPanneChezLui(hebergeurDuDomaine(b.name, instantane))) return PANNE_CHEZ_LUI;
  const cause = b.echecs > 0
    ? 'extracteur revendiqué qui échoue'
    : 'plus aucun extracteur ne le revendique ni ne le renifle';
  const nom = String(b.name).split('.')[0];
  return `hébergeur servi par nos catalogues qu'on ne lit plus (${cause}) : ${refFichier(nom, 'Extractor', 'hébergeur', fichiers)} → release de l'app`;
}

/**
 * La piste d'une bascule : ce qu'il faut faire, en une ligne.
 *
 * Un retour en vie n'appelle pas d'action, sauf pour un hébergeur inscrit dans
 * `UNSUPPORTED_HOSTERS` : c'est le signe qu'il faut l'en retirer.
 */
function diagnostique(b, instantane, fichiers = [], connus = SANS_CONNAISSANCES) {
  if (b.kind === 'redondance') return diagnosticRedondance(b);
  if (b.kind === 'couverture') return diagnosticCouverture(b, fichiers, instantane);
  if (b.alive) {
    return b.kind === 'hébergeur' && estListeNonPris(b.name, connus)
      ? `piste : retirer « ${b.name} » de UNSUPPORTED_HOSTERS`
      : '';
  }
  if (b.kind === 'hébergeur') {
    const h = (instantane?.hosters ?? []).find((x) => x.name === b.name);
    if (h && defiSeul(h)) return MSG_DEFI;
    if (h && supprimeSeul(h)) return MSG_SUPPRIME;
    if (b.etat === 'protege') {
      return "contrôle d'accès documenté : protégé, rien à corriger tant que le contrôle est en place";
    }
    if (hebergeurEnPanneChezLui(h)) return PANNE_CHEZ_LUI;
    // Un défi mêlé à une vraie erreur : on le dit, sans le compter parmi les erreurs.
    const defis = Number(h?.challenged ?? 0);
    const note = defis > 0 ? ` (${defis} page(s) sous défi Cloudflare, non comptées)` : '';
    return `extracteur à vérifier : ${refFichier(b.name, 'Extractor', 'hébergeur', fichiers)}${note} → release de l'app`;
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
function evenementsDe(hist, i, fichiers = [], connus = SANS_CONNAISSANCES) {
  const instantane = hist[i];
  if (!instantane) return [];
  const bascules = compare(reference(hist, i), instantane, connus).map((brut) => {
    // Un hébergeur qui bascule porte son état : « protégé » n'est pas « tombé ».
    const b = brut.kind === 'hébergeur'
      ? {
        ...brut,
        etat: etatHebergeur(
          (instantane.hosters ?? []).find((h) => h.name === brut.name) ?? brut,
          hist.slice(0, i),
          connus,
        ),
      }
      : brut;
    return { type: 'bascule', at: instantane.at, ...b, action: diagnostique(b, instantane, fichiers, connus) };
  });
  const redirections = nouvellesRedirections(hist.slice(0, i), instantane)
    .map((r) => ({ at: instantane.at, ...r }));
  return [...bascules, ...redirections];
}

/** Tous les événements de l'historique, le plus récent d'abord. */
function evenements(hist, fichiers = [], connus = SANS_CONNAISSANCES) {
  const sortie = [];
  for (let i = 1; i < hist.length; i++) sortie.push(...evenementsDe(hist, i, fichiers, connus));
  return sortie.reverse();
}

// ── Ce qui mérite une notification ─────────────────────────────────────────

/** Une bascule vers le bas (tombé ou protégé) : seul ce qui tombe notifie. */
function estChute(e) {
  return e.type === 'bascule' && e.alive === false;
}

function cleBascule(e) {
  return `${e.kind}|${e.name}`;
}

/**
 * Une perte de redondance due seulement à des catalogues retirés du code (absents
 * du relevé) : c'est une décision, pas une panne. Le premier relevé après le
 * retrait d'un provider annonçait sinon « catalogue perdu » sur chaque titre.
 */
function catalogueRetire(e, instantane) {
  if (e.kind !== 'redondance' || !Array.isArray(e.perdus) || !e.perdus.length) return false;
  const presents = new Set((instantane?.providers ?? []).map((x) => x.name));
  return e.perdus.every((c) => !presents.has(c));
}

/**
 * Les chutes à notifier au relevé `hist[i]` : celles apparues au relevé
 * précédent **et toujours là** maintenant. Une chute isolée (un catalogue qui
 * ne répond pas une heure puis revient) ne notifie rien ; une panne réelle
 * notifie une fois, un relevé plus tard, puis plus jamais tant qu'elle dure
 * (elle n'est plus une bascule). Les retours et les redirections restent sur le
 * tableau de bord, sans message.
 */
function chutesConfirmees(hist, i, fichiers = [], connus = SANS_CONNAISSANCES) {
  if (i < 2 || !hist[i] || !hist[i - 1]) return [];
  const candidates = evenementsDe(hist, i - 1, fichiers, connus)
    .filter(estChute)
    .filter((e) => !catalogueRetire(e, hist[i - 1]));
  if (!candidates.length) return [];
  const toujours = new Set(
    compare(reference(hist, i - 1), hist[i], connus).filter((b) => b.alive === false).map(cleBascule),
  );
  return candidates.filter((e) => toujours.has(cleBascule(e)));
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
function composeAlerte(evts, instantane, connus = SANS_CONNAISSANCES) {
  if (!evts.length) return null;
  const tombes = evts.filter((e) => e.type === 'bascule' && !e.alive && e.etat !== 'protege');
  const proteges = evts.filter((e) => e.type === 'bascule' && !e.alive && e.etat === 'protege');
  const revenus = evts.filter((e) => e.type === 'bascule' && e.alive);
  const redirections = evts.filter((e) => e.type === 'redirection');

  const lignes = [];
  if (tombes.length) {
    lignes.push('🔴 **Tombé**');
    for (const e of tombes) lignes.push(`• ${libelle(e)} (${e.kind}) : ${e.action}`);
  }
  if (proteges.length) {
    lignes.push('🔒 **Protégé**');
    for (const e of proteges) lignes.push(`• ${libelle(e)} (${e.kind}) : ${e.action}`);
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
  if (instantane.hostercoverage) lignes.push(`Hébergeurs servis non lus : **${manquants.length}**`);
  // Un fichier supprimé chez l'hébergeur n'est jamais une panne : on le dit, sans rien en faire.
  const supprimes = (instantane.hostercoverage ?? []).filter(supprimeSeulCouverture);
  if (supprimes.length) {
    lignes.push(`🗑 Fichiers supprimés chez l'hébergeur (${supprimes.map((h) => h.name).join(', ')}) : liens morts côté catalogue, rien à corriger, pas de release`);
  }
  // Le total ne compte que les hébergeurs pris en charge : un hébergeur sans extracteur n'est pas une panne.
  const pris = instantane.hosters.filter((h) => priseEnCharge(h, connus) !== false && h.gated !== true && !defiSeul(h) && !supprimeSeul(h));
  const vivants = pris.filter((h) => h.alive).length;
  lignes.push(`Hébergeurs vivants : **${vivants}/${pris.length}** (pris en charge)`);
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
  defiSeul,
  defiSeulCouverture,
  supprimeSeulCouverture,
  supprimeSeul,
  MSG_DEFI,
  MSG_SUPPRIME,
  ETATS_HEBERGEUR,
  etatHebergeur,
  priseEnCharge,
  classeHebergeurs,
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
  catalogueRetire,
  hebergeurEnPanneChezLui,
  chutesConfirmees,
  tronque,
};
