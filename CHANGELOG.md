# Changelog

All notable changes to this project are documented here. Format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). This project uses
[semantic versioning](https://semver.org/).

## [0.2.2] - 2026-07-24

### Fixed

- 0.2.1's fix for the deletion bug went too far: requiring crate to verify
  a matched path exists from its own filesystem view, *before* the quality
  gate even ran, meant dedupe never fired at all for anyone whose media
  server mounts the same storage at a different in-container path than
  crate's own `MUSIC_ROOT` (the same topology that caused the original
  bug) — the exact scenario the fix was supposed to make safe instead
  silently went blind. Path/inode checks are now used only to positively
  rule a candidate *out* (confirmed self, or confirmed still crate's own)
  and never to require a candidate *in* — when the path can't be verified,
  the quality gate alone decides, which is what actually protected against
  the original self-deletion bug in the first place (a self-match can
  never be strictly higher bitrate than itself).
- Added `JELLYFIN_PATH_FROM` / `JELLYFIN_PATH_TO` (Sonarr/Radarr-style
  remote path mapping) so crate can translate Jellyfin's reported paths
  into its own filesystem view when the two differ. This restores full
  device+inode self-verification and lets deduped/skipped tracks actually
  show up in the generated `.m3u` (without it, dedupe decisions still work
  off the quality gate alone, but such a track won't appear in the `.m3u`
  since crate has no working path to write for it).

## [0.2.1] - 2026-07-24

### Fixed

- **Critical: duplicate-detection sync could delete an entire playlist's
  local files.** `_reconcile_duplicates`'s only defense against a
  self-match (crate's own file, freshly indexed by the media server,
  matching itself in a search) was checking whether the reported path's
  string started with `MUSIC_ROOT`. That check silently fails whenever
  Jellyfin/Navidrome mounts the same underlying storage at a *different*
  in-container path than crate's own `MUSIC_ROOT` (a very common setup,
  e.g. separate app containers each mounting the same host directory under
  their own path) — every local track then looked like a duplicate of
  itself and got deleted on the very next sync. Fixed by (1) requiring
  crate to actually see and verify the reported file from its own
  filesystem (`match.exists()`), (2) comparing by device+inode
  (`Path.samefile`) instead of path strings to detect a self-match
  regardless of mount-path differences, and (3) a new quality gate: a
  match is now only ever acted on if it's lossless, strictly higher
  bitrate than `AUDIO_QUALITY`, or corroborated by more than one
  independently-found copy — a single equal-or-lower-quality match no
  longer triggers a skip or delete at all. See [Duplicate
  detection](README.md#duplicate-detection).

**If you're running 0.2.0 with a dedupe-capable backend configured,
upgrade immediately** and re-run a sync check on any playlist you suspect
was affected — crate's existing self-healing (a track pointing at a file
it can no longer find gets its record cleared and is treated as new
again) will redownload anything wrongly deleted, since the source is
still just a YouTube playlist.

## [0.2.0] - 2026-07-24

### Added

- Duplicate detection: before downloading a track, crate checks the
  configured media server library by normalized title+artist and skips it
  if a match exists, pointing the `.m3u` at the existing file instead of
  downloading a second copy. Every sync also re-checks already-downloaded
  tracks, so a song added to the library by hand later gets deleted
  locally and repointed too. A containment check guarantees a match is
  never acted on unless it resolves outside `MUSIC_ROOT` entirely, so a
  freshly-scanned playlist can never "discover" itself and self-delete.
  Opt out with `DEDUPE_ENABLED=false`.
- Navidrome support as an alternative to Jellyfin for library scanning and
  duplicate detection (Subsonic API, token auth). Crate supports exactly
  one media server backend at a time and refuses to start if both are
  configured.
- Backend auto-migration: switching between Jellyfin and Navidrome (env
  vars + restart) is detected automatically, and every known playlist is
  eagerly re-synced against the new backend right away instead of waiting
  for the normal sync schedule.

### Changed

- `.m3u` generation and playlist track counts are now driven by the
  `tracks` table instead of globbing the playlist folder, since a
  duplicate-matched track can live outside it.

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
