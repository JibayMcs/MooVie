#!/usr/bin/env bash
# run-probes.sh : lance les sondes de Moo-vie avec `java` seul, sans Gradle.
#
# Ce script vit dans le paquet produit par `./gradlew :app:probeBundle`
# (app/build/probe-bundle/). Il n'a besoin que d'une JVM 17 ou plus.
#
# Usage :
#   ./run-probes.sh [options] <Sonde> [<Sonde>...]
#   ./run-probes.sh --list
#
# Une sonde se désigne par son nom simple (QuickCoverageProbeTest) ou par son
# nom complet. Toutes les sondes passées sont lancées dans une seule JVM.
#
# Options :
#   -Dcle=valeur    propriété système transmise à la JVM (moovie.report,
#                   moovie.tmdb, moovie.stream…). Relayée telle quelle.
#   --report DIR    raccourci pour -Dmoovie.report=DIR. DIR est résolu depuis
#                   le répertoire courant, puis créé s'il n'existe pas.
#   --repo DIR      racine du dépôt où lancer les sondes (défaut : répertoire
#                   courant). DomainHealthProbeTest y lit tools/domains.json,
#                   qu'il cherche en remontant depuis ce répertoire.
#   --java CHEMIN   binaire java à utiliser (défaut : $JAVA, sinon java du PATH).
#   --list          liste les sondes disponibles, puis quitte.
#   --              sépare les sondes des propriétés JVM : tout ce qui suit
#                   doit être une option -Dcle=valeur (le tableau de bord
#                   l'emploie ainsi).
#   -h, --help      affiche cette aide.
#
# Sans -Dmoovie.probe fourni, le script passe -Dmoovie.probe=1 : sans cette
# propriété, les sondes se taisent et n'écrivent rien.
#
# Exemple :
#   ./run-probes.sh --report ~/releves --repo ~/moo-vie \
#       QuickCoverageProbeTest DomainHealthProbeTest
#
# Code de sortie : celui de JUnit (0 si toutes les sondes passent), 2 pour une
# erreur d'utilisation.

set -euo pipefail

BUNDLE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CLASSES_MAIN="$BUNDLE/classes/main"
CLASSES_TEST="$BUNDLE/classes/test"
LIB="$BUNDLE/lib"

# Lanceur : JUnit 4 (kotlin("test") résout sur kotlin-test-junit), déjà présent
# dans lib/ avec ses dépendances. Aucun outil supplémentaire à télécharger.
LAUNCHER="org.junit.runner.JUnitCore"

usage() {
    # L'aide est le bloc de commentaires en tête de ce fichier.
    awk 'NR > 1 && /^#/ { sub(/^# ?/, ""); print; next } NR > 1 { exit }' "${BASH_SOURCE[0]}"
}

erreur() {
    echo "run-probes.sh : $*" >&2
    exit 2
}

# Nom simple ou complet -> RESOLU, nom complet de la classe de test.
# Pas de $(...) ici : une erreur doit arrêter le script, pas un sous-shell.
resoudre() {
    local nom="$1"
    if [[ "$nom" == *.* ]]; then
        RESOLU="$nom"
        return
    fi
    local trouves=()
    while IFS= read -r ligne; do
        trouves+=("$ligne")
    done < <(cd "$CLASSES_TEST" && find . -name "$nom.class" -not -name '*$*' | sed 's|^\./||')
    case "${#trouves[@]}" in
        0) erreur "sonde introuvable : $nom (voir --list)" ;;
        1) ;;
        *) erreur "nom ambigu : $nom (${trouves[*]}); donnez le nom complet" ;;
    esac
    local chemin="${trouves[0]%.class}"
    RESOLU="${chemin//\//.}"
}

lister() {
    (cd "$CLASSES_TEST" && find . -name '*Probe*Test.class' -not -name '*$*' | sed 's|^\./||; s|\.class$||; s|/|.|g' | sort)
}

RAPPORT=""
REPO=""
JAVA_BIN="${JAVA:-java}"
OPTIONS_JVM=()
SONDES=()
APRES_SEPARATEUR=0

while [[ $# -gt 0 ]]; do
    if [[ $APRES_SEPARATEUR -eq 1 ]]; then
        case "$1" in
            -D*) OPTIONS_JVM+=("$1"); shift; continue ;;
            *) erreur "après -- : seules les propriétés -Dcle=valeur sont acceptées ($1)" ;;
        esac
    fi
    case "$1" in
        --) APRES_SEPARATEUR=1; shift ;;
        -h|--help) usage; exit 0 ;;
        --list)
            [[ -d "$CLASSES_TEST" ]] || erreur "paquet incomplet : $CLASSES_TEST absent"
            lister
            exit 0
            ;;
        --report)
            [[ $# -ge 2 ]] || erreur "--report attend un dossier"
            RAPPORT="$2"; shift 2 ;;
        --repo)
            [[ $# -ge 2 ]] || erreur "--repo attend un dossier"
            REPO="$2"; shift 2 ;;
        --java)
            [[ $# -ge 2 ]] || erreur "--java attend un chemin"
            JAVA_BIN="$2"; shift 2 ;;
        -D*)
            OPTIONS_JVM+=("$1"); shift ;;
        -*)
            erreur "option inconnue : $1 (voir --help)" ;;
        *)
            SONDES+=("$1"); shift ;;
    esac
done

[[ -d "$CLASSES_TEST" && -d "$LIB" ]] || erreur "paquet incomplet : relancez ./gradlew :app:probeBundle"
[[ ${#SONDES[@]} -gt 0 ]] || { usage; exit 2; }
command -v "$JAVA_BIN" >/dev/null 2>&1 || erreur "java introuvable : $JAVA_BIN (JVM 17 ou plus requise)"

# Les chemins relatifs se résolvent depuis l'endroit où l'on tape la commande,
# pas depuis le répertoire où la JVM tourne (le dépôt, voir --repo).
ORIGINE="$PWD"
if [[ -n "$RAPPORT" ]]; then
    mkdir -p "$RAPPORT"
    RAPPORT="$(cd "$RAPPORT" && pwd)"
    OPTIONS_JVM+=("-Dmoovie.report=$RAPPORT")
fi

# -Dmoovie.probe=1 par défaut ; une valeur fournie explicitement l'emporte.
SONDE_ACTIVEE=0
if [[ ${#OPTIONS_JVM[@]} -gt 0 ]]; then
    for option in "${OPTIONS_JVM[@]}"; do
        [[ "$option" == -Dmoovie.probe=* ]] && SONDE_ACTIVEE=1
    done
fi
[[ $SONDE_ACTIVEE -eq 1 ]] || OPTIONS_JVM+=("-Dmoovie.probe=1")

# Un --repo relatif se résout depuis l'origine, comme --report.
if [[ -n "$REPO" ]]; then
    [[ -d "$REPO" ]] || erreur "dépôt introuvable : $REPO"
    REPO="$(cd "$REPO" && pwd)"
else
    REPO="$ORIGINE"
fi

CLASSES_A_LANCER=()
for s in "${SONDES[@]}"; do
    resoudre "$s"
    CLASSES_A_LANCER+=("$RESOLU")
done

CLASSPATH="$CLASSES_TEST:$CLASSES_MAIN:$LIB/*"

echo "[sondes] JVM : $("$JAVA_BIN" -version 2>&1 | head -n 1)"
echo "[sondes] dépôt : $REPO"
[[ -n "$RAPPORT" ]] && echo "[sondes] rapports : $RAPPORT"

cd "$REPO"
exec "$JAVA_BIN" "${OPTIONS_JVM[@]+"${OPTIONS_JVM[@]}"}" -cp "$CLASSPATH" "$LAUNCHER" "${CLASSES_A_LANCER[@]}"
