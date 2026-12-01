# Sources dashboard

Watches which catalogues, hosters and domains are still reachable, keeps a
history, and posts to Discord **when something flips**, with what to do about it.

```bash
cp tools/dashboard/config.example.json tools/dashboard/config.json
# put your Discord webhook in "webhookUrl", then:
node tools/dashboard/server.js
# → http://127.0.0.1:7788
```

No dependencies, no `npm install`: plain Node ≥ 18.

Environment overrides (they win over `config.json`):

| Variable | Effect |
|---|---|
| `MOOVIE_SOURCES_PORT` | listening port (default `7788`) |
| `MOOVIE_SOURCES_RUN_ON_START=0` | do not take a reading at startup (only the interval runs) |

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
- **comebacks are reported too**. For a hoster, the comeback message suggests
  removing it from `UNSUPPORTED_HOSTERS`;
- a change of **shape** (the fields of a probe's entries) suspends the comparison
  of that kind only. Old readings without a `domains` key stay comparable for
  hosters and catalogues, and the first reading that carries domains sets the
  baseline without alerting on them.

Two more measures follow the same rules (no alert on the first reading, a missing
name is ignored, a change of shape suspends that measure only, and a reading
without the key neither alerts nor erases the reference, exactly like `domains`):

- **Redundancy per language** (`redundancy.json`, from `RedundancyReportProbeTest`):
  for each title of the basket, the number of independent catalogues with a
  *playable* link in VF, VO and VOSTFR. The flip is a language going from two or
  more catalogues to **one or none** (and back). The alert names the catalogues
  that were lost, so the Movix catalogue and every other provider show up there
  like anywhere else.
- **Hoster coverage** (`hostercoverage.json`, from `HosterUrlsProbeTest`): the
  links the Movix API returns for the basket, run through our extractors, one
  verdict per link (`claimed`, `sniffed`, `none` = no extractor, `failed`),
  aggregated per hoster. A hoster is *read* if at least one link is claimed or
  sniffed. The flip is a hoster that was read and no longer is, while Movix still
  serves its links. Hosters never read are not alerts: they are the **missing
  hosters** list on the page.

Domains are compared by the pair `provider` + `origin`: the same domain can
serve several catalogues.

## Diagnosis: what each alert tells you to do

Every flip carries an action. The same text appears in the Discord message and
in the page's "Bascules" table, because both come from `diagnose.js`.

| Flip | Diagnosis | Where the fix lives |
|---|---|---|
| Catalogue down, **all** its domains `dead` | `domaine mort`: find the new domain, update `tools/domains.json`, then `gh release upload v0.0.0-annuaire tools/domains.json --clobber` | the annuaire release, no app release |
| A domain `redirect`s to another origin | `redirigé vers X`: add `X` at the top of the provider's list in `tools/domains.json`, then the same upload. Proposed **once per new target**, even without a catalogue flip | the annuaire release, no app release |
| Catalogue down, **at least one** domain `ok` | `le site répond (…) : le code du provider est à corriger`, plus the expected file (`…/<Nom>Provider.kt` if it exists, else the provider name) | app release |
| A domain in `challenge` (anti-bot) | `anti-bot …: probablement pas réparable sans backend` | none without a backend |
| Hoster down | `extracteur à vérifier` plus the expected `<Nom>Extractor.kt` if it exists | app release |
| Language falls to ≤ 1 catalogue for a title | `langue tombée à N catalogue(s)`: lists the catalogues lost and those left; check those providers or add one for that language | app release |
| Hoster read by Movix links no longer read | `extracteur revendiqué qui échoue` or `plus aucun extracteur …`, plus the expected `<Nom>Extractor.kt` | app release |
| Comeback, hoster | `piste : retirer « X » de UNSUPPORTED_HOSTERS` | app release |
| Comeback, anything else | nothing: just `de retour` | none |

Priority for a catalogue: a domain that answers wins (the code is wrong), then an
anti-bot challenge, then a redirect to add, then a dead domain. A catalogue with
no tracked domain at all says so, and a reading without domains says it has no
domain diagnosis.

The Discord message is kept under Discord's 2000-character limit: it is cut
between two lines, with a `(message tronqué)` marker.

## Files

| Path | |
|---|---|
| `server.js` | scheduler, probe runs, history, alert sending, static server |
| `diagnose.js` | pure logic: comparison, diagnosis, message composition (no I/O) |
| `diagnose.test.js` | offline tests of that logic |
| `package.json` | lets `node --test tools/dashboard/` find the suite (see below) |
| `public/index.html` | the page: flips with their action, domains, hosters, redundancy per language, Movix hoster coverage, catalogues |
| `moovie-sources.service` | a systemd user unit, ready to copy, not installed by the repo |
| `config.json` | **gitignored, holds the webhook**: a secret, like the keystore |
| `config.example.json` | the publishable version |
| `tools/reports/history.jsonl` | one snapshot per line, gitignored |

## Tests

```bash
node --test tools/dashboard/
```

These run offline, on hand-made readings: no probe, no disk beyond the module,
no webhook. Node 24 does not recurse into a directory given to `node --test`; it
runs the directory itself as an entry point. `package.json` therefore sets
`"main": "diagnose.test.js"`, so that running the directory runs the suite. Run a
single file with `node --test tools/dashboard/diagnose.test.js`.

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

## Cost

Each reading resolves a few dozen links against real hosters; the redundancy
probe adds a basket of a dozen titles across every catalogue, so it now takes
roughly ten minutes. Every 6 hours is four readings a day: enough to catch a breakage
the same day, discreet enough not to look like scraping. Do not lower it much
without a reason.
