'use strict';

// Validation stricte des paramètres des outils MCP.
//
// Un seul schéma décrit chaque outil : il sert à valider les arguments reçus
// et à produire le `inputSchema` annoncé dans tools/list. Les deux ne peuvent
// donc pas diverger. Règles communes : clé inconnue refusée, type strict (un
// « 31917 » en chaîne n'est pas un entier), bornes explicites, aucun caractère
// de contrôle dans un texte qui finira sur une ligne de commande ou un fichier.

const CONTROLE = /[\u0000-\u001f\u007f-\u009f]/;
const URL_MAX = 2048;

class ParamInvalide extends Error {
  constructor(message) {
    super(message);
    this.name = 'ParamInvalide';
  }
}

const entier = (min, max, description) => ({ type: 'entier', min, max, description });
const texte = (min, max, description) => ({ type: 'texte', min, max, description });
const choix = (valeurs, description) => ({ type: 'choix', valeurs, description });
const url = (description) => ({ type: 'url', description });
const liste = (element, min, max, description, { unique = false } = {}) =>
  ({ type: 'liste', element, min, max, unique, description });
/** Un objet. `champs` : nom → spec, avec `requis` et éventuellement `defaut`. */
const objet = (champs) => ({ type: 'objet', champs });
/** Un champ optionnel : même spec, marquée non requise. */
const optionnel = (spec) => ({ ...spec, requis: false });
const requis = (spec) => ({ ...spec, requis: true });

function valeurDe(spec, v, chemin) {
  switch (spec.type) {
    case 'entier': {
      if (!Number.isSafeInteger(v) || v < spec.min || v > spec.max) {
        throw new ParamInvalide(`${chemin} : entier entre ${spec.min} et ${spec.max} attendu`);
      }
      return v;
    }
    case 'texte': {
      if (typeof v !== 'string') throw new ParamInvalide(`${chemin} : chaîne attendue`);
      const propre = v.trim();
      const longueur = [...propre].length;
      if (longueur < spec.min || longueur > spec.max) {
        throw new ParamInvalide(`${chemin} : entre ${spec.min} et ${spec.max} caractères attendus`);
      }
      if (CONTROLE.test(propre)) throw new ParamInvalide(`${chemin} : caractère de contrôle refusé`);
      return propre;
    }
    case 'choix': {
      if (!spec.valeurs.includes(v)) {
        throw new ParamInvalide(`${chemin} : une de ${spec.valeurs.map((x) => `« ${x} »`).join(', ')} attendue`);
      }
      return v;
    }
    case 'url': {
      if (typeof v !== 'string') throw new ParamInvalide(`${chemin} : URL attendue`);
      if (v.length > URL_MAX) throw new ParamInvalide(`${chemin} : URL de plus de ${URL_MAX} caractères`);
      if (/\s/.test(v) || CONTROLE.test(v)) throw new ParamInvalide(`${chemin} : espace ou caractère de contrôle dans l'URL`);
      let u;
      try {
        u = new URL(v);
      } catch {
        throw new ParamInvalide(`${chemin} : URL mal formée`);
      }
      if (u.protocol !== 'https:') throw new ParamInvalide(`${chemin} : seules les URL https sont acceptées`);
      if (u.username || u.password) throw new ParamInvalide(`${chemin} : URL avec identifiants refusée`);
      if (!u.hostname) throw new ParamInvalide(`${chemin} : hôte manquant`);
      return v;
    }
    case 'liste': {
      if (!Array.isArray(v)) throw new ParamInvalide(`${chemin} : tableau attendu`);
      if (v.length < spec.min || v.length > spec.max) {
        throw new ParamInvalide(`${chemin} : entre ${spec.min} et ${spec.max} éléments attendus`);
      }
      const sortie = v.map((x, i) => valeurDe(spec.element, x, `${chemin}[${i}]`));
      if (spec.unique && new Set(sortie).size !== sortie.length) {
        throw new ParamInvalide(`${chemin} : valeurs en double refusées`);
      }
      return sortie;
    }
    case 'objet':
      return valideObjet(spec, v, chemin);
    default:
      throw new Error(`type de schéma inconnu : ${spec.type}`);
  }
}

function valideObjet(spec, v, chemin) {
  if (v === undefined) v = {};
  if (v === null || typeof v !== 'object' || Array.isArray(v)) {
    throw new ParamInvalide(`${chemin || 'arguments'} : objet attendu`);
  }
  for (const cle of Object.keys(v)) {
    if (!(cle in spec.champs)) {
      throw new ParamInvalide(`${chemin ? chemin + '.' : ''}${cle} : propriété inconnue`);
    }
  }
  const sortie = {};
  for (const [cle, s] of Object.entries(spec.champs)) {
    const nom = chemin ? `${chemin}.${cle}` : cle;
    if (v[cle] === undefined) {
      if (s.requis) throw new ParamInvalide(`${nom} : paramètre requis`);
      continue;
    }
    sortie[cle] = valeurDe(s, v[cle], nom);
  }
  return sortie;
}

/** Valide `args` selon `schema` (un objet). Rend les valeurs normalisées. */
function valide(schema, args) {
  return valideObjet(schema, args, '');
}

/** Le JSON Schema correspondant, tel qu'annoncé dans tools/list. */
function enJsonSchema(spec) {
  const avec = (o) => (spec.description ? { description: spec.description, ...o } : o);
  switch (spec.type) {
    case 'entier':
      return avec({ type: 'integer', minimum: spec.min, maximum: spec.max });
    case 'texte':
      return avec({ type: 'string', minLength: spec.min, maxLength: spec.max });
    case 'choix':
      return avec({ type: 'string', enum: spec.valeurs });
    case 'url':
      return avec({ type: 'string', format: 'uri', maxLength: URL_MAX, pattern: '^https://' });
    case 'liste':
      return avec({
        type: 'array',
        items: enJsonSchema(spec.element),
        minItems: spec.min,
        maxItems: spec.max,
        uniqueItems: spec.unique,
      });
    case 'objet': {
      const propriétés = {};
      const requises = [];
      for (const [cle, s] of Object.entries(spec.champs)) {
        propriétés[cle] = enJsonSchema(s);
        if (s.requis) requises.push(cle);
      }
      return { type: 'object', properties: propriétés, required: requises, additionalProperties: false };
    }
    default:
      throw new Error(`type de schéma inconnu : ${spec.type}`);
  }
}

module.exports = {
  ParamInvalide,
  entier,
  texte,
  choix,
  url,
  liste,
  objet,
  optionnel,
  requis,
  valide,
  enJsonSchema,
};
