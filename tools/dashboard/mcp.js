'use strict';

// Le protocole MCP côté serveur, sans dépendance : JSON-RPC 2.0 sur le
// transport Streamable HTTP, en mode sans session. Ce module ne connaît ni HTTP
// ni les sondes : il reçoit un message, appelle la liste d'outils, rend la
// réponse (ou rien, pour une notification). Le HTTP est dans server.js.
//
// Ce qui est implémenté : initialize, notifications/*, ping, tools/list,
// tools/call. Les lots (tableaux JSON-RPC) sont acceptés, comme dans la
// révision 2025-03-26 ; la révision 2025-06-18 les a retirés, mais une réponse
// à un lot ne gêne aucun client qui n'en envoie pas.

const { ParamInvalide, enJsonSchema, valide } = require('./lib/parametres.js');

/** Révisions du protocole acceptées ; la première est proposée si le client en demande une autre. */
const VERSIONS = ['2025-06-18', '2025-03-26'];

const ERREUR = Object.freeze({
  requete: -32600,
  methode: -32601,
  params: -32602,
  interne: -32603,
  parse: -32700,
});

class ErreurRpc extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

function erreur(id, code, message) {
  return { jsonrpc: '2.0', id, error: { code, message } };
}

function resultat(id, result) {
  return { jsonrpc: '2.0', id, result };
}

/**
 * Un outil. `schema` décrit ses paramètres (lib/parametres.js) ; `execute`
 * reçoit les arguments validés et rend un objet, sérialisé en JSON dans la
 * réponse. Toute exception de `execute` devient une réponse `isError`.
 *
 * @typedef {object} Outil
 * @property {string} name
 * @property {string} description
 * @property {object} schema
 * @property {(args: object) => Promise<object> | object} execute
 * @property {(args: object) => object} [valideArgs] validation complémentaire
 */

/** L'outil déclaré tel que tools/list l'annonce. */
function decritOutil(o) {
  return { name: o.name, description: o.description, inputSchema: enJsonSchema(o.schema) };
}

function contenuTexte(objet, estErreur) {
  const sortie = {
    content: [{ type: 'text', text: JSON.stringify(objet, null, 2) }],
  };
  if (estErreur) sortie.isError = true;
  return sortie;
}

async function appelleOutil(params, outils) {
  if (!params || typeof params.name !== 'string') {
    throw new ErreurRpc(ERREUR.params, 'tools/call : nom de l\'outil attendu');
  }
  const outil = outils.find((o) => o.name === params.name);
  if (!outil) throw new ErreurRpc(ERREUR.params, `outil inconnu : ${params.name}`);

  let args;
  try {
    args = valide(outil.schema, params.arguments ?? {});
    if (outil.valideArgs) args = outil.valideArgs(args);
  } catch (e) {
    if (e instanceof ParamInvalide) throw new ErreurRpc(ERREUR.params, e.message);
    throw e;
  }

  try {
    const objet = await outil.execute(args);
    return contenuTexte(objet, false);
  } catch (e) {
    // Échec d'exécution (sonde occupée, sonde en erreur…) : ce n'est pas un
    // défaut du protocole, l'appel est bien formé. On le dit à l'appelant.
    return contenuTexte({ error: e.message }, true);
  }
}

/** Traite un message JSON-RPC. Rend la réponse, ou `null` s'il n'y en a pas à envoyer. */
async function traiteMessage(msg, { outils, info }) {
  if (!msg || typeof msg !== 'object' || Array.isArray(msg)
    || msg.jsonrpc !== '2.0' || typeof msg.method !== 'string') {
    // `in` lève sur un primitif (une chaîne JSON, par exemple) : on teste le type d'abord.
    const id = msg && typeof msg === 'object' && !Array.isArray(msg) && 'id' in msg ? msg.id : null;
    return erreur(id, ERREUR.requete, 'requête JSON-RPC invalide');
  }
  const estNotification = !('id' in msg);
  const id = msg.id ?? null;

  try {
    let result;
    switch (msg.method) {
      case 'initialize': {
        const demandee = msg.params?.protocolVersion;
        result = {
          protocolVersion: VERSIONS.includes(demandee) ? demandee : VERSIONS[0],
          capabilities: { tools: { listChanged: false } },
          serverInfo: info,
        };
        break;
      }
      case 'ping':
        result = {};
        break;
      case 'tools/list':
        result = { tools: outils.map(decritOutil) };
        break;
      case 'tools/call':
        result = await appelleOutil(msg.params, outils);
        break;
      default:
        if (msg.method.startsWith('notifications/')) return null;
        throw new ErreurRpc(ERREUR.methode, `méthode inconnue : ${msg.method}`);
    }
    if (estNotification) return null;
    return resultat(id, result);
  } catch (e) {
    if (estNotification) return null;
    if (e instanceof ErreurRpc) return erreur(id, e.code, e.message);
    return erreur(id, ERREUR.interne, 'erreur interne du serveur');
  }
}

/**
 * Point d'entrée : un message, ou un lot. Rend la réponse à renvoyer, ou
 * `null` quand il n'y a rien à renvoyer (notification seule).
 */
async function traiteMcp(corps, { outils, info }) {
  if (Array.isArray(corps)) {
    if (corps.length === 0) return erreur(null, ERREUR.requete, 'lot vide');
    const reponses = (await Promise.all(corps.map((m) => traiteMessage(m, { outils, info }))))
      .filter((r) => r !== null);
    return reponses.length ? reponses : null;
  }
  return traiteMessage(corps, { outils, info });
}

module.exports = { traiteMcp, VERSIONS, ERREUR, erreur };
