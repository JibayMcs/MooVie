# syntax=docker/dockerfile:1
#
# Tableau de bord des sources, image linux/arm64 pour le Raspberry Pi 5.
# Construction, transfert et lancement : voir README.md, dans ce dossier.
#
# Contenu : un JRE 21 (pour les sondes), Node 24 (pour le serveur), le paquet
# des sondes, tools/dashboard, tools/domains.json et les sources Kotlin des
# extracteurs (lues par le diagnostic). Aucun secret et aucun
# config.json : tout se règle par variables d'environnement (voir le compose).
#
# Les images de base sont épinglées par condensat (digest) : une même source
# redonne la même base. Pour les mettre à jour, voir README.md.

ARG JRE_IMAGE=eclipse-temurin:21-jre@sha256:deee19a121792ea973a52def16ed7c845f981a594df0d6a2720023b0d1ea256b
ARG NODE_IMAGE=node:24-bookworm-slim@sha256:f3690d9da7fcdea20facb2f14f08cbd0f6e442164d8b4bae44f11e850597b48f

# Node 24 seul : le binaire officiel est lié à une glibc plus ancienne que celle
# de la base Ubuntu du JRE, il s'y exécute donc. Pas de RUN dans cet étage.
FROM ${NODE_IMAGE} AS node

# Le dossier des données appartient à l'utilisateur non root. Ce RUN tourne sur
# la machine de construction (pas d'émulation pour une cible arm64).
FROM --platform=$BUILDPLATFORM ${JRE_IMAGE} AS prepare
RUN install -d -o 10001 -g 10001 -m 0750 /data

FROM ${JRE_IMAGE}

# Aucun ENV de secret. Les valeurs par défaut décrivent le conteneur ; le compose
# et le fichier d'environnement hors dépôt les complètent.
ENV HOME=/tmp \
    MOOVIE_SOURCES_HOST=0.0.0.0 \
    MOOVIE_SOURCES_PORT=7788 \
    MOOVIE_SOURCES_RUNNER=bundle \
    MOOVIE_SOURCES_BUNDLE_DIR=/opt/moovie/probe-bundle \
    MOOVIE_SOURCES_DATA_DIR=/data \
    MOOVIE_SOURCES_REQUIRE_CF_ACCESS=1 \
    JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=50

COPY --from=node /usr/local/bin/node /usr/local/bin/node

# Code et paquet des sondes : propriété de root, lisibles, pas modifiables par
# l'application. Seul /data est inscriptible.
COPY moovie/tools/domains.json /opt/moovie/tools/domains.json
COPY moovie/tools/dashboard /opt/moovie/tools/dashboard
COPY moovie/probe-bundle /opt/moovie/probe-bundle
COPY moovie/app /opt/moovie/app
COPY --from=prepare --chown=10001:10001 /data /data

WORKDIR /opt/moovie

# Le serveur écoute sur 0.0.0.0 dans le conteneur. Aucun port n'est publié :
# seul cloudflared, sur le réseau moovie-net, l'atteint.
HEALTHCHECK --interval=60s --timeout=10s --start-period=30s --retries=3 \
  CMD node -e "fetch('http://127.0.0.1:${MOOVIE_SOURCES_PORT:-7788}/healthz').then((r) => process.exit(r.ok ? 0 : 1), () => process.exit(1))"

USER 10001:10001

ENTRYPOINT ["node", "/opt/moovie/tools/dashboard/server.js"]
