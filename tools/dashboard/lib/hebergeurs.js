'use strict';

// Ce que le code de l'application dit des hébergeurs, lu dans les sources
// Kotlin : ceux qui ont un extracteur, et ceux de UNSUPPORTED_HOSTERS.
//
// La sonde ne peut pas répondre seule : son champ `supported` dit si l'une des
// URL servies **pendant ce relevé** est revendiquée. Un alias de domaine inconnu
// suffit à le mettre à faux pour un hébergeur qui a pourtant son extracteur.

const fs = require('node:fs');
const path = require('node:path');

/** Le nom que déclare un extracteur. Les contrôles d'accès s'écrivent autrement. */
const DECLARATION = /override\s+val\s+hoster(?:\s*:\s*String)?\s*=\s*"([^"]+)"/g;

/** Les noms de `UNSUPPORTED_HOSTERS`, d'après le texte de HosterSupport.kt. */
function listeNonPrisEnCharge(source) {
  // Les commentaires partent d'abord : ils contiennent des parenthèses.
  const code = source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
  const bloc = /val\s+UNSUPPORTED_HOSTERS\b[^=]*=\s*setOf\(([^)]*)\)/.exec(code);
  return bloc ? [...bloc[1].matchAll(/"([^"]+)"/g)].map((m) => m[1].toLowerCase()) : [];
}

/**
 * Les connaissances tirées de `fichiers` (chemins relatifs à `racine`, tels que
 * les rend `listeFichiersKt`). Sources absentes ou illisibles : ensembles vides,
 * rien n'est deviné.
 *
 * @returns {{extracteurs: Set<string>, nonPris: Set<string>}}
 */
function connaissancesHebergeurs(racine, fichiers) {
  const lit = (f) => {
    try {
      return fs.readFileSync(path.join(racine, f), 'utf8');
    } catch {
      return '';
    }
  };
  const extracteurs = new Set();
  let nonPris = new Set();
  for (const f of fichiers) {
    if (/^app\/src\/[^/]*Test\//.test(f)) continue;
    if (path.basename(f) === 'HosterSupport.kt') nonPris = new Set(listeNonPrisEnCharge(lit(f)));
    if (!f.includes('/data/sources/')) continue;
    for (const m of lit(f).matchAll(DECLARATION)) extracteurs.add(m[1].toLowerCase());
  }
  return { extracteurs, nonPris };
}

module.exports = { connaissancesHebergeurs, listeNonPrisEnCharge };
