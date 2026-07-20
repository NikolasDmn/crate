# crate

### Paste a playlist. Get a library.

Crate turns any YouTube playlist into a real, tagged, cover-arted MP3 album
sitting in your Jellyfin library — and keeps it that way, on a schedule,
forever, without you thinking about it again.

No re-ripping. No mystery folders full of `NA - track3.mp3`. No playlist
that quietly drifts out of sync with the one you actually follow. You paste
a link once; crate downloads it, tags it, normalizes its loudness, gives it
real cover art, and — if you flip sync on — checks back on its own so new
uploads just show up.

<p align="center">
  <img src="docs/screenshot.png" alt="crate's web UI: a terminal-styled shelf of synced and one-off playlists, each with a live download progress bar" width="420">
</p>

```
$ crate pull "https://youtube.com/playlist?list=..."
'Lofi Beats to Relax/Study to' (lofi-beats): 41 new track(s), 3 already had
```

That's the whole learning curve. Everything past this point is detail.

## Why crate exists

Every other version of "YouTube to MP3" stops at the download. Crate exists
for the part that comes *after*: making that download actually livable in a
real media library, indefinitely, without babysitting it.

- **It doesn't just download — it curates.** Real ID3 tags, embedded cover
  art pulled straight from the source, and loudness normalization so a
  playlist ripped from six different uploaders doesn't whiplash your ears
  between tracks.
- **It doesn't fight Jellyfin — it directs it.** Every track in a playlist's
  folder gets stamped with the same album and artist on purpose, so
  Jellyfin shows you "the playlist," one coherent shelf, instead of forty
  tracks scattered across whatever real album metadata each upload happens
  to claim.
- **It doesn't forget about a playlist the moment you paste it.** Flip sync
  on and crate quietly re-checks it on a schedule, pulling only what's new
  — already-downloaded tracks are never re-fetched, nothing is ever
  deleted unless you explicitly ask it to be.
- **It doesn't hide what it's doing.** Every download shows real progress —
  live, over the whole app, not just the tab that started it — and that
  progress survives a page reload instead of vanishing.

## At a glance

| | |
|---|---|
| **Input** | Any YouTube playlist (or single video) URL |
| **Output** | Tagged, cover-arted, loudness-normalized MP3s + an `.m3u`, ready for Jellyfin |
| **Interfaces** | Web UI, CLI, JSON/SSE API — three doors, one shared core |
| **Staying in sync** | Optional per-playlist scheduled re-checks, add-only by default |
| **Deployment** | One Docker container, prebuilt image on GHCR |

---

## Contents

- [Why crate exists](#why-crate-exists)
- [At a glance](#at-a-glance)
- [What it does](#what-it-does)
- [How it works](#how-it-works)
- [Quick start (Docker)](#quick-start-docker)
- [Configuration reference](#configuration-reference)
- [Web UI](#web-ui)
- [CLI reference](#cli-reference)
- [HTTP API reference](#http-api-reference)
- [Jellyfin integration](#jellyfin-integration)
- [Data model / on-disk layout](#data-model--on-disk-layout)
- [Running from source](#running-from-source)
- [Building the image yourself](#building-the-image-yourself)
- [Design notes / FAQ](#design-notes--faq)
- [Troubleshooting](#troubleshooting)

---

## What it does

1. You give crate a YouTube playlist URL (via the web UI, the CLI, or the
   API).
2. It downloads every track as an MP3 (`yt-dlp`), tags it (`mutagen`),
   stamps a fake-but-consistent album/albumartist across the whole folder so
   Jellyfin treats the playlist as one cohesive album instead of scattering
   tracks across whatever real album metadata each video happens to claim,
   extracts embedded cover art to `cover.jpg`/`.png`, and loudness-normalizes
   the folder (`rsgain`).
3. It writes an `.m3u` for the playlist and (optionally) pokes your Jellyfin
   server to rescan.
4. If you mark the playlist "synced," a background scheduler periodically
   re-checks the source YouTube playlist and pulls down anything new —
   already-downloaded tracks are never re-fetched (`yt-dlp`'s download
   archive), and by default nothing is ever deleted even if it disappears
   upstream (see [`PRUNE_REMOVED`](#configuration-reference)).

Everything above is driven by one shared core (`crate/core.py`) — the web
UI, the CLI, and the API are three different front doors onto the same
logic, not three separate implementations.

## How it works

```
                     ┌─────────────┐
   playlist URL ───▶ │  core.py    │
                     │  (orchestr- │──▶ yt-dlp (download + archive)
                     │  ation)     │──▶ tagging.py (mutagen + cover art)
                     └──────┬──────┘──▶ rsgain (loudness normalization)
                            │        ──▶ jellyfin.py (rescan trigger)
                 ┌──────────┼──────────┐
                 ▼          ▼          ▼
             CLI (cli.py) API (api.py) scheduler.py
                            │               │
                            ▼               ▼
                       jobs.py ◀── shared job runner ──▶ events.py (SSE)
                            │
                            ▼
                        db.py (SQLite: playlists, jobs, runs, tracks)
```

A few things worth knowing if you're reading the code:

- **One job runner, three callers.** `jobs.py::run_pull_job` /
  `run_check_job` is the single path that actually runs a download and
  updates job/run state — the API's background tasks and the scheduler's
  periodic check both go through it, so a scheduler-triggered sync is just
  as visible (same progress bar, same SSE broadcast) as one you started by
  hand.
- **Per-slug locking.** `core.py` keeps an in-process `threading.Lock` per
  playlist slug so a manual "check now" and a scheduler tick can't race on
  the same yt-dlp download archive.
- **Live updates over SSE.** `GET /events` is a hand-rolled Server-Sent
  Events endpoint (`events.py`, pure `asyncio.Queue` +
  `call_soon_threadsafe`, no extra dependency) that the web UI subscribes to
  once on load. Job progress and playlist changes — including ones the
  scheduler triggered while your tab was just sitting there — show up live.
  Reloading mid-download doesn't lose the progress bar either: the server
  stamps in-flight job state onto the page on render, and the client
  repaints immediately before the SSE connection even opens.
- **The "album" is fake, on purpose.** Jellyfin wants to match music to a
  canonical album/artist. A YouTube playlist usually isn't one. Rather than
  fight Jellyfin's metadata matching, crate stamps every track in a
  playlist's folder with the same album (the playlist title) and the same
  albumartist (`crate` by default, configurable) so Jellyfin has no choice
  but to group the whole folder as one release.

## Quick start (Docker)

Pull the prebuilt image from GHCR (built by
[`.github/workflows/docker-build.yml`](.github/workflows/docker-build.yml)
on every push to `master`) rather than building it yourself.

`docker-compose.yml`:

```yaml
services:
  crate:
    image: ghcr.io/nikolasdmn/crate:latest
    volumes:
      - ${DATA_PATH}/music-misc:/data/music-misc
    ports:
      - "8000:8000"
    environment:
      - TZ=${TZ}
      - JELLYFIN_URL=${JELLYFIN_URL}
      - JELLYFIN_API_KEY=${JELLYFIN_API_KEY}
      - JELLYFIN_USER_ID=${JELLYFIN_USER_ID}
      - JELLYFIN_LIBRARY_ID=${JELLYFIN_LIBRARY_ID}
      - SYNC_INTERVAL_HOURS=${SYNC_INTERVAL_HOURS:-12}
      - AUDIO_QUALITY=${AUDIO_QUALITY:-320k}
      - RSGAIN_MODE=${RSGAIN_MODE:-track}
      - MUSICBRAINZ_LOOKUP=${MUSICBRAINZ_LOOKUP:-true}
      - PRUNE_REMOVED=${PRUNE_REMOVED:-false}
    restart: unless-stopped
```

`.env` next to it:

```
DATA_PATH=/mnt/whatever/docker
TZ=Europe/Athens

JELLYFIN_URL=https://jellyfin.example.com
JELLYFIN_API_KEY=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx
JELLYFIN_USER_ID=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx
JELLYFIN_LIBRARY_ID=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx

SYNC_INTERVAL_HOURS=12
AUDIO_QUALITY=320k
RSGAIN_MODE=track
MUSICBRAINZ_LOOKUP=true
PRUNE_REMOVED=false
```

Then:

```
docker compose up -d
```

Point the `music-misc` volume at wherever your Jellyfin music library
already lives (or a subfolder Jellyfin is configured to scan) so downloaded
playlists show up in Jellyfin without any extra copy step. Open
`http://<host>:8000`, paste a playlist URL, hit `[ PULL ]`.

If your GHCR package is private, you'll need `docker login ghcr.io` with a
classic PAT (`read:packages` scope) on the host pulling the image — a plain
GitHub password won't work.

## Configuration reference

Every setting is an environment variable, backed by `crate/config.py`
(`pydantic-settings`). Nothing is required to boot — Jellyfin scanning is
just silently skipped if the Jellyfin vars are unset.

| Variable | Default | Meaning |
|---|---|---|
| `MUSIC_ROOT` | `/data/music-misc` | Root directory. Playlists live at `MUSIC_ROOT/<slug>`; app state (SQLite DB, yt-dlp download archives) lives under `MUSIC_ROOT/.crate/`. |
| `JELLYFIN_URL` | `""` | Base URL of your Jellyfin server. Leave unset to disable Jellyfin integration entirely. |
| `JELLYFIN_API_KEY` | `""` | Jellyfin API key (Dashboard → API Keys). |
| `JELLYFIN_USER_ID` | `""` | A Jellyfin user id, used for some scan/lookup calls. |
| `JELLYFIN_LIBRARY_ID` | `""` | Library (or item) id to scope rescans to. If unset, a full library refresh is triggered instead — slower, but works with zero extra setup. |
| `SYNC_INTERVAL_HOURS` | `12.0` | Default interval between sync checks for playlists marked "synced." Override per playlist with `crate sync interval` / `POST /playlists/{slug}/interval`. |
| `SCHEDULER_POLL_MINUTES` | `15.0` | How often the in-process scheduler wakes up to see which synced playlists are actually due — not the sync interval itself, just the polling granularity. |
| `AUDIO_QUALITY` | `320k` | Passed straight to yt-dlp's `--audio-quality`. |
| `RSGAIN_MODE` | `track` | `track` or `album` — whether loudness normalization treats each file independently or normalizes the whole playlist folder to one consistent level. |
| `PLAYLIST_ALBUMARTIST` | `crate` | The fake albumartist stamped onto every track (see [How it works](#how-it-works)). |
| `MUSICBRAINZ_LOOKUP` | `true` | Best-effort MusicBrainz metadata enrichment per track. Rate-limited, never blocks a download on failure. |
| `MUSICBRAINZ_CONTACT` | `crate-app (no-contact-configured)` | Sent as the MusicBrainz API contact/user-agent string — MusicBrainz asks for this on any automated client. |
| `MUSICBRAINZ_TIMEOUT_SECONDS` | `5.0` | Per-lookup timeout. |
| `PRUNE_REMOVED` | `false` | If `true`, a track that disappears from the source YouTube playlist is deleted locally on the next sync. Off by default: crate only ever adds, never removes, unless you opt in. |
| `LOG_LEVEL` | `INFO` | Standard Python logging level. |

## Web UI

A small, mobile-first, terminal-styled single page (`crate/web/`) — no
frontend framework, no build step, just `style.css` + `app.js` served
directly.

- **Paste a link, get a live progress readout.** The submit box accepts one
  URL per line for batch imports; each gets its own tracked job.
  Progress renders as a boxed segment meter with a live track counter, not
  a generic spinner.
  - **Shelf** — every playlist you've ever pulled, grouped by sync state
    (`SYNCED` / `ONE-OFF`), each with its cover art (pulled from the actual
    embedded album art), track count, and last-checked time.
- **Search + sort** — client-side filter box and a sort dropdown (newest
  added / title / track count / recently checked); no round-trip needed,
  `/playlists` already returns everything up front.
- **Live, not just on load.** The page holds an `EventSource` connection to
  `GET /events` for the whole session: a scheduler-triggered sync on a
  playlist you're currently looking at updates in place, relative
  timestamps ("3m ago") tick forward every 30s without a reload, and a page
  refresh mid-download picks the in-flight progress bar right back up.
- **Per-playlist controls** — toggle sync on/off, force a check now, or
  remove the playlist (keeping files on disk unless you ask to purge).
- Installable as a PWA (`manifest.json` + maskable icon) for a real
  home-screen icon on mobile instead of a bookmark.

## CLI reference

Installed as the `crate` console script (`pyproject.toml`'s
`[project.scripts]`). Every command shares the same SQLite state as the web
UI/API — there's no separate CLI-only data path.

```
crate pull <url>
    One-off pull of a playlist. Downloads everything new; does NOT mark
    it as synced (use `sync enable` for that).

crate sync enable <slug>
crate sync disable <slug>
    Toggle whether the scheduler keeps this playlist up to date.

crate sync interval <slug> [hours]
    Set a per-playlist sync-check interval override. Omit `hours` to
    clear the override and fall back to SYNC_INTERVAL_HOURS.

crate sync check <slug>
    Force an out-of-band sync check right now, ignoring the schedule.

crate sync list
    List every known playlist, its sync state, interval override (if
    any), and when it was last checked.

crate status
    Per-playlist track count plus a one-line summary of the last run
    (added/skipped/failed, or the error if it failed).

crate history <slug> [--limit N]
    Full recent run history for one playlist (default: last 20 runs),
    not just the latest one.

crate rescan [slug]
    Regenerate the .m3u(s) and trigger a Jellyfin scan WITHOUT
    downloading anything. Omit the slug to rescan every playlist.

crate rm <slug> [--purge]
    Stop tracking a playlist. Files, the .m3u, and the yt-dlp download
    archive are kept unless --purge is given.
```

## HTTP API reference

The same FastAPI app (`crate/api.py`) that serves the web UI also exposes a
plain JSON API — everything the UI does, you can script.

| Method | Path | Description |
|---|---|---|
| `GET` | `/` | Renders the web UI (server-side templated with current playlist state). |
| `GET` | `/events` | Server-Sent Events stream of job/playlist updates. `EventSource`-compatible. |
| `POST` | `/jobs` | Body `{"url": "..."}`. Kicks off a one-off pull in the background. Returns `{"id": "<job_id>"}`. |
| `GET` | `/jobs/{job_id}` | Poll a job's status/progress (`pending` / `running` / `done` / `error`, `current`/`total`, `message`). |
| `GET` | `/playlists` | List every known playlist with full view data (track count, sync state, last checked, active job if any, cover presence). |
| `POST` | `/playlists/{slug}/interval` | Body `{"hours": 6}` (or `{"hours": null}` to clear). Per-playlist sync interval override. |
| `GET` | `/playlists/{slug}/runs?limit=20` | Recent run history for one playlist. |
| `DELETE` | `/playlists/{slug}?purge=false` | Stop tracking a playlist; `purge=true` also deletes files on disk. |
| `GET` | `/playlists/{slug}/cover` | Streams the playlist's extracted cover art (404 if none). |
| `POST` | `/playlists/{slug}/sync` | Body `{"enabled": true}`. Toggle scheduler sync for this playlist. |
| `POST` | `/playlists/{slug}/check` | Force a sync check now, in the background. Returns `{"id": "<job_id>"}`. |
| `POST` | `/jellyfin/scan` | Manually trigger a Jellyfin library scan. |
| `GET` | `/health` | Liveness check, also used by the Docker `HEALTHCHECK`. |

## Jellyfin integration

Crate doesn't touch Jellyfin's own database or file organization — it just:

1. Downloads/tags files into a plain folder-per-playlist layout under
   `MUSIC_ROOT`, which you point a Jellyfin music library at.
2. Optionally calls Jellyfin's API to trigger a library rescan after a pull
   finishes, so new tracks show up without waiting for Jellyfin's own
   periodic scan.

To find your `JELLYFIN_LIBRARY_ID`: open the library in Jellyfin's web UI
and check the URL — `.../web/#/music?topParentId=<this is it>`. Leaving it
unset just means crate asks Jellyfin for a full refresh instead of a scoped
one; everything still works, it's just a bigger hammer.

## Data model / on-disk layout

```
MUSIC_ROOT/
├── <slug>/                  # one folder per playlist, e.g. "lofi-beats"
│   ├── 01 - Track Name.mp3
│   ├── 02 - Another Track.mp3
│   ├── cover.jpg             # extracted from embedded ID3 art, if present
│   └── <slug>.m3u
└── .crate/
    ├── state.db              # SQLite: playlists, jobs, runs, tracks
    └── archives/
        └── <slug>.txt        # yt-dlp download archive (video ids already pulled)
```

`state.db` (`crate/db.py`) has four tables:

- **`playlists`** — one row per tracked playlist: slug, title, source URL,
  sync flag, per-playlist interval override, last-checked timestamp.
- **`jobs`** — every download/check job ever run, with live `current`/
  `total` progress columns polled by the UI (or streamed over SSE) while
  it's in flight.
- **`runs`** — full history of completed sync runs per playlist
  (added/skipped/failed counts, error if any) — not just the latest one.
- **`tracks`** — every track ever added to a playlist, keyed by
  `(slug, video_id)`. Exists specifically to support `PRUNE_REMOVED`: without
  knowing what was added and when, there'd be no safe way to tell "gone
  from the source playlist" apart from "never was in it."

## Running from source

```
git clone <this repo>
cd crate
pip install -e .

export MUSIC_ROOT=/tmp/crate-dev   # or wherever
crate pull "https://youtube.com/playlist?list=..."   # try the CLI
uvicorn crate.api:app --reload --port 8000            # or run the web/API
```

Requires `ffmpeg` and `rsgain` on `PATH` for audio conversion and loudness
normalization respectively — both are baked into the Docker image already;
if you're running straight from source you'll need to install them
yourself (`apt install ffmpeg`, then grab an `rsgain` release from
[complexlogic/rsgain](https://github.com/complexlogic/rsgain/releases)).

## Building the image yourself

Normally you don't need to — `docker-compose.yml` pulls
`ghcr.io/nikolasdmn/crate:latest`, built automatically by
[`.github/workflows/docker-build.yml`](.github/workflows/docker-build.yml)
on every push to `master` (plus `v*.*.*` tags, plus manual dispatch). If you
do want a local build:

```
docker build -t crate:local .
```

The `Dockerfile` is a single-stage `python:3.12-slim-bookworm` build:
`ffmpeg` from apt, `rsgain` grabbed directly from its GitHub release (not
reliably packaged for Debian yet), then `pip install .`.

## Design notes / FAQ

**Does crate touch how Jellyfin organizes media?**
No. Jellyfin reads whatever's on disk and organizes its own database/UI
around it; crate only ever writes files into `MUSIC_ROOT/<slug>/` and
optionally asks Jellyfin to rescan. Deleting crate's SQLite state doesn't
touch your files, and deleting your files doesn't touch Jellyfin's own
library database — the two are only ever connected by "files exist in a
folder Jellyfin is watching."

**How do I reset crate's state without losing downloaded music?**
Stop the container, delete `MUSIC_ROOT/.crate/` (this is the SQLite DB +
yt-dlp archives — none of your actual music), restart. Crate will treat
every playlist as brand new next time you pull it; already-downloaded
files stay right where they are, though yt-dlp will re-download anything
whose archive record was just wiped unless you also keep the old
`archives/<slug>.txt` files around.

**Why a fake albumartist instead of trying to match real metadata?**
See [How it works](#how-it-works) — matching real per-track metadata means
Jellyfin fragments one playlist across a dozen "albums" based on whatever
each video happens to claim. Forcing a shared, deliberately artificial
album/albumartist per playlist folder is the simplest way to get Jellyfin
to treat "this playlist" as one browsable unit.

**Why does `crate pull` on an already-fully-downloaded single video
sometimes say `0 new track(s), 1 already had` instead of just silently
doing nothing?**
That's `downloader.py` working around a real yt-dlp quirk: for a lone
non-playlist video that's already in the download archive, `extract_info`
returns `None` outright instead of a dict describing a skipped entry.
Crate falls back to a flat-extraction probe in that case specifically so
skipped/failed counts stay accurate instead of silently reporting zero.

**Is there retention/cleanup for tracks removed from the source playlist?**
Opt-in via `PRUNE_REMOVED` (default `false`). Off by default because
"YouTube playlist shrank" and "I don't want to lose local files" are both
completely reasonable expectations, and silently deleting music because
someone else edited a playlist you don't control felt like the wrong
default.

## Troubleshooting

**`docker compose up` fails with `denied` pulling the GHCR image.**
The package is private. `docker login ghcr.io -u <github-username>` on the
host, using a classic Personal Access Token with the `read:packages` scope
as the password — your regular GitHub password won't work here.

**`docker compose up` fails with `manifest unknown`.**
The image was never actually built for the tag you're pulling — check that
[`.github/workflows/docker-build.yml`](.github/workflows/docker-build.yml)
has actually run (Actions tab) and that its `on.push.branches` matches your
repo's real default branch name (`master` here, not `main`).

**A playlist shows the wrong track count / no cover art.**
Track count is a live `glob("*.mp3")` over `MUSIC_ROOT/<slug>/` — if it
looks wrong, check that `MUSIC_ROOT` inside the container actually points
at the volume you think it does. Cover art only appears if at least one
downloaded track had embedded ID3 art to extract; not every YouTube upload
has any.
