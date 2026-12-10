# Deploying the sources dashboard on the Raspberry Pi

The dashboard runs as one container on the Pi 5 (`hsh-pi`), next to the
`cloudflared` container that publishes it. The image is built on the development
machine (x86_64) for `linux/arm64`, exported to a tar file, and copied to the Pi
over ssh. There is no registry, and the container publishes no host port.

For what the dashboard does, see [`../README.md`](../README.md). This file covers
only the deployment.

## What is here

| File | Role |
|---|---|
| `Dockerfile` | the image: Node 24 and a JRE 21, the probe bundle, `tools/dashboard`, the extractor sources it reads, non-root |
| `docker-compose.yml` | the service on `moovie-net`, no port, limits, env file outside the repository |
| `dashboard.env.example` | template of the env file kept on the Pi, with no secret |
| `build-and-push.sh` | builds the probe bundle, then the arm64 image, then exports it to a tar |

The image contains no secret and no `config.json`. The Discord webhook lives only
in `/opt/moovie-sources/dashboard.env` on the Pi.

## Prerequisites

- **Development machine (x86_64)**: Docker with buildx, and the Android toolchain
  so that `./gradlew :app:probeBundle` works. The build compiles the probes but runs
  no test.
- **Raspberry Pi 5**: 64-bit Raspberry Pi OS with Docker, and the `cloudflared`
  stack already running on the Docker network `moovie-net`.
- The Pi needs no JDK, no Node and no Gradle: everything is inside the image.

## 1. Build the image

From the repository root:

```bash
tools/dashboard/deploy/build-and-push.sh
```

The script:

1. runs `./gradlew :app:probeBundle` (use `--skip-bundle` to reuse the last bundle);
2. copies into a temporary context only `tools/dashboard` (without tests, without
   `config.json`), `tools/domains.json`, the bundle and the Kotlin sources the
   diagnosis reads (`data/sources/` and `HosterSupport.kt`), and refuses to go on
   if a `config.json` appears there;
3. runs `docker buildx build --platform linux/arm64`;
4. checks that the image is `arm64`, then writes
   `app/build/dashboard-image/moovie-dashboard-arm64.tar` and its `.sha256`.

Two environment variables change the behaviour:

- `PLATFORM=linux/amd64` builds for the development machine, to test the image
  locally without an arm64 emulator;
- `OUT=/some/file.tar` changes the output file.

The base images are pinned by digest in the `Dockerfile` (`ARG JRE_IMAGE`,
`ARG NODE_IMAGE`). To refresh them, look up the new index digest, then update the
two `ARG` lines in one commit:

```bash
docker buildx imagetools inspect eclipse-temurin:21-jre | head -3
docker buildx imagetools inspect node:24-bookworm-slim | head -3
```

## 2. Copy the image to the Pi

Without an intermediate file on the Pi:

```bash
ssh hsh-pi 'docker load' < app/build/dashboard-image/moovie-dashboard-arm64.tar
```

Check the architecture on the Pi:

```bash
ssh hsh-pi "docker image inspect --format '{{.Architecture}}' moovie-dashboard:latest"
# arm64
```

## 3. Prepare the Pi (once)

Keep the configuration in `/opt/moovie-sources`, outside the repository:

```bash
ssh hsh-pi 'sudo install -d -m 0750 -o "$USER" /opt/moovie-sources'
scp tools/dashboard/deploy/docker-compose.yml hsh-pi:/opt/moovie-sources/
scp tools/dashboard/deploy/dashboard.env.example hsh-pi:/opt/moovie-sources/dashboard.env
ssh hsh-pi 'chmod 600 /opt/moovie-sources/dashboard.env'
```

Then edit `/opt/moovie-sources/dashboard.env` on the Pi:

- `MOOVIE_SOURCES_WEBHOOK_URL`: the Discord webhook. It is a secret: it is never
  printed by the API, and it must not be committed or pasted in a chat.
- `MOOVIE_SOURCES_CF_TEAM_DOMAIN` and `MOOVIE_SOURCES_CF_AUD`: strongly recommended
  (see the Access section). Set both or neither.

Check that the network exists. The `cloudflared` stack normally creates it:

```bash
ssh hsh-pi 'docker network inspect moovie-net >/dev/null && echo ok'
```

If it does not exist, create it with `docker network create moovie-net`, then start
`cloudflared` on it.

## 4. Launch

```bash
ssh hsh-pi 'cd /opt/moovie-sources && docker compose up -d'
ssh hsh-pi 'docker compose -f /opt/moovie-sources/docker-compose.yml ps'
ssh hsh-pi 'docker inspect --format "{{.State.Health.Status}}" moovie-dashboard'
```

The health status goes from `starting` to `healthy` once `/healthz` answers. From
the network (not from the host, since no port is published):

```bash
ssh hsh-pi 'docker run --rm --network moovie-net alpine:3.22 wget -qO- http://moovie-dashboard:7788/healthz'
# {"status":"ok"}
```

Logs, and the first reading (it runs at startup, then every hour):

```bash
ssh hsh-pi 'docker logs --tail 100 moovie-dashboard'
```

The history is in the named volume `moovie-dashboard-data`, at `/data/history.jsonl`.

## 5. Cloudflare: the public route

In **Zero Trust → Networks → Tunnels**, open the tunnel that `cloudflared` runs and add
a public hostname:

| Field | Value |
|---|---|
| Subdomain / domain | `moovie` / `jibaymcs.fr` (the host is `moovie.jibaymcs.fr`) |
| Service type | `HTTP` |
| URL | `moovie-dashboard:7788` |

The address is resolved by name on `moovie-net`, so `cloudflared` must be attached
to that network. Nothing else is published.

## 6. Cloudflare Access: who can reach it

The dashboard can start probes and read the alerts, so the host must sit behind
Access. Create a **self-hosted application** for `moovie.jibaymcs.fr` (all paths,
including `/mcp`), with two policies:

1. **Allow, for people**: action `Allow`, include the one-time PIN (email code) and
   the e-mail address of each person who should see the page.
2. **Service Auth, for Claude Code**: action `Service Auth`, include a service token
   created under **Access → Service Auth → Service tokens**. Service tokens need the
   `Service Auth` action; an `Allow` rule does not accept them.

Copy the token's Client ID and Client Secret when Cloudflare shows them, once only,
into a password manager.

Then set the Access values in `/opt/moovie-sources/dashboard.env`, from the
application's **Overview** tab (team domain and Application Audience (AUD) tag), and
restart: `docker compose up -d`. With both values set, the dashboard checks the
signature of the Access token. Without them, it checks only that the header is
present. That is enough behind the tunnel alone, but it is weaker.

## 7. Configure Claude Code

Add the dashboard as an HTTP MCP server, at the **user** scope, which stores it in
`~/.claude.json` on your machine. Do not use the project scope: it writes
`.mcp.json` in the repository, which is committed.

```bash
claude mcp add --transport http --scope user moovie-sources https://moovie.jibaymcs.fr/mcp \
  --header "CF-Access-Client-Id: <client id of the service token>" \
  --header "CF-Access-Client-Secret: <client secret of the service token>"
claude mcp list
```

The two header values are stored in plain text in `~/.claude.json`. Keep that file
readable only by you, and rotate the token in Access if it leaks.

The tools are `sources_status`, `sources_history`, `run_reading`, `trace_title` and
`check_hoster_urls` (see the dashboard README). `run_reading` takes several minutes,
since it is synchronous.

## Updating

Build, copy and restart. The tag `latest` is replaced by the new image:

```bash
tools/dashboard/deploy/build-and-push.sh
ssh hsh-pi 'docker load' < app/build/dashboard-image/moovie-dashboard-arm64.tar
ssh hsh-pi 'cd /opt/moovie-sources && docker compose up -d'
```

The history survives: it is in the named volume, not in the image.

## Resources and load

- `cpus: 2` and `memory: 2g` are hard limits (`deploy.resources.limits`). The JVM
  of the probes may use up to 50 % of the memory limit (`JAVA_TOOL_OPTIONS`).
- The interval is 1 hour (`MOOVIE_SOURCES_INTERVAL_HOURS: "1"`). One reading makes
  a few dozen requests to each source and takes about ten minutes. The dashboard
  README advises 6 hours for discretion. Lower it only on purpose.
- Only one probe runs at a time. A request that arrives while a reading runs is
  refused.

## Security checklist

- Non-root: the process runs as `10001:10001`. Code and the probe bundle belong to
  root and are read-only for the application. Only `/data` is writable.
- No secret in the image or in the repository. Check with
  `docker run --rm --entrypoint sh moovie-dashboard:latest -c 'env | grep -i webhook'`,
  which must print nothing.
- No published port. `docker compose ps` must show no `PORTS` entry for
  `moovie-dashboard`.
- `MOOVIE_SOURCES_REQUIRE_CF_ACCESS=1`: without a valid Access token, every route
  except `/healthz` returns `403`.
- The webhook and the Access values come from `/opt/moovie-sources/dashboard.env`
  (mode `600`), never from the image.

## Troubleshooting

| Symptom | Check |
|---|---|
| `health: starting` for more than 30 s, or the container restarts | `docker logs moovie-dashboard`. An invalid configuration stops the server at startup, with a message that names the variable |
| `403` from the public host | the Access policy, the service token, and the `CF-Access-Client-*` headers of the MCP client |
| `refused` on a reading | another probe is running; wait for it to finish |
| `docker load` says the image is `amd64` | the image was built without `PLATFORM=linux/arm64` (the default) |
| `network moovie-net not found` | the `cloudflared` stack is not up yet; see step 3 |

## Not verified yet

The probe bundle has never run on the Pi. It was built on x86_64 and checked on
that host (see the dashboard README). The first reading on the Pi is the real test:
check `docker logs` and the `sources_status` tool after the first hour, or call
`run_reading` once.
