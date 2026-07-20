# Crate — YouTube Playlist → Jellyfin Automation

*(working name — swap for whatever you like; used throughout this doc as the CLI/binary/image name)*

**Purpose:** A self-hosted, single-container service that downloads YouTube playlists as audio (via yt-dlp), applies ReplayGain, drops them into one shared "music-misc" root separate from the Lidarr-managed library, and registers them as Jellyfin playlists automatically — usable both via CLI/cron (scheduled pulls) and a mobile-friendly web UI for on-demand grabs. Playlists can also be marked as "synced," meaning Crate periodically re-checks them for newly added tracks on their own schedule.

---

## 1. Goals

- Keep this entirely separate from the Lidarr/slskd/soularr pipeline — no interaction with the managed FLAC library.
- No new root folders beyond the one you already planned (`music-misc`). Everything — tracks and playlist files — lives under that single root.
- Two entry points into the same core logic:
  1. **CLI**, runnable via cron/systemd timer, for scheduled downloads and sync checks.
  2. **Web UI**, optimized for mobile (paste a link, tap go), for ad-hoc downloads and toggling sync on/off per playlist.
- Per-playlist **sync toggle**: any downloaded playlist can be marked "synced," meaning a recurring job checks it for newly added source tracks and pulls only what's new. Un-synced playlists are one-and-done downloads that are never revisited automatically.
- ReplayGain applied via `rsgain` immediately after each download batch, so mix tracks behave consistently alongside your properly-tagged FLAC library.
- Auto-generate/update an M3U playlist file per YouTube playlist and make Jellyfin aware of it.
- Idempotent: re-running/syncing a playlist only pulls new tracks, doesn't re-download or duplicate.
- Ships as **one Docker image** — CLI, API, and web UI all bundled together, no multi-container split.

---

## 2. Architecture

One container on the existing `main-net` Docker network, following your `.env` (`DOMAIN`, `DATA_PATH`, `TZ`) convention.

```
┌─────────────────────────────────────────────────────────┐
│                        crate (single image)               │
│                                                             │
│   web UI  ──┐                                              │
│             ├──▶  core app (FastAPI, serves API + UI)      │
│   CLI    ───┘        │                                     │
│                       ├─▶ yt-dlp (download)                │
│                       ├─▶ rsgain (tag ReplayGain)           │
│                       ├─▶ M3U writer                        │
│                       ├─▶ Jellyfin API client                │
│                       └─▶ internal scheduler (sync jobs)     │
└─────────────────────────────────────────────────────────┘
                                 │
                                 ▼
                    ${DATA_PATH}/music-misc/<playlist-name>/*.mp3
                    ${DATA_PATH}/music-misc/playlists/*.m3u
```

- **Everything lives in one image.** FastAPI serves both the JSON API and the web UI (Jinja templates or a small bundled static SPA); the CLI is a thin wrapper that either shells into the same Python package directly or hits `localhost` inside the container — no separate service, no separate compose entry.
- **Internal scheduler**: rather than relying purely on host cron, the container runs a lightweight in-process scheduler (e.g. APScheduler) that wakes up periodically and checks which playlists are flagged `synced=true`, pulling new tracks for those. Host cron can still be used to trigger one-off `crate pull` runs for non-synced ad hoc grabs if you prefer that over the web UI.
- **yt-dlp** and **rsgain** are just binaries/libraries installed in the same image, invoked as subprocesses — no isolation needed for this workload.

### Folder layout (single root, no new mounts)

```
${DATA_PATH}/music-misc/
├── playlists/                     # .m3u files, watched/generated here
│   ├── road-trip.m3u
│   └── old-genre-dump.m3u
├── road-trip/                     # tracks per playlist, folder name = playlist name
│   ├── 01 - track.mp3
│   └── 02 - track.mp3
└── old-genre-dump/
    └── ...
```

Jellyfin only needs the one `music-misc` library pointed at this root (playlists subfolder can be excluded from the music library's track scan if Jellyfin flags the .m3u files as odd content, or just let Jellyfin ignore non-audio files there — worth checking during implementation).

---

## 3. Core workflow (shared by CLI, web UI, and sync jobs)

1. Input: a YouTube playlist URL (manual submit, CLI arg, or a scheduled sync check for a playlist already marked `synced`).
2. yt-dlp downloads new tracks only (`--download-archive` to track what's already been pulled per playlist) as MP3, into `${DATA_PATH}/music-misc/<sanitized-playlist-title>/`.
3. Basic ID3 tagging pass (title, artist if parseable, track number) from yt-dlp's metadata/filename — this is intentionally "quick and dirty," not a full library-grade tagging pass like Lidarr does.
   - **Optional MusicBrainz enrichment** (config flag, default on if it stays cheap to implement): after the basic pass, attempt a lookup against the MusicBrainz API using the parsed title/artist to fill in missing fields (proper artist, album if it exists, cover art). If no confident match is found, silently fall back to the basic tags rather than blocking or erroring — this is a best-effort enhancement, not a requirement, since a lot of this content (random rips, live sets, playlist-only mixes) won't have clean MusicBrainz entries anyway. Skippable per-playlist or globally via a `musicbrainz_lookup: bool` setting if it turns out to meaningfully slow down downloads.
4. **Run `rsgain` on the newly downloaded batch** (track-level ReplayGain via `rsgain easy` or `rsgain custom` depending on desired album-vs-track scope per playlist folder). Only the new files need processing on a sync run; a full playlist re-scan of gain tags happens on first download.
5. Script (re)generates the `.m3u` file for that playlist, written to `${DATA_PATH}/music-misc/playlists/`.
6. Call Jellyfin's API to trigger a library scan on the `music-misc` library (or the specific path) so new tracks/playlist changes appear without waiting for the next scheduled scan.
7. Log result (tracks added, skipped, failed) — surfaced in the web UI and in CLI stdout/log file.

### Sync behavior

- Each playlist has a `synced: bool` flag, toggleable from the web UI (per-playlist switch) or via CLI (`crate sync enable <playlist>` / `crate sync disable <playlist>`).
- Synced playlists are checked on an interval (configurable globally, e.g. every 6/12/24h, or per-playlist if you want finer control later) by the internal scheduler — re-running the same core workflow above (steps 1–7), which naturally no-ops on tracks already in the archive.
- Un-synced playlists are downloaded once and left alone — no background checks, no wasted yt-dlp calls.
- Web UI playlist list shows each playlist's sync state with a toggle, last-checked timestamp, and a manual "check now" button that runs an out-of-band sync regardless of the schedule.

---

## 4. CLI

```
crate pull <youtube-playlist-url>          # one-off pull, not marked synced
crate sync enable <playlist-name>          # mark an existing playlist for periodic re-checks
crate sync disable <playlist-name>         # stop periodic re-checks
crate sync check <playlist-name>           # force an out-of-band sync run now
crate sync list                            # show all playlists with sync state + last-checked
crate rescan                               # regenerate M3Us + trigger Jellyfin scan without downloading
crate status                               # show last run, per-playlist track counts
```

- The internal scheduler handles recurring sync checks automatically once a playlist is enabled — host cron isn't required for that. Host cron/systemd timers remain useful only if you want to trigger ad hoc `crate pull` batches (e.g. a fixed list of one-off URLs) outside the web UI.
- Exit codes and structured logging so failures are visible in cron mail / your monitoring (Uptime Kuma could ping the health endpoint).

---

## 5. Web UI (mobile-first)

- Single-page: URL input, big tap target for submit, live progress (poll job status endpoint or basic SSE/websocket).
- List of existing mix playlists, each row showing track count, last-checked time, a **sync on/off toggle**, and a manual "check now" button.
- No auth complexity needed if it's only reachable over Tailscale — otherwise put it behind Traefik with basic auth, matching your existing reverse proxy pattern.

---

## 6. API surface (sketch)

| Method | Endpoint | Purpose |
|---|---|---|
| POST | `/jobs` | Submit a playlist URL to download |
| GET | `/jobs/{id}` | Poll job status |
| GET | `/playlists` | List known mix playlists + metadata (incl. sync state, last-checked) |
| POST | `/playlists/{name}/sync` | Enable/disable sync flag for a playlist (body: `{"enabled": true/false}`) |
| POST | `/playlists/{name}/check` | Force an out-of-band sync check now |
| POST | `/jellyfin/scan` | Manually trigger Jellyfin library scan |
| GET | `/health` | Health check (for Uptime Kuma) |

---

## 7. Open questions to resolve before implementation

- Should the CLI talk to the API over HTTP, or share a Python library directly (simpler, no network dependency, but less "two clients, one backend" clean)?
- Playlist naming collisions — what happens if two YouTube playlists share a title? (Likely: suffix with a short hash or the YouTube playlist ID.)
- Jellyfin playlist ownership: Jellyfin playlists have a user attached — does this run as a dedicated service user, or your own account?
- MP3 bitrate/quality default (192k? 320k? source-dependent via yt-dlp's `-x --audio-format mp3 --audio-quality`)?
- rsgain mode: track gain vs. album gain per playlist folder — probably track gain by default, since these are mixed-source dumps rather than cohesive albums.
- Sync check interval: one global default, or configurable per playlist from the start?
- MusicBrainz lookups are rate-limited (1 req/sec on the public API) — fine for small batches, but a large playlist's first sync could take a while if enrichment is on. Worth a per-track timeout/skip so one bad match doesn't stall the whole batch.
- Retention: do tracks removed from the source YouTube playlist get cleaned up locally on sync, or only ever added-to, never pruned?

---

## 8. Docker Compose skeleton (to flesh out later)

Single service, single image — CLI, API, and web UI all bundled in one build.

```yaml
services:
  crate:
    build: ./crate
    networks: [main-net]
    volumes:
      - ${DATA_PATH}/music-misc:/data/music-misc
    environment:
      - TZ=${TZ}
      - JELLYFIN_URL=
      - JELLYFIN_API_KEY=
      - SYNC_INTERVAL_HOURS=12
    restart: unless-stopped
    labels:
      - traefik.enable=true
      - traefik.http.routers.crate.rule=Host(`crate.${DOMAIN}`)

networks:
  main-net:
    external: true
```

CLI usage against the running container, e.g. from host cron for ad hoc batches:

```bash
docker exec crate crate pull "<youtube-playlist-url>"
```
