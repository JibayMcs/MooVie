#!/usr/bin/env bash
# build-and-push.sh : construit l'image du tableau de bord pour linux/arm64 et
# l'exporte en tar, pour une copie par ssh vers le Raspberry Pi. Sans registre.
#
# À lancer sur le poste de développement (x86_64), depuis n'importe où :
#
#   tools/dashboard/deploy/build-and-push.sh [--skip-bundle] [--out FICHIER]
#
# Étapes : ./gradlew :app:probeBundle (compilation et paquet des sondes, sans
# aucun test), assemblage d'un contexte de construction temporaire, docker
# buildx pour la plateforme cible, docker save vers le tar.
#
# Variables d'environnement :
#   PLATFORM  plateforme cible (défaut : linux/arm64). linux/amd64 pour un essai
#             local sur le poste de développement.
#   OUT       fichier tar produit (défaut : app/build/dashboard-image/moovie-dashboard-arm64.tar)
#
# Options :
#   --skip-bundle  réutilise app/build/probe-bundle tel quel (pas de Gradle).
#   --out FICHIER  équivalent de OUT.
#
# Le script ne copie rien vers le Pi : voir README.md pour le transfert.

set -euo pipefail

erreur() {
  echo "build-and-push.sh : $*" >&2
  exit 1
}

DEPLOIEMENT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RACINE="$(cd "$DEPLOIEMENT/../../.." && pwd)"
PLATFORM="${PLATFORM:-linux/arm64}"
OUT="${OUT:-$RACINE/app/build/dashboard-image/moovie-dashboard-arm64.tar}"
AVEC_BUNDLE=1

while [ $# -gt 0 ]; do
  case "$1" in
    --skip-bundle) AVEC_BUNDLE=0 ;;
    --out)
      [ $# -ge 2 ] || erreur "--out attend un fichier"
      OUT="$2"
      shift
      ;;
    *) erreur "option inconnue : $1" ;;
  esac
  shift
done

command -v docker >/dev/null 2>&1 || erreur "docker introuvable"
docker buildx version >/dev/null 2>&1 || erreur "docker buildx introuvable"
docker info >/dev/null 2>&1 || erreur "le démon Docker ne répond pas"

if [ "$AVEC_BUNDLE" -eq 1 ]; then
  (cd "$RACINE" && ./gradlew :app:probeBundle)
fi

BUNDLE="$RACINE/app/build/probe-bundle"
[ -x "$BUNDLE/run-probes.sh" ] || erreur "paquet des sondes absent ou non exécutable : $BUNDLE (lancer sans --skip-bundle)"

# Contexte de construction : une copie propre, reconstruite à chaque fois.
# Rien d'autre que le strict nécessaire n'y entre : ni config.json, ni tests,
# ni app/ en entier (le contexte serait énorme et le secret éventuel partirait).
CONTEXTE="$(mktemp -d "${TMPDIR:-/tmp}/moovie-dashboard-ctx.XXXXXX")"
trap 'rm -rf "$CONTEXTE"' EXIT

SRC="$RACINE/tools/dashboard"
mkdir -p "$CONTEXTE/moovie/tools/dashboard" "$CONTEXTE/moovie/probe-bundle"
cp -p "$SRC/server.js" "$SRC/mcp.js" "$SRC/mcp-outils.js" "$SRC/diagnose.js" \
  "$SRC/package.json" "$CONTEXTE/moovie/tools/dashboard/"
cp -Rp "$SRC/lib" "$SRC/public" "$CONTEXTE/moovie/tools/dashboard/"
cp -p "$RACINE/tools/domains.json" "$CONTEXTE/moovie/tools/domains.json"
cp -Rp "$BUNDLE/." "$CONTEXTE/moovie/probe-bundle/"

# Les sources Kotlin que lit le diagnostic : les extracteurs et la liste
# UNSUPPORTED_HOSTERS. Sans elles, le tableau de bord ne saurait pas dire quels
# hébergeurs sont pris en charge.
PAQUET="app/src/commonMain/kotlin/fr/moovie/tv"
mkdir -p "$CONTEXTE/moovie/$PAQUET/data" "$CONTEXTE/moovie/$PAQUET/core/sources/usecase"
cp -Rp "$RACINE/$PAQUET/data/sources" "$CONTEXTE/moovie/$PAQUET/data/"
cp -p "$RACINE/$PAQUET/core/sources/usecase/HosterSupport.kt" \
  "$CONTEXTE/moovie/$PAQUET/core/sources/usecase/"

if [ -e "$CONTEXTE/moovie/tools/dashboard/config.json" ]; then
  erreur "config.json trouvé dans le contexte : refus"
fi

VERSION="$(git -C "$RACINE" rev-parse --short HEAD 2>/dev/null || echo inconnue)"

echo "Construction de moovie-dashboard pour $PLATFORM (révision $VERSION)"
docker buildx build \
  --platform "$PLATFORM" \
  --provenance=false \
  --sbom=false \
  --tag moovie-dashboard:latest \
  --tag "moovie-dashboard:$VERSION" \
  --file "$DEPLOIEMENT/Dockerfile" \
  --load \
  "$CONTEXTE"

ARCHI="$(docker image inspect --format '{{.Architecture}}' moovie-dashboard:latest)"
ATTENDU="${PLATFORM#linux/}"
[ "$ARCHI" = "$ATTENDU" ] || erreur "architecture de l'image : $ARCHI, attendu $ATTENDU"

mkdir -p "$(dirname "$OUT")"
docker save -o "$OUT" moovie-dashboard:latest
sha256sum "$OUT" > "$OUT.sha256"

echo
echo "Image exportée : $OUT ($ARCHI)"
echo "Somme de contrôle : $OUT.sha256"
echo
echo "Copie vers le Pi, sans fichier intermédiaire :"
echo "  ssh hsh-pi 'docker load' < \"$OUT\""
echo "Puis la mise en service : voir deploy/README.md, section « Launch »."
