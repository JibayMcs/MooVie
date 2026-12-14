# Sources dashboard

Watches which catalogues, hosters and domains are still reachable, keeps a
history, and posts to Discord **when something goes down and stays down**, with
what to do about it.

```bash
cp tools/dashboard/config.example.json tools/dashboard/config.json
# put your Discord webhook in "webhookUrl", then:
node tools/dashboard/server.js
# → http://127.0.0.1:7788
```

No dependencies, no `npm install`: plain Node ≥ 18.

Everything can also be set by environment variables, which win over
`config.json`. An empty variable counts as unset. A container needs no file at all.

| Variable | Default | Effect |
|---|---|---|
| `MOOVIE_SOURCES_HOST` | `127.0.0.1` | listening address. In a container, `0.0.0.0` |
| `MOOVIE_SOURCES_PORT` | `7788` | listening port |
| `MOOVIE_SOURCES_INTERVAL_HOURS` | `6` | hours between two scheduled readings (at least 1 in practice) |
| `MOOVIE_SOURCES_RUN_ON_START` | `1` | `0` to skip the reading at startup (only the interval runs) |
| `MOOVIE_SOURCES_WEBHOOK_URL` | empty | Discord webhook for flips. A secret: it is never returned by the API or MCP |
| `MOOVIE_SOURCES_DATA_DIR` | `tools/reports` | folder of `history.jsonl`, relative to the repository root |
| `MOOVIE_SOURCES_RUNNER` | `gradle` | `gradle` (dev machine) or `bundle` (probe bundle, no Gradle). See below |
| `MOOVIE_SOURCES_GRADLE` | `./gradlew` | Gradle command when `RUNNER=gradle` |
| `MOOVIE_SOURCES_BUNDLE_DIR` | empty | folder of the probe bundle when `RUNNER=bundle` (required in that mode) |
| `MOOVIE_SOURCES_REQUIRE_CF_ACCESS` | `0` | `1` to refuse every request except `/healthz` without a Cloudflare Access token |
| `MOOVIE_SOURCES_CF_TEAM_DOMAIN` | empty | Access team domain, e.g. `yourteam.cloudflareaccess.com`. Enables signature checks. A leading `https://` and trailing slashes are stripped; any other path or scheme is refused at startup |
| `MOOVIE_SOURCES_CF_AUD` | empty | Access application audience tag. Set together with the team domain |
| `MOOVIE_SOURCES_ALLOWED_HOSTS` | `127.0.0.1:<port>`, `localhost:<port>`, `[::1]:<port>` | comma-separated `Host` headers accepted when Access is not required (DNS rebinding guard). Anything else gets `403` |
| `MOOVIE_SOURCES_READING_TIMEOUT_MINUTES` | `20` | maximum duration of a full reading. Past it the probe gets SIGTERM, then SIGKILL, and the lock is released |
| `MOOVIE_SOURCES_TRACE_TIMEOUT_MINUTES` | `5` | same ceiling for `trace_title` and `check_hoster_urls` |
| `MOOVIE_SOURCES_HISTORY_MAX` | `2000` | readings kept in `history.jsonl` (about 83 days at one per hour). Older ones are dropped when a new reading is appended. At least 2 |

Booleans accept `1/0`, `true/false`, `yes/no`, `on/off`. A wrong value stops the
server at startup with a message, instead of being silently ignored.

## Running in a container (no host port)

The service is meant to sit behind Cloudflare Access, reached through
`cloudflared` on the Docker network. The container publishes no host port:

```bash
MOOVIE_SOURCES_HOST=0.0.0.0 \
MOOVIE_SOURCES_RUNNER=bundle \
MOOVIE_SOURCES_BUNDLE_DIR=/opt/moovie-probes \
MOOVIE_SOURCES_DATA_DIR=/data \
MOOVIE_SOURCES_REQUIRE_CF_ACCESS=1 \
MOOVIE_SOURCES_CF_TEAM_DOMAIN=yourteam.cloudflareaccess.com \
MOOVIE_SOURCES_CF_AUD=<application audience tag> \
MOOVIE_SOURCES_WEBHOOK_URL=<discord webhook> \
node tools/dashboard/server.js
```

`/healthz` answers `{"status":"ok"}` with no token, for the container health check.

The image, the Compose file, the build script for `linux/arm64` (Raspberry Pi 5)
and the Cloudflare routing are in [`deploy/`](deploy/README.md). The env file
with the webhook stays outside the repository (`/opt/moovie-sources/dashboard.env`).

## Runners: Gradle or a probe bundle

`MOOVIE_SOURCES_RUNNER` chooses how the probes run. Both produce the same JSON
reports, so everything above the runner is unchanged.

- **`gradle`** (default, dev machine): `<gradle> :app:desktopTest --tests *<Probe>
  … --rerun -Dmoovie.probe=1 -Dmoovie.report=<dir>` from the repository root.
  `--rerun` re-executes the test task only, without recompiling everything like
  `--rerun-tasks` did. `app/build.gradle.kts` also makes every `Test` task
  uncacheable and never up to date as soon as a `moovie.probe*` property is set,
  so a reading repeated with identical arguments still runs the probes.
- **`bundle`** (container): runs `<bundleDir>/run-probes.sh`, with no Gradle and no
  JDK in the image. The script must be executable. Its contract:

  ```
  <bundleDir>/run-probes.sh <ProbeClass> [<ProbeClass> …] -- -Dmoovie.probe=1 -Dmoovie.report=<dir> [-Dmoovie.<key>=<value> …]
  ```

  - `<ProbeClass>` is the **simple name** of a probe class (`HosterHealthProbeTest`),
    the same names as the Gradle `--tests` filters. The script finds them itself.
  - Everything after `--` is a JVM system property, `-Dmoovie.*` only. The
    properties in use are `probe`, `report`, `stream`, `tmdb`, `title`, `season`,
    `episodes`, `movie`. They are the same keys the Gradle build relays to the test JVM.
  - The script writes its JSON reports into `<dir>` and may exit non-zero on a failing
    probe: the dashboard still reads what was written, as it does with Gradle.
  - The working directory is `<bundleDir>`. The environment is inherited.
  - Arguments are passed as an argument vector, never through a shell.

  The classes run by a scheduled reading are, in order: `HosterHealthProbeTest`,
  `ProviderHealthProbeTest`, `QuickCoverageProbeTest`, `DomainHealthProbeTest`,
  `RedundancyReportProbeTest`, `HosterUrlsProbeTest`. `trace_title` runs
  `EpisodeTraceProbeTest`, `check_hoster_urls` runs `HosterUrlsProbeTest`.

At most one probe runs at a time. A reading, a trace or a URL check asked while
another one runs is **refused**, not queued.

## What it is, and what it deliberately is not

It knows **nothing** about sources. It shells out to the project's own probes,
which are real application code, and reads the JSON they drop:

```
./gradlew :app:desktopTest \
  --tests '*HosterHealthProbeTest' --tests '*ProviderHealthProbeTest' \
  --tests '*QuickCoverageProbeTest' --tests '*DomainHealthProbeTest' \
  --tests '*RedundancyReportProbeTest' --tests '*HosterUrlsProbeTest' \
  -Dmoovie.probe=1 -Dmoovie.report=<dir>
```

Rewriting the scrapers in Node would mean monitoring a *second* program, one
that drifts from the app at the first domain rotation and reassures you while
the real thing is broken.

## Why it runs on your machine, never in CI

A GitHub runner's IP is not your living room. Several hosters block datacenter
ranges: vidzy answers a flat 403, wiflix replies `Bot shield active.`. A reading
taken there would declare half the catalogue dead while it works fine at home.
`tools/check-sources.sh` already carries this rule; the dashboard inherits it.

## What triggers an alert

**The flip, never the state.** "vidzy is dead" is not news if it was dead
yesterday; "vidzy went down last night" is. Consequences:

- the **first reading never alerts**: with nothing to compare against, it cannot
  establish a flip;
- a name **missing** from either reading is ignored. Catalogues do not return
  the same hosters on every pass, and treating an absence as a death would alert
  on their moods;
- a hoster **not observed** is not a flip either, in both directions: no link
  served or tested, or no served link claimed by any extractor (`supported: false`,
  `gated: false`, nothing playable). So alive, then not observed, then alive says
  nothing;
- **comebacks are reported too**. For a hoster listed in `UNSUPPORTED_HOSTERS`,
  the comeback message suggests removing it from the list; any other comeback
  carries no action. A listed hoster coming back flips even though its links were
  unclaimed;
- a change of **shape** (the fields of a probe's entries) suspends the comparison
  of that kind only. Old readings without a `domains` key stay comparable for
  hosters and catalogues, and the first reading that carries domains sets the
  baseline without alerting on them.

A hoster alerts only on a flip of `alive`, and its alert names its state:
`tombé` (fell) for a supported hoster that stopped working, `protégé` (protected)
for one that is now refused by an access control (no red, no fix needed), and
`de retour` (back) for a comeback. A hoster that was never readable never flips,
so it never alerts (see *Hoster states* below).

A **Cloudflare challenge** (`403` or `503` with `cf-mitigated: challenge`, or the
« Just a moment… » interstitial) is an access control, not an outage. The probes
read it in the responses the link's resolution already received, with no extra
request, and never retry it nor try to get past it. As soon as the link's domain
returned any HTTP response during the resolution (2xx, 3xx, 4xx, 5xx or a
challenge), the page is classified from it, even if other requests to that domain
timed out. The hoster probe makes one longer request (35 s) to a page only when its
domain returned no HTTP response at all (only timeouts or network errors, or no
request reached it), to see a slow Cloudflare `522`. A
hoster or a coverage entry whose failures are **all** challenges is `protégé`: it
never flips to `tombé` and never alerts. For a coverage entry, *all* means every
unread link: no real failure (`failed`) **and** no link served without an
extractor (`none`), which is a genuine "not read" and keeps the entry counted and
flipping. A mix of challenges and real errors counts only the real errors. Old
readings without the `challenged` field behave as before.

A **catalogue** that falls under a challenge is different: it **still alerts**,
because for the user it is a real drop (one source fewer on every title). Only the
action changes: `contrôle d'accès, protégé, pas de contournement, pas de release`
(see the action table below). No release, and never a bypass.

Two more measures follow the same rules (no alert on the first reading, a missing
name is ignored, a change of shape suspends that measure only, and a reading
without the key neither alerts nor erases the reference, exactly like `domains`):

- **Redundancy per language** (`redundancy.json`, from `RedundancyReportProbeTest`):
  for each title of the basket, the number of independent catalogues with a
  *playable* link in VF, VO and VOSTFR. The flip is a language going from two or
  more catalogues to **one or none** (and back). The alert names the catalogues
  that were lost, so every provider shows up there like anywhere else.
- **Hoster coverage** (`hostercoverage.json`, from `HosterUrlsProbeTest`): the
  links the app's own catalogues return for the basket, run through our extractors, one
  verdict per link (`claimed`, `sniffed`, `none` = no extractor, `failed`),
  aggregated per hoster. A hoster is *read* if at least one link is claimed or
  sniffed. The flip is a hoster that was read and no longer is, while the catalogues
  still serve its links. Hosters never read are not alerts: they are the **missing
  hosters** list on the page.

Domains are compared by the pair `provider` + `origin`: the same domain can
serve several catalogues.

## Hoster states

Every hoster of the latest reading is classified into one of six states. The
classification is computed once, in `diagnose.js` (`classeHebergeurs`), and the
page and the MCP tool both show that result.

| State (`etat`) | Meaning | Shown as |
|---|---|---|
| `vivant` | at least one link is playable in this reading | green |
| `tombe` | **supported**, readable in an earlier reading of the history, not in this one | **red** |
| `en_panne` | **supported**, never readable in the history | **red** |
| `supprime` | every unplayable page is a "file not found" page from the hoster (`deleted`, plus any challenges): dead links on the catalogue side, nothing to fix, no app release | grey, listed after the live ones |
| `protege` | refused **on purpose** by an access control, documented by an `AccessGatedExtractor` | grey, folded |
| `non_pris_en_charge` | no extractor in the code, and none claims its links | grey, folded |

Only `tombe` and `en_panne` are failures. `supprime` is grey but stays in the
main list, after the live hosters. The two other grey states are folded at the
bottom of the page, sorted by **links served** during the reading, so the hosters
that serve the most links (the best candidates for the next extractor) come first.

Where the classification comes from, per hoster in `hosters.json`:

- `supported`: a real extractor (not an `AccessGatedExtractor`) claims at least one
  of the hoster's links. This is checked on every link, without network. It only
  speaks about the links served **during that reading**: a hoster served under an
  unknown domain alias reads `false` although its extractor exists. The dashboard
  therefore also reads the Kotlin sources (`lib/hebergeurs.js`): a hoster whose
  name an extractor declares (`override val hoster = "…"`), and which is neither
  `gated` nor in `UNSUPPORTED_HOSTERS`, is shown `supported: true`. The history
  keeps the probe's raw value.
- `gated`: an `AccessGatedExtractor` claims a link and no real extractor does.
  The two are exclusive: `gated` implies `supported: false`.
- `links`: the number of links the catalogues served during the reading.

Without the Kotlin sources, nothing is guessed: the probe's value stands and no
comeback suggests anything. The container image carries the sources it needs.

A probe report without `supported` and `gated` (an older probe) keeps the old
behaviour: nothing is guessed, and every failing hoster is `tombe` or `en_panne`.

## Diagnosis: what each alert tells you to do

Every flip carries an action. The same text appears in the Discord message and
in the page's "Bascules" table, because both come from `diagnose.js`. The action
texts are in French, as the dashboard's audience is French.

| Flip | Diagnosis | Where the fix lives |
|---|---|---|
| Catalogue down, **all** its domains `dead` | `domaine mort`: find the new domain, update `tools/domains.json`, then `gh release upload v0.0.0-annuaire tools/domains.json --clobber` | the annuaire release, no app release |
| A domain `redirect`s to another origin | `redirigé vers X`: add `X` at the top of the provider's list in `tools/domains.json`, then the same upload. Proposed **once per new target**, even without a catalogue flip | the annuaire release, no app release |
| Catalogue down, **at least one** domain `ok` | `le site répond (…)`, then the cause the catalogue's failed responses point to (`echecs` in `providers.json`, below): `limitation de débit du site, passager, pas de release` (HTTP 429 in a majority), `contrôle d'accès, protégé, pas de contournement, pas de release` (Cloudflare challenge in a majority), `panne côté site` (5xx in a majority). A majority of `reseau` (no response, timeout) is no HTTP code and may come from our own network or DNS: `pas de réponse (réseau ou DNS), cause non établie (…) : connexion, DNS et code du provider à vérifier, <fichier>`, never `pas de release`. A 403 without a challenge marker, or a 404, names no cause on the site: `codes HTTP reçus par le catalogue (HTTP 404 : 4, sur 4 échec(s), surtout <hôte>) : code du provider à vérifier, <fichier> → release de l'app`. Also `causes mêlées` with no majority. Only with **no** failed response (all 200), or an old reading without `echecs`: `le code du provider est à corriger`, plus the expected file (`…/<Nom>Provider.kt` if it exists, else the provider name) | app release for the messages that name the provider; none for the limitation, challenge and 5xx outage causes |
| A domain in `challenge` (anti-bot) | `anti-bot …: probablement pas réparable sans backend` | none without a backend |
| Supported hoster falls (`tombe`) | `extracteur à vérifier` plus the expected `<Nom>Extractor.kt` if it exists | app release |
| Hoster falls into an access control (`protege`) | `contrôle d'accès documenté : protégé, rien à corriger tant que le contrôle est en place` | none |
| Every page of a hoster answers a Cloudflare challenge | `défi Cloudflare (contrôle d'accès) : protégé, rien à corriger, pas de release` | none (no alert at all) |
| Language falls to ≤ 1 catalogue for a title | `langue tombée à N catalogue(s)`: lists the catalogues lost and those left; check those providers or add one for that language | app release |
| Hoster served by the catalogues no longer read | `extracteur revendiqué qui échoue` or `plus aucun extracteur …`, plus the expected `<Nom>Extractor.kt` | app release |
| Comeback, hoster listed in `UNSUPPORTED_HOSTERS` (read from `HosterSupport.kt`) | `piste : retirer « X » de UNSUPPORTED_HOSTERS` | app release |
| Comeback, anything else | nothing: just `de retour` | none |

The failed responses of each catalogue are counted per host and per status by the probe (`ProviderHealthProbeTest`, through a pass-through recorder: same requests, same responses). `echecs` is always present in `providers.json`, `{}` when nothing failed: `{"<hôte>": {"429": 9, "defi": 2, "reseau": 1}}`. Statuses: `429`, `403`, `404`, `5xx`, `defi` (Cloudflare challenge, read from the response the resolution already received, no extra request), `reseau` (no response, timeout), `autre` (any other non-2xx/3xx, counts toward the total but names no cause). A `403` or a `404` without a challenge marker names no cause: it is reported with its codes, never as a site outage or a protection. Redirects are never failures. Exception: `wiflix` never goes through the gateway it is built with (an empty, documented provider, its site is closed to non-browser clients), so its `echecs` is always `{}` and a drop of it can name no HTTP code; the message falls back to `le code du provider est à corriger`.

Priority for a catalogue: a domain that answers wins (the code is wrong), then an
anti-bot challenge, then a redirect to add, then a dead domain. A catalogue with
no tracked domain at all says so, and a reading without domains says it has no
domain diagnosis.

Discord only hears about **confirmed falls** (`chutesConfirmees` in
`diagnose.js`):

- a fall is sent one reading late, and only if the next reading still sees it
  down. A catalogue that misses one hourly reading and comes back sends nothing;
- a fall that lasts is sent once, never again while it lasts;
- comebacks and redirects to add stay on the page, with no message;
- a reading where nothing fell sends nothing, so an all-green day is silent;
- a redundancy drop whose lost catalogues are all absent from the reading (a
  provider removed from the code) is a decision, not an outage: no message.

A hoster whose **every tested page answers 5xx** (Cloudflare's 522 included:
its origin is unreachable) and resolves nothing is reported as *down on its
side*, "rien à corriger chez nous", instead of "extracteur à vérifier". The
probe records it as `pageDown` on every hoster entry, always present (0 by
default) so that the reading's shape never changes from one hour to the next.
It checks with a 35 s read timeout: Cloudflare takes about 20 s to give up on a
dead origin, longer than the app's 15 s.

The Discord message is kept under Discord's 2000-character limit: it is cut
between two lines, with a `(message tronqué)` marker. Its hoster count is
`vivants/pris en charge`: a hoster with no extractor is not counted as a failure.

## MCP endpoint: `/mcp`

The dashboard speaks the Model Context Protocol over Streamable HTTP
(JSON-RPC 2.0, stateless, no SSE). It implements `initialize`, `ping`,
`tools/list` and `tools/call`, and the notifications, which get `202`. It has no
dependency: the protocol is in `mcp.js`.

Connect Claude Code (the service sits behind Cloudflare Access, so the service
token headers are required):

```bash
claude mcp add --transport http moovie-sources https://moovie.jibaymcs.fr/mcp \
  --header "CF-Access-Client-Id: ..." \
  --header "CF-Access-Client-Secret: ..."
```

Requests must send `Content-Type: application/json`. A plain-text form posted
from a web page is refused with `415`, so a page cannot trigger a probe. The
page's own run button (`POST /api/run`) is guarded the same way: it needs
`Content-Type: application/json` or the header `X-Moovie-Run: 1`, else `415`.

**Redirects and the home network.** Before launching a probe, the dashboard
refuses any URL whose host is an IP literal, a local name, or resolves to a
private address (`lib/cibles.js`). That only covers the first host. Probes keep
following redirects (some hosters chain more than twenty), so every probe
launched by the MCP (`sources_trace`, URL checks) is started with
`-Dmoovie.publicOnly=1`. With it, the probe's HTTP gateway resolves names through
a resolver that refuses private, loopback, link-local, CGNAT, reserved and
multicast addresses (IPv4 and IPv6), and its sockets refuse to connect to any such
literal address. Each redirect hop goes through both, so each hop is checked.
The filter lives in `AdressesPubliques.kt` and is inert in the app (the property
is never set there). The scheduled reading does not use it. In `gradle` mode the
property reaches the test JVM only because `app/build.gradle.kts` relays it; a
test (`sondes.test.js`) checks that every `moovie.*` property the dashboard passes
is in that relay list.

| Tool | Parameters | What it does |
|---|---|---|
| `sources_status` | none | The latest reading: catalogues, hosters, domains, redundancy per language, hoster coverage, the actionable alerts of that reading (diagnosis in French, as in the Discord message), `running`, and `hosterStates`: the six-state classification of the hosters (`vivant`, `tombe`, `en_panne`, `supprime` as lists sorted by name; `replies`, the `protege` and `non_pris_en_charge` hosters, sorted by links served). |
| `sources_history` | `limit` (1 to 100, default 10) | The last N readings, summarised, with the flips and comebacks they produced, newest first. |
| `run_reading` | none | Runs a full reading now (several minutes). Refused if a probe runs. Returns the status once finished. |
| `trace_title` | `tmdb` (integer), `titre` (text, 1 to 200 characters, no control characters), `type` (`serie` default, or `film`), `saison` (0 to 99, series only), `episodes` (1 to 50 distinct integers from 1 to 999, series only) | Runs `EpisodeTraceProbeTest`: each provider, each link, and whether it resolves to a stream. |
| `check_hoster_urls` | `urls` (1 to 50 distinct `https` URLs, no credentials, no whitespace) | Runs the extractors on those URLs: one verdict per URL. |

Parameters are validated strictly. Unknown properties, wrong types (a TMDB id
sent as a string), out-of-range values and invalid URLs are refused with JSON-RPC
error `-32602` and never reach a probe. A probe that fails or is busy is reported
as a tool result with `isError: true`. Titles and URLs are passed as arguments,
never through a shell. The JSON Schema of each tool is generated from the same
definition that validates it.

Probe tools are **synchronous**: the response arrives when the probe is done.
A full reading can exceed a client's tool timeout. The probe still finishes on
the server, and `sources_status` shows the result (`running` is true meanwhile).

No webhook or configuration value is ever returned by any endpoint.

## Access control: Cloudflare Access

With `MOOVIE_SOURCES_REQUIRE_CF_ACCESS=1`, every request except `/healthz` is
refused with `403` unless it carries a `Cf-Access-Jwt-Assertion` header, the token
Cloudflare Access adds to the requests it lets through (service tokens included).

- `MOOVIE_SOURCES_REQUIRE_CF_ACCESS=1` requires both `MOOVIE_SOURCES_CF_TEAM_DOMAIN`
  and `MOOVIE_SOURCES_CF_AUD`: without them the server refuses to start (exit code 2).
  A header's presence alone is never accepted, since any client can write it.
- The token's RS256 signature is verified against the team's public
  keys (`https://<team>/cdn-cgi/access/certs`, cached for an hour, refreshed at
  most once a minute for an unknown key id), along with its issuer
  (`https://<team>`), its audience, and its expiry. A token that fails any of these
  is refused. An unreachable key server is a refusal, never a pass.

`/healthz` stays open so the container's health check needs no token.

Without Access (the dev default, bound to `127.0.0.1`), the `Host` header is
checked against `MOOVIE_SOURCES_ALLOWED_HOSTS`. A web page that rebinds its own
name to `127.0.0.1` becomes same-origin and could post JSON without a CORS
preflight; its requests still carry its own name in `Host`, and are refused.

## Files

| Path | |
|---|---|
| `server.js` | assembly: HTTP routes, the `/mcp` route, the page API (`/api/status` carries `hosterStates`), the scheduler |
| `mcp.js` | the MCP protocol (JSON-RPC 2.0, no dependency), independent of HTTP |
| `mcp-outils.js` | the five MCP tools, each declared with its parameter schema |
| `lib/config.js` | configuration: defaults, `config.json`, then environment variables, validated at startup |
| `lib/lanceur.js` | builds and runs the probe command, for the `gradle` and `bundle` runners |
| `lib/sondes.js` | readings, traces and URL checks, history, alerts, hoster states; at most one probe at a time |
| `lib/hebergeurs.js` | reads the Kotlin sources: which hosters have an extractor, and `UNSUPPORTED_HOSTERS` |
| `lib/parametres.js` | strict parameter validation, and the JSON Schema generated from it |
| `lib/cfaccess.js` | optional Cloudflare Access check (header presence, then JWT signature) |
| `diagnose.js` | pure logic: comparison, the five hoster states, diagnosis, message composition (no I/O) |
| `diagnose.test.js` | offline tests of that logic |
| `config.test.js`, `lanceur.test.js`, `mcp.test.js`, `cfaccess.test.js`, `sondes.test.js` | offline tests of the rest |
| `index.test.js` | the suite entry point, which loads every test file |
| `package.json` | `main` is `index.test.js`, so `node --test tools/dashboard/` runs the whole suite (see below) |
| `public/index.html` | the page: flips with their action, domains, hosters by state (the grey ones folded), redundancy per language, coverage of the hosters the catalogues serve, catalogues |
| `moovie-sources.service` | a systemd user unit, ready to copy, not installed by the repo |
| `deploy/` | the container: `Dockerfile` (arm64, non-root), `docker-compose.yml` (on `moovie-net`, no port), `build-and-push.sh` (bundle, image, tar), `dashboard.env.example`, and its `README.md` |
| `probe/run-probes.sh` | runs the probes with `java` alone, from the bundle made by `./gradlew :app:probeBundle` |
| `config.json` | **gitignored, holds the webhook**: a secret, like the keystore. Never commit it |
| `config.example.json` | the publishable version |
| `tools/reports/history.jsonl` | one snapshot per line, capped at `historyMax` readings, gitignored |

The probe that writes the hoster data is `HosterHealthProbeTest`
(`app/src/jvmCommonTest/kotlin/fr/moovie/tv/data/sources/`). It writes `links`,
`supported` and `gated` for each hoster.

## Tests

```bash
node --test tools/dashboard/
```

These run offline: no real probe (the launcher is replaced by a fake, and the
bundle contract is checked with a fake `run-probes.sh` that echoes its arguments),
no webhook, no network beyond a loopback port opened by the HTTP tests. Node 24
does not recurse into a directory given to `node --test`; it runs the directory
itself as an entry point. `package.json` therefore sets `"main": "index.test.js"`,
which loads every suite, so that running the directory runs them all. Run a single
file with `node --test tools/dashboard/mcp.test.js`.

Note: `node --test tools/dashboard/` does not run `diagnose.test.js` by itself
any more. It runs through `index.test.js`, which is why the new suites are listed
there. Add a new suite to that file.

## Keeping it running

`runOnStart` plus the interval covers a session. For a daemon on Linux, a user
unit avoids running anything as root. The unit file is provided at
`tools/dashboard/moovie-sources.service` and is **not installed** by the
repository. To install it yourself:

```bash
mkdir -p ~/.config/systemd/user
cp tools/dashboard/moovie-sources.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now moovie-sources
loginctl enable-linger "$USER"   # keeps it alive after logout
```

The unit runs `/usr/bin/env node`, so `node` must be on the PATH of the user
manager, which is not always the shell's PATH (a version manager, for example,
may not reach it). If the service fails with `node: not found`, add a line
`Environment=PATH=/usr/local/bin:/usr/bin:/bin` (or wherever `node` lives) to the
`[Service]` section.

## Running the probes without Gradle

The Raspberry Pi that runs the dashboard is aarch64 and has neither a JDK nor
the Android SDK, so `./gradlew` cannot run there. The probes can still be run
from a self-contained bundle, built on a machine that has the toolchain:

```bash
./gradlew :app:probeBundle   # → app/build/probe-bundle/ and app/build/probe-bundle.zip
```

The bundle holds the compiled desktop classes (main and test, probes included,
with their test resources), every jar of the desktop test runtime classpath in
`lib/`, the JUnit 4.13.2 runner, and `run-probes.sh`. It holds no secret: no
keystore, no `local.properties`, no `config.json`, no key. Copy the directory
or the zip to the machine that runs the probes, then, with any JVM 17 or newer
and no Gradle:

```bash
./run-probes.sh --report ~/releves --repo ~/moo-vie QuickCoverageProbeTest DomainHealthProbeTest
./run-probes.sh --list                       # the probes available in the bundle
./run-probes.sh -Dmoovie.tmdb=31917 --report ~/releves EpisodeTraceProbeTest
```

- A probe is named by its simple or fully qualified class name. Several probes
  share one JVM.
- `--report DIR` sets `-Dmoovie.report`, and the probes write their JSON there
  (`coverage.json`, `domains.json`, …). `-Dmoovie.probe=1` is supplied by default,
  since the probes stay silent without it. Any other `-Dmoovie.*` property, such as
  `moovie.tmdb`, `moovie.title`, `moovie.season` or `moovie.episode` for
  `EpisodeTraceProbeTest`, is passed to the JVM unchanged.
- `--repo DIR` is the root of a checkout of this repository, at the commit the
  bundle was built from. `DomainHealthProbeTest` looks for `tools/domains.json` by
  walking up from the working directory, so the JVM runs from there.
- `run-probes.sh` exits with JUnit's code (0 when every probe passes) and with 2
  on a usage error.

The bundle was checked on the build host (x86_64) with `QuickCoverageProbeTest`
and `DomainHealthProbeTest`, which both wrote their JSON reports under `java`
alone. It has not been run on the Pi yet. It carries the Compose and JNA native
jars of the host it was built on; the probes listed above never draw a window, so
they do not load them.

`server.js` still runs the probes through Gradle (see *What it is*). Switching it to
the bundle is a separate change: the bundle is what the Pi needs, the dashboard
itself has not moved to it yet.

## Cost

Each reading resolves a few dozen links against real hosters; the redundancy
probe adds a basket of a dozen titles across every catalogue, so it now takes
roughly ten minutes. Every 6 hours is four readings a day: enough to catch a breakage
the same day, discreet enough not to look like scraping. Do not lower it much
without a reason.
