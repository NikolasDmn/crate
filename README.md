# crate

### Paste a playlist. Get a library.

Crate turns a YouTube playlist into a tagged, cover-arted MP3 album in your
Jellyfin library, and keeps it that way on a schedule if you want.

<p align="center">
  <img src="docs/screenshot.png" alt="crate's web UI: a terminal-styled shelf of synced and one-off playlists, each with a live download progress bar" width="420">
</p>

```
$ crate pull "https://youtube.com/playlist?list=..."
'Lofi Beats to Relax/Study to' (lofi-beats): 41 new track(s), 3 already had
```

## Who this is for

**People moving to self-hosted music who are stuck on the migration step.**
Standing up Jellyfin/Navidrome/whatever is the easy part. What actually
stalls people is getting years of playlists into it without manually
re-downloading and re-tagging every track by hand. Crate is that migration
path: point it at a playlist, it becomes a real library entry.

**People who want their listening available offline without buying whole
albums for it.** A lot of what people actually listen to is scattered
across single uploads, DJ sets, one-off covers, and mixes that don't exist
as an "album" anywhere and aren't worth manually downloading and tagging
one at a time. They're exactly the kind of thing you want on a phone with
no signal, and crate handles that scattered, infrequent stuff at the same
"paste a link" cost as a full playlist.

Crate isn't for people who want deep per-track metadata curation, or a
Spotify replacement for new-release listening. It's built around the
YouTube-playlist workflow specifically.

## At a glance

| | |
|---|---|
| **Input** | Any YouTube playlist (or single video) URL |
| **Output** | Tagged, cover-arted, loudness-normalized MP3s + an `.m3u`, ready for Jellyfin |
| **Interfaces** | Web UI, CLI, and a JSON/SSE API, all three onto one shared core |
| **Staying in sync** | Optional per-playlist scheduled re-checks, add-only by default |
| **Deployment** | One Docker container, prebuilt image on GHCR |

---

## Contents

- [Who this is for](#who-this-is-for)
- [At a glance](#at-a-glance)
- [What it does](#what-it-does)
- [How it works](#how-it-works)
- [Quick start (Docker)](#quick-start-docker)
- [Configuration reference](#configuration-reference)
- [Web UI](#web-ui)
- [CLI reference](#cli-reference)
- [HTTP API reference](#http-api-reference)
- [Media server integration](#media-server-integration)
- [Duplicate detection](#duplicate-detection)
- [Data model / on-disk layout](#data-model--on-disk-layout)
- [Running from source](#running-from-source)
- [Building the image yourself](#building-the-image-yourself)
- [Design notes / FAQ](#design-notes--faq)
- [Troubleshooting](#troubleshooting)

---

## What it does

1. You give crate a YouTube playlist URL (via the web UI, the CLI, or the
   API).
2. If a media server backend is configured (Jellyfin or Navidrome), each
   track is first checked against that library — see [Duplicate
   detection](#duplicate-detection) — and skipped (no download) if it's
   already there. Everything else downloads
   as an MP3 (`yt-dlp`) and gets tagged (`mutagen`). It stamps a
   fake-but-consistent album/albumartist across the whole folder so
   Jellyfin treats the playlist as one cohesive album instead of scattering
   tracks across whatever real album metadata each video happens to claim,
   extracts embedded cover art to `cover.jpg`/`.png`, and loudness-normalizes
   the folder (`rsgain`).
3. It writes an `.m3u` for the playlist — including, for any skipped
   duplicate, the existing file's real path rather than a local one — and
   (optionally) pokes your media server to rescan.
4. If you mark the playlist "synced," a background scheduler periodically
   re-checks the source YouTube playlist and pulls down anything new. Every
   sync also re-runs [duplicate detection](#duplicate-detection) against
   already-downloaded tracks, so a song you later add to your library
   yourself still gets deduplicated after the fact. Already-downloaded tracks are
   never re-fetched (`yt-dlp`'s download archive), and by default nothing
   is ever deleted for other reasons even if it disappears
   upstream (see [`PRUNE_REMOVED`](#configuration-reference)).

Everything above runs through one shared core (`crate/core.py`). The web UI,
the CLI, and the API are three different front doors onto that same logic,
not three separate implementations.

## How it works

```
                     ┌─────────────┐
   playlist URL ───▶ │  core.py    │
                     │  (orchestr- │──▶ yt-dlp (download + archive)
                     │  ation)     │──▶ tagging.py (mutagen + cover art)
                     └──────┬──────┘──▶ rsgain (loudness normalization)
                            │        ──▶ mediaserver.py (dedupe + scan trigger)
                 ┌──────────┼──────────┐
                 ▼          ▼          ▼
             CLI (cli.py) API (api.py) scheduler.py
                            │               │
                            ▼               ▼
                       jobs.py ◀── shared job runner ──▶ events.py (SSE)
                            │
                            ▼
                        db.py (SQLite: playlists, jobs, runs, tracks, meta)
```

A few implementation details worth knowing if you're reading the code:

`jobs.py`'s `run_pull_job` and `run_check_job` are the only path that
actually runs a download and updates job/run state. Both the API's
background tasks and the scheduler's periodic check go through them, so a
scheduler-triggered sync is just as visible (same progress bar, same SSE
broadcast) as one you started by hand.

`core.py` keeps an in-process `threading.Lock` per playlist slug, so a
manual "check now" and a scheduler tick can't race on the same yt-dlp
download archive.

`GET /events` is a hand-rolled Server-Sent Events endpoint (`events.py`,
plain `asyncio.Queue` and `call_soon_threadsafe`, no extra dependency). The
web UI subscribes to it once on load, so job progress and playlist changes
show up live, including ones the scheduler triggered while your tab was
just sitting there. Reloading mid-download doesn't lose the progress bar
either: the server stamps in-flight job state onto the page on render, and
the client repaints immediately, before the SSE connection even opens.

The "album" Jellyfin sees is fake on purpose. Jellyfin wants to match music
to a canonical album and artist, and a YouTube playlist usually isn't one.
Rather than fight that matching, crate stamps every track in a playlist's
folder with the same album (the playlist title) and the same albumartist
(`crate` by default, configurable), so Jellyfin has no choice but to group
the whole folder as one release.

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
      - NAVIDROME_URL=${NAVIDROME_URL}
      - NAVIDROME_USERNAME=${NAVIDROME_USERNAME}
      - NAVIDROME_PASSWORD=${NAVIDROME_PASSWORD}
      - NAVIDROME_MUSIC_ROOT=${NAVIDROME_MUSIC_ROOT}
      - SYNC_INTERVAL_HOURS=${SYNC_INTERVAL_HOURS:-12}
      - AUDIO_QUALITY=${AUDIO_QUALITY:-320k}
      - RSGAIN_MODE=${RSGAIN_MODE:-track}
      - MUSICBRAINZ_LOOKUP=${MUSICBRAINZ_LOOKUP:-true}
      - PRUNE_REMOVED=${PRUNE_REMOVED:-false}
      - DEDUPE_ENABLED=${DEDUPE_ENABLED:-true}
    restart: unless-stopped
```

`.env` next to it (see [`.env.example`](.env.example) for a starting
point):

```
DATA_PATH=/mnt/whatever/docker
TZ=Europe/Athens

# Pick ONE of Jellyfin or Navidrome -- crate refuses to start if both are
# configured. Leave the other section's vars blank/unset.

JELLYFIN_URL=https://jellyfin.example.com
JELLYFIN_API_KEY=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx
JELLYFIN_USER_ID=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx
JELLYFIN_LIBRARY_ID=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx

# NAVIDROME_URL=https://navidrome.example.com
# NAVIDROME_USERNAME=you
# NAVIDROME_PASSWORD=xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx
# NAVIDROME_MUSIC_ROOT=/data/music-misc

SYNC_INTERVAL_HOURS=12
AUDIO_QUALITY=320k
RSGAIN_MODE=track
MUSICBRAINZ_LOOKUP=true
PRUNE_REMOVED=false
DEDUPE_ENABLED=true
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
classic PAT (`read:packages` scope) on the host pulling the image. A plain
GitHub password won't work.

## Configuration reference

Every setting is an environment variable, backed by `crate/config.py`
(`pydantic-settings`). Nothing is required to boot; media server
integration is just silently skipped if neither Jellyfin nor Navidrome is
configured. **crate supports one media server backend at a time** — if
both Jellyfin's and Navidrome's env vars are set together, crate refuses
to start (see [Duplicate detection](#duplicate-detection)).

| Variable | Default | Meaning |
|---|---|---|
| `MUSIC_ROOT` | `/data/music-misc` | Root directory. Playlists live at `MUSIC_ROOT/<slug>`; app state (SQLite DB, yt-dlp download archives) lives under `MUSIC_ROOT/.crate/`. |
| `JELLYFIN_URL` | `""` | Base URL of your Jellyfin server. Leave unset to disable Jellyfin integration entirely. |
| `JELLYFIN_API_KEY` | `""` | Jellyfin API key (Dashboard → API Keys). |
| `JELLYFIN_USER_ID` | `""` | A Jellyfin user id. Required (alongside `JELLYFIN_URL`/`JELLYFIN_API_KEY`) for [duplicate detection](#duplicate-detection) — the library search endpoint is scoped to a user. Scanning works without it; dedupe does not. |
| `JELLYFIN_LIBRARY_ID` | `""` | Library (or item) id to scope rescans to. If unset, a full library refresh is triggered instead: slower, but works with zero extra setup. |
| `JELLYFIN_PATH_FROM` / `JELLYFIN_PATH_TO` | `""` | Remote-path-mapping pair (same idea as Sonarr/Radarr) for setups where Jellyfin mounts the same storage at a different in-container path than crate's own `MUSIC_ROOT`. See [Duplicate detection](#duplicate-detection). Leave both blank if the paths already match. |
| `NAVIDROME_URL` | `""` | Base URL of your Navidrome server. Leave unset to disable Navidrome integration entirely. Mutually exclusive with the `JELLYFIN_*` vars above. |
| `NAVIDROME_USERNAME` / `NAVIDROME_PASSWORD` | `""` | Credentials used for Subsonic token auth against Navidrome. |
| `NAVIDROME_MUSIC_ROOT` | `""` | Absolute path, from crate's own filesystem view, matching Navidrome's configured music root. Required for [duplicate detection](#duplicate-detection) — Navidrome's search API reports song paths relative to that root, not absolute. Scanning works without it; dedupe does not. |
| `SYNC_INTERVAL_HOURS` | `12.0` | Default interval between sync checks for playlists marked "synced." Override per playlist with `crate sync interval` / `POST /playlists/{slug}/interval`. |
| `SCHEDULER_POLL_MINUTES` | `15.0` | How often the in-process scheduler wakes up to check which synced playlists are due. This is polling granularity, not the sync interval itself. |
| `AUDIO_QUALITY` | `320k` | Passed straight to yt-dlp's `--audio-quality`. |
| `RSGAIN_MODE` | `track` | `track` or `album`: whether loudness normalization treats each file independently or normalizes the whole playlist folder to one consistent level. |
| `PLAYLIST_ALBUMARTIST` | `crate` | The fake albumartist stamped onto every track (see [How it works](#how-it-works)). |
| `MUSICBRAINZ_LOOKUP` | `true` | Best-effort MusicBrainz metadata enrichment per track. Rate-limited, never blocks a download on failure. |
| `MUSICBRAINZ_CONTACT` | `crate-app (no-contact-configured)` | Sent as the MusicBrainz API contact/user-agent string; MusicBrainz asks for this on any automated client. |
| `MUSICBRAINZ_TIMEOUT_SECONDS` | `5.0` | Per-lookup timeout. |
| `PRUNE_REMOVED` | `false` | If `true`, a track that disappears from the source YouTube playlist is deleted locally on the next sync. Off by default: crate only ever adds, never removes, unless you opt in. |
| `DEDUPE_ENABLED` | `true` | See [Duplicate detection](#duplicate-detection). No-ops entirely if no dedupe-capable backend is configured (Jellyfin needs `JELLYFIN_USER_ID` too; Navidrome needs `NAVIDROME_MUSIC_ROOT` too); set to `false` to disable even when one is fully set up. |
| `LOG_LEVEL` | `INFO` | Standard Python logging level. |

## Web UI

A small, mobile-first, terminal-styled single page (`crate/web/`). No
frontend framework, no build step, just `style.css` and `app.js` served
directly.

- Paste one URL or several (one per line) and each gets its own tracked
  job, with a live boxed progress meter and track counter instead of a
  generic spinner.
- The shelf lists every playlist you've pulled, grouped by sync state
  (`SYNCED` / `ONE-OFF`), with cover art pulled from the actual embedded
  album art, track count, and last-checked time.
- A search box and sort dropdown filter the shelf client-side. `/playlists`
  already returns everything up front, so there's no extra round trip.
- The page holds an `EventSource` connection to `GET /events` for the
  whole session. A scheduler-triggered sync on a playlist you're looking at
  updates in place, relative timestamps like "3m ago" tick forward every
  30 seconds without a reload, and refreshing mid-download picks the
  in-flight progress bar right back up.
- Per-playlist controls: toggle sync on or off, force a check now, or
  remove the playlist (files stay on disk unless you ask to purge them).
- Installable as a PWA (`manifest.json` plus a maskable icon), so "Add to
  Home Screen" gives it a real icon instead of a browser bookmark.

## CLI reference

Installed as the `crate` console script (`pyproject.toml`'s
`[project.scripts]`). Every command shares the same SQLite state as the web
UI/API. There's no separate CLI-only data path.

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

crate --version
    Print the installed version and exit.
```

## HTTP API reference

The same FastAPI app (`crate/api.py`) that serves the web UI also exposes a
plain JSON API: everything the UI does, you can script.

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
| `POST` | `/jellyfin/scan` | Manually trigger a scan on whichever media server backend is configured (name kept for backward compatibility; also works for Navidrome). |
| `GET` | `/health` | Liveness check (includes the running version). Also used by the Docker `HEALTHCHECK`. |

## Media server integration

Crate supports **one** media server backend at a time — Jellyfin or
Navidrome, never both (crate refuses to start if both are configured; see
`crate/mediaserver.py`). Whichever one is set up is used for both
optional library scanning and [duplicate detection](#duplicate-detection).
Crate never touches either server's own database or file organization —
it only downloads/tags files into a plain folder-per-playlist layout under
`MUSIC_ROOT`, which you point that server's music library at, and
optionally calls its API to nudge a rescan after a pull finishes.

**Jellyfin**: set `JELLYFIN_URL` + `JELLYFIN_API_KEY` (and `JELLYFIN_USER_ID`
for dedupe too). To find your `JELLYFIN_LIBRARY_ID`: open the library in
Jellyfin's web UI and check the URL: `.../web/#/music?topParentId=<this is
it>`. Leaving it unset just means crate asks Jellyfin for a full refresh
instead of a scoped one; everything still works, it's just a bigger
hammer.

**Switching backends** (Jellyfin → Navidrome or back): just change the env
vars and restart — no manual migration step. Crate remembers which backend
was active last time it ran; if it notices a change on startup, it
automatically re-syncs every known playlist right away (in the
background), reconciling previously-downloaded tracks against the new
backend instead of waiting for each playlist's normal sync schedule to
come around. First-time setup and unsetting a backend entirely don't
trigger this (there's nothing to reconcile yet in either case) — it only
fires on an actual switch between two configured backends.

**Navidrome**: set `NAVIDROME_URL` + `NAVIDROME_USERNAME` +
`NAVIDROME_PASSWORD` (and `NAVIDROME_MUSIC_ROOT` for dedupe too), using
standard Subsonic API auth. Navidrome indexes new files fast enough on its
own that the scan trigger is a nice-to-have nudge rather than something
you're likely to notice missing.

## Duplicate detection

If a dedupe-capable backend is configured (Jellyfin with `JELLYFIN_URL` +
`JELLYFIN_API_KEY` + `JELLYFIN_USER_ID`, or Navidrome with `NAVIDROME_URL`
+ `NAVIDROME_USERNAME` + `NAVIDROME_PASSWORD` + `NAVIDROME_MUSIC_ROOT`),
crate avoids downloading songs that already exist somewhere in that
library:

1. **Before downloading**, each new track is checked by title + artist
   (normalized: lowercased, punctuation/whitespace stripped, compared for
   exact equality — not fuzzy). If a genuine match is found (see below),
   the track is skipped entirely (no download) and the `.m3u` line for it
   points straight at the existing file's real path instead.
2. **On every sync** (scheduled or manual `crate sync check`), previously
   *downloaded* tracks are re-checked too. This catches a song you
   manually added to your library yourself, some time after crate had
   already downloaded its own copy. On a genuine match, **crate deletes
   its own local copy** and repoints the `.m3u` at the other file. This is
   destructive by design (that's the point — one copy of the song, not
   two); disable with `DEDUPE_ENABLED=false` if you'd rather crate never
   delete anything on your behalf.

A search hit only ever counts as a **genuine** match once it clears a
quality gate: it has to be lossless (FLAC/WAV/ALAC/APE/WV/AIFF), strictly
higher bitrate than `AUDIO_QUALITY`, or corroborated by more than one
independently-found copy. A single equal-or-lower-quality match isn't
enough on its own — crate keeps its own copy rather than replace it with
something worse, or act on one ambiguous signal. This quality requirement
is also what protects against a self-match (crate finding its own
freshly-downloaded, freshly-indexed file in the search results): a file
can never be strictly higher bitrate than itself.

On top of that, crate applies path/inode checks wherever it actually can
verify them — if it can see a real file at the reported path from its own
filesystem and confirm (by device+inode, not path string) that it's the
exact file it already has, or another crate-managed playlist's copy, that
candidate is ruled out immediately regardless of the quality gate. This is
a bonus layer, not a requirement: whether it fires depends on Jellyfin and
crate resolving to the same usable path, which isn't guaranteed. Jellyfin
may mount the same underlying storage at a completely different
in-container path than crate's own `MUSIC_ROOT` (common when each app gets
its own volume mount even for the same host directory) — in that case
crate simply can't verify the path at all, so this layer sits out and the
quality gate above is what decides. Set `JELLYFIN_PATH_FROM` /
`JELLYFIN_PATH_TO` (see Configuration reference) to bridge that gap so
verification can engage — without it, dedupe decisions still work off the
quality gate alone, but a track that gets skipped or deduped this way
won't show up in the generated `.m3u` either, since crate still can't
resolve a working path for it to write there.

If a dedupe-matched track's external file later disappears from the
backend's library (you removed or moved it), crate notices on the next
sync, drops the stale record, and re-evaluates it from scratch — either
re-downloading it for real, or finding it newly duplicated somewhere else.

Set `DEDUPE_ENABLED=false` to turn all of the above off without touching
your Jellyfin/Navidrome config. With no dedupe-capable backend configured
(or a scan-only Jellyfin setup missing `JELLYFIN_USER_ID`, or a Navidrome
setup missing `NAVIDROME_MUSIC_ROOT`), dedupe is inert regardless — crate
behaves exactly as it did before this feature existed.

## Data model / on-disk layout

```
MUSIC_ROOT/
├── <slug>/                  # one folder per playlist, e.g. "lofi-beats"
│   ├── 01 - Track Name.mp3
│   ├── 02 - Another Track.mp3
│   ├── cover.jpg             # extracted from embedded ID3 art, if present
│   └── <slug>.m3u
└── .crate/
    ├── state.db              # SQLite: playlists, jobs, runs, tracks, meta
    └── archives/
        └── <slug>.txt        # yt-dlp download archive (video ids already pulled)
```

`state.db` (`crate/db.py`) has five tables:

- **`playlists`**: one row per tracked playlist. Slug, title, source URL,
  sync flag, per-playlist interval override, last-checked timestamp.
- **`jobs`**: every download/check job ever run, with live `current`/
  `total` progress columns polled by the UI (or streamed over SSE) while
  it's in flight.
- **`runs`**: full history of completed sync runs per playlist
  (added/skipped/failed counts, error if any), not just the latest one.
- **`tracks`**: every track ever added to a playlist, keyed by
  `(slug, video_id)`. Originally existed just to support `PRUNE_REMOVED`
  (without knowing what was added and when, there'd be no safe way to tell
  "gone from the source playlist" apart from "never was in it"); now also
  the source of truth for `.m3u` generation and track counts. Each row has
  a `kind` (`local` — a real file crate downloaded and owns, under
  `MUSIC_ROOT/<slug>/`; or `external` — a [duplicate-detection](#duplicate-detection)
  match living elsewhere, which crate will never delete or move) and a
  `seq` (explicit playlist ordering, since local and external files don't
  share a common filename convention to sort by).
- **`meta`**: tiny key/value store. Currently holds one key,
  `active_backend`, so a [Jellyfin↔Navidrome switch](#media-server-integration)
  can be detected across restarts and trigger an eager re-sync.

## Running from source

```
git clone <this repo>
cd crate
pip install -e .

export MUSIC_ROOT=/tmp/crate-dev   # or wherever
crate pull "https://youtube.com/playlist?list=..."   # try the CLI
uvicorn crate.api:app --reload --port 8000            # or run the web/API
```

Requires `ffmpeg` and `rsgain` on `PATH`, for audio conversion and loudness
normalization respectively. Both are baked into the Docker image already;
running straight from source means installing them yourself
(`apt install ffmpeg`, then grab an `rsgain` release from
[complexlogic/rsgain](https://github.com/complexlogic/rsgain/releases)).

## Building the image yourself

Normally you don't need to. `docker-compose.yml` pulls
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
library database. The two are only ever connected by "files exist in a
folder Jellyfin is watching."

**How do I reset crate's state without losing downloaded music?**
Stop the container, delete `MUSIC_ROOT/.crate/` (the SQLite DB plus yt-dlp
archives, none of your actual music), restart. Crate will treat every
playlist as brand new next time you pull it; already-downloaded files stay
right where they are, though yt-dlp will re-download anything whose archive
record was just wiped unless you also keep the old `archives/<slug>.txt`
files around.

**Why a fake albumartist instead of trying to match real metadata?**
See [How it works](#how-it-works): matching real per-track metadata means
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

**What happens if Jellyfin/Navidrome is briefly unreachable during a sync?**
[Duplicate detection](#duplicate-detection) fails open: any lookup error
(timeout, connection refused, non-2xx response) is logged and treated as
"no match found," never as "confirmed duplicate." A flaky backend can only
ever cause crate to download something it might otherwise have skipped —
it can never cause a wrongful skip or a wrongful delete.

**Why can't I configure both Jellyfin and Navidrome?**
Because dedupe and scanning both need one unambiguous "ground truth" for
what's already in your library. Supporting both at once means deciding
what happens when they disagree (one has the song, the other doesn't) —
crate sidesteps that entirely by requiring exactly one backend. Pick
whichever one you actually run.

## Troubleshooting

**`docker compose up` fails with `denied` pulling the GHCR image.**
The package is private. `docker login ghcr.io -u <github-username>` on the
host, using a classic Personal Access Token with the `read:packages` scope
as the password. Your regular GitHub password won't work here.

**`docker compose up` fails with `manifest unknown`.**
The image was never actually built for the tag you're pulling. Check that
[`.github/workflows/docker-build.yml`](.github/workflows/docker-build.yml)
has actually run (Actions tab) and that its `on.push.branches` matches your
repo's real default branch name (`master` here, not `main`).

**A playlist shows the wrong track count / no cover art.**
Track count comes from the `tracks` table (both locally-downloaded and
[dedupe-matched external](#duplicate-detection) rows). If it looks wrong
for local tracks specifically, check that `MUSIC_ROOT` inside the
container actually points at the volume you think it does. Cover art only
appears if at least one downloaded track had embedded ID3 art to extract;
not every YouTube upload has any, and dedupe-matched external tracks are
never scanned for cover art since crate never touches that file.

## License

[MIT](LICENSE)
