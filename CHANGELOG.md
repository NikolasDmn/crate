# Changelog

All notable changes to this project are documented here. Format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). This project uses
[semantic versioning](https://semver.org/).

## [0.1.0] - 2026-07-20

First tagged release. Not yet covered by automated tests, so treat as an
early but working MVP rather than a hardened v1.

### Added

- Core pull/sync workflow: give crate a YouTube playlist URL and it
  downloads new tracks as MP3s via yt-dlp, tags them, extracts cover art,
  applies ReplayGain loudness normalization, writes an `.m3u`, and can
  trigger a Jellyfin library rescan.
- A shared album/albumartist stamp per playlist folder so Jellyfin groups
  a whole playlist as one browsable release instead of scattering tracks
  across whatever metadata each source video claims.
- Per-playlist sync: mark a playlist "synced" and a background scheduler
  re-checks it on an interval (global default or per-playlist override),
  pulling only new tracks. Off by default, opt-in `PRUNE_REMOVED` deletes
  local tracks that later disappear from the source playlist.
- A web UI (`crate/web/`): paste one or several playlist URLs, watch live
  download progress, browse a shelf of tracked playlists grouped by sync
  state with search/sort. Progress updates over Server-Sent Events and
  survives a page reload mid-download.
- A CLI (`crate` console script) and a JSON API (`crate/api.py`) sharing
  the same core and SQLite state as the web UI.
- Docker image published to GHCR on push via GitHub Actions, with a
  `docker-compose.yml` for deployment.
