# crate

### Your own music, on your phone.

Crate is an Android player for the music on your Jellyfin or Navidrome server,
and a small server beside it that fills the gaps: it brings your YouTube
playlists into your library and keeps them current.

<p align="center">
  <img src="docs/screenshot.png" alt="crate on a phone: recently played songs and the playlist grid" width="640">
</p>

- **The app** plays your library, online and offline. It talks to your music
  server directly and works without crate's server.
- **The server** turns YouTube playlists into tagged songs, makes daily mixes,
  lets guests add songs to the queue, and swaps downloads for better copies. It
  has a web page to look after all that. It does not play music.

## Contents

- [The phone app](#the-phone-app)
- [Quick start (Docker)](#quick-start-docker)
- [Using Navidrome](#using-navidrome)
- [Accounts](#accounts)
- [The web page](#the-web-page)
- [Extras](#extras)
- [How it works](#how-it-works)
- [Duplicate detection](#duplicate-detection)
- [Keeping yt-dlp current](#keeping-yt-dlp-current)
- [Configuration reference](#configuration-reference)
- [CLI reference](#cli-reference)
- [HTTP API reference](#http-api-reference)
- [Data model / on-disk layout](#data-model--on-disk-layout)
- [Running from source](#running-from-source)
- [Design notes / FAQ](#design-notes--faq)
- [Troubleshooting](#troubleshooting)

## The phone app

`android/` holds the app. Get the newest build from this repository's
[releases](https://github.com/NikolasDmn/crate/releases), and sign in with the
address, name and password of your Jellyfin or Navidrome server. It needs
Android 8 or newer. The app looks for a new build once a day.

What it does, briefly: gapless playing and crossfade, downloads, playlists
(yours, favourite, and ones that fill themselves), lyrics, an equaliser per
output, similar songs, casting, a sleep timer and Android Auto. Playlists you
delete can be brought back for 30 days. Every week a backup of what lives only on
the phone goes to Downloads/crate.

### Connecting it to crate's server

This adds searching, playing and keeping songs from YouTube, guests, and FLAC
upgrades for admins.

In the app, open Settings, Crate server, and type crate's address. That is all:
the app shows crate the sign-in it already has on your music server (a Jellyfin
token, or Subsonic's salted hash, never the password). Crate asks its own music
server whose it is, doesn't keep it, and gives the phone a key.

A code does the same where that can't work: an account without a password or one
that Jellyfin locks after failed sign-ins, or, with accounts off, one that isn't an admin's. On the Playlists tab, press **Connect
phone**, then **Show a code**, and scan the picture or type the code in the app. A
code works once, for ten minutes.

The app then uses its own key, stored here only as a hash. Disconnect a phone on
the same page to cut it off. With accounts on, the phone sees what its owner may
see, and loses access when that account is removed from the media server.

If a login proxy such as Authentik guards crate, let the path `/app/api/` through
without its login page (in Authentik: the proxy provider's **Unauthenticated
Paths**, `^/app/api/.*`). Crate checks the phone's key on every request there, and
wrong codes and sign-ins are limited to eight per ten minutes. This means a music
server account is enough to connect a phone, without the proxy's own login. To
allow only codes, which can only be made behind the proxy, keep
`/app/api/sign-in` closed there. Set `PUBLIC_URL` if the address
shown with the code isn't the one your phone can reach.

### Android Auto

Android Auto hides apps that don't come from Google Play until you allow them, once
per phone: open Android Auto's settings on the phone, tap **Version** ten times to
unlock the developer settings, then turn on **Unknown sources** there. Crate then
shows among the car's media apps. Without a connection it offers only the songs that
are on the phone.

### Guests

Open the queue in the app and press the QR button. Whoever scans the code gets a
page to search for songs and add them to your queue, without an app or an account.
Nothing is saved, and the page ends when you stop it or sign out.

The page is on crate, at an address that starts with `/guest/`, so guests can use
any network that reaches crate, mobile data included. If a login proxy guards
crate, let that path through as well. The address holds a secret that ends with
the page, and one guest can add ten songs in ten minutes.

## Quick start (Docker)

You need Docker with Compose, and a running Jellyfin or Navidrome server that
can read the folder crate writes to. Crate downloads songs into one folder
(`music-misc`), and your media server plays them from there. Prebuilt images
are on GHCR, so there is nothing to build.

### 1. Make a folder for crate

```
mkdir crate && cd crate
```

### 2. Create `docker-compose.yml`

This is a complete file for **Jellyfin**. It works as it is once you fill in
the `.env` file in step 3.

```yaml
services:
  crate:
    image: ghcr.io/nikolasdmn/crate:latest
    restart: unless-stopped
    ports:
      - "8000:8000"
    volumes:
      # crate's music folder. Your media server must be able to read it too.
      - ${MUSIC_DIR}:/data/music-misc
    environment:
      - TZ=${TZ:-UTC}
      - MEDIA_SERVER=jellyfin
      - JELLYFIN_URL=${JELLYFIN_URL}
      - JELLYFIN_API_KEY=${JELLYFIN_API_KEY}
      - JELLYFIN_USER_ID=${JELLYFIN_USER_ID}
      # Optional. See the table in "Configuration reference".
      - JELLYFIN_LIBRARY_ID=${JELLYFIN_LIBRARY_ID:-}
      - EXTERNAL_LIBRARY_IDS=${EXTERNAL_LIBRARY_IDS:-}
      - AUTH_MODE=${AUTH_MODE:-off}
      - AUTH_TRUSTED_PROXIES=${AUTH_TRUSTED_PROXIES:-}
      - AUTH_PROXY_HEADER=${AUTH_PROXY_HEADER:-X-authentik-username}
      - AUTH_SESSION_DAYS=${AUTH_SESSION_DAYS:-30}
      - AUTH_SERVICE_TOKEN=${AUTH_SERVICE_TOKEN:-}
      - SYNC_INTERVAL_HOURS=${SYNC_INTERVAL_HOURS:-12}
      - AUDIO_FORMAT=${AUDIO_FORMAT:-m4a}
      - AUDIO_QUALITY=${AUDIO_QUALITY:-320k}
```

For **Navidrome**, swap the media server lines for these:

```yaml
      - MEDIA_SERVER=navidrome
      - NAVIDROME_URL=${NAVIDROME_URL}
      - NAVIDROME_USERNAME=${NAVIDROME_USERNAME}
      - NAVIDROME_PASSWORD=${NAVIDROME_PASSWORD}
      - NAVIDROME_MUSIC_ROOT=${NAVIDROME_MUSIC_ROOT:-}
```

Pick one server. Crate refuses to start if both are filled in. Navidrome
needs a few more steps, listed in [Using Navidrome](#using-navidrome).

### 3. Create `.env` next to it

```
# A folder on the host. Create it first. Your media server needs to see it too.
MUSIC_DIR=/srv/music-misc
TZ=Europe/London

# Jellyfin: Dashboard > API Keys > add a key.
JELLYFIN_URL=http://192.168.1.10:8096
JELLYFIN_API_KEY=paste-your-key-here
# Your user's id: Dashboard > Users > click the user, and copy the
# "userId=" part of the address bar.
JELLYFIN_USER_ID=paste-user-id-here
```

Do not commit this file, because it holds your API key. The optional ids
(`JELLYFIN_LIBRARY_ID`, `EXTERNAL_LIBRARY_IDS`) can stay empty on a first run.
See [Configuration reference](#configuration-reference) for what they do.
[`.env.example`](.env.example) lists every variable.

### 4. Let your media server see the folder

Add `MUSIC_DIR` as a **Music library** in Jellyfin (Dashboard > Libraries),
or as a folder in Navidrome's music path. If your media server runs in
Docker, mount the same host folder into its container too. Playlists then
show up in Jellyfin's Playlists tab with no copy step.

### 5. Start it

```
docker compose up -d
docker compose logs -f crate
```

Open `http://<host>:8000`, switch YouTube on under **Extras**, paste a YouTube
playlist link and press **Pull**. Then connect [the phone app](#the-phone-app).

### Good to know

- **Crate has no login by default.** Keep port 8000 on your home network, put
  it behind a reverse proxy that asks for a password, or turn on
  [Accounts](#accounts). Do not expose it directly to the internet without one
  of the last two.
- **To update**, run `docker compose pull && docker compose up -d`. Your
  playlists and settings live in the music folder, so they survive.
- **Pin a version** with `ghcr.io/nikolasdmn/crate:0.4` instead of `:latest`
  if you want updates only when you choose.
- If `docker compose pull` says `denied`, see [Troubleshooting](#troubleshooting).

## Using Navidrome

Set `MEDIA_SERVER=navidrome` plus `NAVIDROME_URL`, `NAVIDROME_USERNAME` and
`NAVIDROME_PASSWORD`. Search, covers, scans and keeping songs all
work through Navidrome's Subsonic API.

- **Playlists.** crate keeps writing its `.m3u` files, and Navidrome imports
  them as playlists for the user that owns the import (the admin), so log in
  as the admin. Each file carries a `#PLAYLIST:` line so Navidrome shows the
  playlist's real name. Navidrome must see crate's music folder as a library,
  and its playlist import must be on (`ND_PLAYLISTSPATH` covers `playlists/`).
- **Own-library matching.** Make crate's folder its own Navidrome library and
  put the ids of your other libraries in `EXTERNAL_LIBRARY_IDS` (Navidrome
  0.58 or newer for several libraries). In Navidrome open Settings > Players,
  pick the `crate` player and turn on "Report Real Path", otherwise
  Navidrome reports made-up paths and crate skips matching (it logs a warning).
  The player appears after crate's first request. To have it on from the
  start, set `ND_SUBSONIC_DEFAULTREPORTREALPATH=true` in Navidrome.
- Durations from Navidrome are whole seconds. Matching still works within the
  usual tolerances.
- `JELLYFIN_*` settings are ignored in this mode.

## Accounts

By default crate has no accounts and everyone who can reach it sees every
playlist. With accounts on, the music library and downloads stay shared, and
each person has their own playlists that nobody else sees in crate.

| `AUTH_MODE` | Sign-in |
|---|---|
| `off` (default) | None. |
| `server` | Your Jellyfin or Navidrome name and password, on crate's own page. Users without a password can't sign in. |
| `proxy` | A reverse proxy such as Authentik signs people in and tells crate who they are. |

For `proxy`, crate has to know the name really came from your sign-in, or
anyone who can reach crate could claim to be anyone. Crate refuses to start
without one of these:

**With authentik (best): check its signed token.** Your proxy's forward auth
must pass the `X-authentik-jwt` header through. No address is pinned, and a
made-up header is refused.

- `AUTH_JWT_SECRET`: the client secret of crate's proxy provider.
- `AUTH_JWT_ISSUER`: `https://<authentik>/application/o/<app slug>/`.
- `AUTH_JWT_AUDIENCE`: the provider's client ID.

The admin API (`/api/v3/providers/proxy/`) shows the client ID, and
`/api/v3/providers/oauth2/<pk>/` the secret. The token's `preferred_username`
must be the person's media server user name.

**Any other proxy: trust its address.** Set `AUTH_TRUSTED_PROXIES` to the
proxy's address or network (for example `172.20.0.5`). Anything inside that
range can claim to be anyone, so keep it narrow. The name comes from
`AUTH_PROXY_HEADER` (default `X-authentik-username`). Set together with the
token settings, both checks must pass.

If you start crate with your own command, keep uvicorn's `--no-proxy-headers`.

A proxy in front of crate must keep the `Host` header (or set
`X-Forwarded-Host`), or sign-in and every change is refused as cross-site. In
`server` mode behind a proxy, set `AUTH_TRUSTED_PROXIES` too, so the sign-in
limit counts each person's own address.

**Monitoring scripts** can't sign in. Set `AUTH_SERVICE_TOKEN` to at least 24
random characters (`openssl rand -hex 32`) and send it as
`X-Crate-Service-Token`. It only allows `GET /playlists` (the server owner's
playlists). `/health` and `GET /fingerprint/status` (counts and progress only)
need nothing.

**What happens to your playlists.** Everything that exists when you turn
accounts on belongs to the server owner: the `JELLYFIN_USER_ID` user, or
`NAVIDROME_USERNAME`. Nothing is moved, and crate copies its database to
`.crate/state.db.pre-accounts` before changing it. Turning accounts off again
shows everyone's playlists to everyone.

**Jellyfin.** Needs native playlists (the default). People need access to
crate's music library, or their playlists look empty. Personal playlists are
created private. Playlists crate made earlier are public: in `server` mode they
are made private the first time their owner signs in; in `proxy` mode, open each
one in Jellyfin and turn off public access. Jellyfin administrators can manage
users and are outside what crate controls.

**Navidrome.** Crate hands each imported playlist to its owner within a couple
of minutes of the scan. Navidrome administrators can see every playlist.

Admins (and the server owner) alone can use reconcile, fingerprinting,
library scans and FLAC upgrades, and purge files. Daily mixes belong to the
server owner.

## The web page

The page at `/` is for looking after the library. It works on a phone and a
computer, and can be added to the home screen. Playing is the app's job.

- **Playlists.** Paste one or more YouTube links to import them. **More** on a
  playlist turns its sync on or off, checks it now, or removes it (the songs stay
  on disk). Open a playlist to see its songs, or to take off one you added by hand.
- **Add songs.** One search box over your library and YouTube Music. Tap a song to
  put it on a playlist. A song you already own is added at once; one from YouTube is
  first checked against your library by name, then downloaded, and checked again by
  sound. Whichever copy you own is the one that is added.
- **Add to phone's queue**, in the same menu, plays a song on your phone after the
  others you added. The phone takes it while the app is open, or while it plays on
  Wi-Fi. Each person reaches only their own phone.
- **Activity.** Imports and added songs with live progress. Admins also see how the
  scheduled jobs went, which songs the swap left alone, and the trash: songs
  removed by a swap or a prune stay restorable for `TRASH_DAYS` days.
- **Library copies** (admins). Downloads your own library already has, which file
  would replace each, and why others can't be swapped. You choose.
- **Connect phone** and **Extras**, see [the phone app](#the-phone-app) and below.

Songs you add by hand to a synced playlist, here or in Jellyfin or Navidrome,
survive its next sync. With the page installed on Android (it needs HTTPS), a
playlist can be shared to it from the YouTube app.

## Extras

Each has a switch under **Extras** on the Playlists tab, for admins. An extra that
needs another service shows up once its settings are filled in, and is then on.

| Extra | Needs | New install |
|---|---|---|
| YouTube | nothing | off |
| Swap for library copies | `EXTERNAL_LIBRARY_IDS`, fingerprints | off |
| Maloja | `MALOJA_URL` | on once set |
| Lidarr | `LIDARR_URL`, `LIDARR_API_KEY` | on once set |
| Daily mixes | `LISTENBRAINZ_USER` | on once set |
| Discord | `DISCORD_WEBHOOK_URL` | on once set |

A server that ran before these switches existed keeps everything it used.

### FLAC upgrade picks

If you scrobble to [Maloja](https://github.com/krateng/maloja), crate can show
which songs you play most that it only has from YouTube.
Set `MALOJA_URL` (and `MALOJA_API_KEY` if it needs one). Crate reads play
counts through Maloja's HTTP API, never its database file.

- Once a day (and shortly after start) crate matches Maloja's plays to its own
  songs by title, artist and, when Maloja has one, duration. A song with
  `UPGRADES_THRESHOLD` plays or more is a candidate. Songs your library
  already has, in any format, are left out.
- Score is plays in the last 90 days, doubled, plus all-time plays. The
  Playlists tab shows, folded under your playlists, the top five as "Today's upgrade picks", with the plays,
  when you last played it and its current quality. Every other candidate is in
  a list below.
- **Not now** hides a song until its plays grow by half. **Never** hides it
  for good; it stays under "Hidden" and can be brought back.
- With `DISCORD_WEBHOOK_URL` set, crate sends at most one message a day with the
  top three, and only when something new reached the threshold.

**Get FLAC.** With `LIDARR_URL` and `LIDARR_API_KEY` set, each pick has a Get
FLAC button. Crate then:

1. finds the song on MusicBrainz (title, artist and length must agree). If it
   isn't sure, it shows the album it found and waits for you to say yes;
2. adds the artist to Lidarr **unmonitored** if Lidarr doesn't have them, marks
   only that one album as wanted, with the lossless profile, and starts a
   search. Lidarr gets the whole album, not one track;
3. checks Lidarr every 15 minutes. If nothing is found after
   `UPGRADES_GIVE_UP_DAYS` days, the song is marked "needs you" with links to
   MusicBrainz and Lidarr;
4. when the album is imported, rescans the music server, fingerprints the new
   files and swaps the song for the FLAC with the same checks and rollback as
   `reconcile`. This happens by itself only when the audio fingerprint
   confirms it is the same recording and the library copy is lossless.
   Otherwise the song is held and shows why. Crate deletes its copy only at
   that point, after the server has proven it serves the FLAC.

The FLAC requests list on the Playlists tab shows each step, and any failure
(no MusicBrainz match, album not found in Lidarr, nothing downloaded, swap
held). At most `UPGRADES_MAX_REQUESTS` run at once.

## How it works

1. You give crate a YouTube playlist.
2. For each song, crate asks: is it in the pool already? Do you own it in your own
   library? Only if neither, it downloads YouTube's own audio (`yt-dlp`), tags it
   (`mutagen`), measures its loudness (`rsgain`) and adds it to the pool.
3. The playlist is written over the pool and your own songs, as a Jellyfin playlist
   or an `.m3u` file, and the music server is asked to rescan.
4. A synced playlist is checked again on a schedule. New songs are added. A song
   that left the YouTube playlist is taken off only after **two readings in a row**
   agree that it is gone, since YouTube sometimes returns half a list. Its file
   stays, unless `PRUNE_REMOVED` is on.

The pool is one flat folder that holds every downloaded song exactly once, however
many playlists use it.

```
 the app ──▶ Jellyfin / Navidrome ◀── scans, playlists ──┐
    │                                                    │
    └──▶ app_api.py ─┐                                   │
 web page ▶ listen_api.py, api.py ─▶ jobs.py ─▶ core.py ─┤
 command line ▶ cli.py ─────────────────────────▶   │    │
 schedule ▶ scheduler.py ─▶ jobs.py                 ▼    │
                            downloader, tagging, pool, db.py
```

- `core.py` holds every rule about playlists and the pool. The web page, the app's
  API, the command line and the schedule all go through it, one run per playlist at
  a time.
- `matching.py` decides whether two names mean the same song, for all of them.
- `GET /events` sends progress to the page as it happens.
- Songs in the pool carry the album artist `crate`, which keeps them apart from
  your own music, and a private tag that proves a file is crate's own before it is
  ever deleted.

## Duplicate detection

Two different mechanisms, with very different risk profiles. Worth keeping
them straight.

### Within crate: structural, always on

A song is stored in the pool once, keyed by its source video, and gated by
one global download archive. Two playlists containing the same video share
the same file. There is no matching, no heuristic, and nothing to get
wrong — it is a property of the layout.

### Against your own library: matching, and therefore fallible

If `EXTERNAL_LIBRARY_IDS` is set, crate checks whether you already own a
track before downloading it. On a match the playlist points at *your* file
and nothing is downloaded.

A match requires **all** of: normalized title equal, artist overlapping,
and duration within `MATCH_DURATION_TOLERANCE_MS`. Title alone is nowhere
near enough — on a real 6,000-track library "So What" matches four
unrelated songs. A missing duration on either side is a refusal, not a
pass. Version markers like `(Live)` or `(Remix)` block a match outright.
Artist comparison allows containment, so "Calvin Harris" matches "Calvin
Harris & Dua Lipa".

Two things make this safe rather than merely careful:

**crate cannot match its own files.** Lookups are scoped server-side to
`EXTERNAL_LIBRARY_IDS`, so crate's own library is never in the result set.
It isn't filtered out afterwards by comparing paths — it is never returned.

**A failed lookup is not "no duplicate".** If Jellyfin is unreachable or
answers with nonsense, crate says so loudly and downloads the track. It
never silently treats "couldn't ask" as "already have it".

This path is strictly additive: the worst a wrong match can do is put the
wrong track in a playlist, which you can fix. It never deletes.

### Reclaiming what you already own: `reconcile`

Separately, crate can find pool files your own library already covers, and
delete crate's redundant copy. **This is the only operation that deletes
based on a judgement about two recordings being the same, and it is never
automatic.** Run it from **Library copies** on the Playlists tab (admins), or
`crate reconcile` (report) / `crate reconcile --apply` (with typed
confirmation). Nothing in the scheduler or sync path can reach it.

Before anything is deleted, all of the following must hold:

- **A tighter match** than skip-download uses (2s duration bound).
- **Ownership proof**: the file carries crate's `CRATE_MANAGED` marker,
  has a pool row, and sits under the pool directory. All three.
- **Not on a playlist of your own.** A file on a playlist you made on the
  server yourself is kept, since deleting it would remove the song there.
- **The replacement is proven to work first.** crate repoints the
  playlist, rewrites the `.m3u`, triggers a scan, then polls Jellyfin
  until it confirms the playlist actually resolves your file. Only then is
  anything unlinked. If that verification fails or times out, the entry is
  rolled back to crate's copy and nothing is deleted.

That last point matters because a locally valid `.m3u` proves nothing
about what the server will do with a cross-library path, and this runs
immediately before an irreversible step.

There is deliberately no confirmation delay and no per-run cap: those
bound an *unattended* delete, and this one isn't. You are looking at the
diff when you press the button.

### Automatic swap to a better copy

Once a day crate looks at every song it downloaded. If your library now has a
**lossless** copy (FLAC and the like) and the audio fingerprint confirms it is
the same recording, crate swaps it in by itself: playlists point at your copy,
Jellyfin must prove it serves it, and only then is crate's copy deleted. Same
checks and rollback as `reconcile`. Anything less sure (a lossy copy, a name
match without the audio agreeing) is left for you under **Library copies** on the Playlists tab.
Needs the [fingerprint](#fingerprint-matching) setup. Switch it on or
off under [Extras](#extras); `AUTO_SWAP_ENABLED=false` rules it out altogether.

### Fingerprint matching

Names only get you so far. A Lidarr-tagged library often keeps the
original-language artist ("アトラスサウンドチーム") where YouTube Music
says "ATLUS Sound Team", writes "(Rain)" where YouTube writes "-rain-", or
has the song under a different-language title altogether. None of those
can match by name. Fingerprint matching compares the audio itself
(Chromaprint, the same technology behind AcoustID).

- **The library index.** crate fingerprints the first two minutes of
  every song in `EXTERNAL_LIBRARY_IDS`, one file at a time with a pause in
  between (`FINGERPRINT_INDEX_DELAY_SECONDS`). Audio is streamed from
  Jellyfin by item id, so crate needs no access to your music folder, and
  only allowlisted libraries can ever be indexed. The first pass over a
  large library takes hours; after that, a daily pass only fingerprints
  songs that are new. `GET /fingerprint/status` shows progress.
- **In `reconcile`**, each pool file is fingerprinted (once, then cached)
  and compared with library songs of similar length:
  - a name match whose library song is indexed must also *sound* the same,
    or it is dropped;
  - with no name match, the library song that sounds the same is proposed
    instead, unless the titles name different versions (`Live`, `Remix`,
    `Radio Edit`, …).
  Each proposal says why it matched.

Two encodes of the same recording differ on well under 10% of
fingerprint bits; unrelated songs differ on about half. crate requires at
most 20%, over at least 30 seconds of aligned audio. Every other
`reconcile` safeguard still applies, including the server confirming the
playlist resolves your file before anything is deleted.

What it can't do: a song still has to be downloaded once before its audio
can be compared, so the check before download stays name-based.

Set `DEDUPE_ENABLED=false` to turn off library matching. With
`EXTERNAL_LIBRARY_IDS` blank, both library-facing mechanisms are inert and
crate downloads everything; the pool's structural dedupe still applies.

## Keeping yt-dlp current

YouTube changes more often than crate is released, so the container looks for a
newer yt-dlp when it starts, and every `YTDLP_UPDATE_INTERVAL_HOURS` after that.

A new version is installed beside the one in use and has to fetch the start of a
song first. If it can't while the one in use can, nothing changes, and it is tried
again next time. What is found while crate runs is used from its next start.

To take a new version back, and keep away from it:

```
docker compose exec crate python3 -m crate.ytdlp_update undo
docker compose restart crate
```

Updates live in the container. Recreating it starts again from the version in the
image. With no connection the start waits at most a few minutes, and crate goes on with
the version it has. `YTDLP_AUTO_UPDATE=false` turns all of this off.

## Configuration reference

Every setting is an environment variable, backed by `crate/config.py`
(`pydantic-settings`). Nothing is required to boot; Jellyfin integration is
silently skipped if unconfigured.

| Variable | Default | Meaning |
|---|---|---|
| `MUSIC_ROOT` | `/data/music-misc` | Root directory. Audio lives in `MUSIC_ROOT/pool/`, playlists in `MUSIC_ROOT/playlists/`, app state under `MUSIC_ROOT/.crate/`. |
| `AUTH_MODE` | `off` | `off`, `server` or `proxy`. See [Accounts](#accounts). |
| `AUTH_TRUSTED_PROXIES` | `""` | Addresses or networks of the proxy, for `AUTH_MODE=proxy`. |
| `AUTH_JWT_SECRET`, `AUTH_JWT_ISSUER`, `AUTH_JWT_AUDIENCE` | `""` | Check authentik's signed token instead. See [Accounts](#accounts). |
| `AUTH_PROXY_HEADER` | `X-authentik-username` | Header the proxy puts the user name in. |
| `AUTH_SESSION_DAYS` | `30` | How long a sign-in lasts in `server` mode. |
| `AUTH_SERVICE_TOKEN` | `""` | Read-only token for monitoring scripts. See [Accounts](#accounts). |
| `MEDIA_SERVER` | `jellyfin` | `jellyfin` or `navidrome`. See [Using Navidrome](#using-navidrome). |
| `NAVIDROME_URL`, `NAVIDROME_USERNAME`, `NAVIDROME_PASSWORD` | `""` | Navidrome login, used when `MEDIA_SERVER=navidrome`. |
| `JELLYFIN_URL` | `""` | Base URL of your Jellyfin server. Leave unset to disable Jellyfin integration entirely. |
| `JELLYFIN_API_KEY` | `""` | Jellyfin API key (Dashboard → API Keys). |
| `JELLYFIN_USER_ID` | `""` | A Jellyfin user id. Required for library matching (the search endpoint is user-scoped). Scanning works without it. |
| `JELLYFIN_NATIVE_PLAYLISTS` | `true` | Keep crate's playlists as real Jellyfin playlists (made through the API) instead of `.m3u` files. Jellyfin can't edit an `.m3u` playlist, so this is what lets you add songs to one in the app; they stay through syncs and are never pruned. Crate removes its old `.m3u` for a playlist the first time it moves it. Set `false` to go back to `.m3u` files. Navidrome always uses `.m3u`. |
| `JELLYFIN_LIBRARY_ID` | `""` | Library id to scope rescans to. Unset triggers a full refresh: slower, zero setup. |
| `EXTERNAL_LIBRARY_IDS` | `""` | Comma-separated ids of the libraries holding **your own** music. Every candidate lookup is scoped to these server-side, which is what makes it impossible for crate to match its own files. Blank disables library matching entirely. |
| `MATCH_DURATION_TOLERANCE_MS` | `3000` | How far two durations may differ and still count as the same recording. `reconcile` uses a tighter 2s bound internally. |
| `FINGERPRINT_ENABLED` | `true` | Match by the sound of the audio as well as by name, in `reconcile`. Needs `fpcalc` (in the image) plus `JELLYFIN_USER_ID` and `EXTERNAL_LIBRARY_IDS`. See [Fingerprint matching](#fingerprint-matching). |
| `FINGERPRINT_INDEX_DELAY_SECONDS` | `3.0` | Pause between library files while building the fingerprint index. Raise it to go easier on the disks your library lives on. |
| `FINGERPRINT_INDEX_INTERVAL_HOURS` | `24.0` | How often to look for new library songs to fingerprint. |
| `DEDUPE_ENABLED` | `true` | Whether to check your library before downloading. Purely additive — it can only avoid a download. Does not govern `reconcile`. |
| `SYNC_INTERVAL_HOURS` | `12.0` | Default interval between sync checks for playlists marked "synced." Override per playlist with `crate sync interval`. |
| `SCHEDULER_POLL_MINUTES` | `15.0` | How often the scheduler wakes to check which playlists are due. Polling granularity, not the interval itself. |
| `AUDIO_FORMAT` | `m4a` | What to keep from YouTube. `m4a` and `opus` are YouTube's own audio, copied as it is: M4A plays everywhere, Opus sounds slightly better on paper but older iPhones and iPads can't play it in a browser. `mp3` converts, which can only lose quality. Songs already downloaded stay as they are. |
| `AUDIO_QUALITY` | `320k` | The bitrate when converting to MP3. |
| `RSGAIN_MODE` | `track` | `track` or `album` loudness normalization. |
| `PLAYLIST_ALBUMARTIST` | `crate` | Albumartist stamped on every pool file, walling the pool off from your own library in Jellyfin's views. |
| `MUSICBRAINZ_LOOKUP` | `true` | Take MusicBrainz's spelling of an artist's name. It never changes who the artist is, and never blocks a download. |
| `MUSICBRAINZ_CONTACT` | `crate-app (no-contact-configured)` | Contact string MusicBrainz asks automated clients for. |
| `MUSICBRAINZ_TIMEOUT_SECONDS` | `5.0` | Per-lookup timeout. |
| `PRUNE_REMOVED` | `false` | If `true`, a pool file that no playlist references any more is deleted on the next sync. A file that is on any playlist on your music server that crate doesn't manage is kept, and if the server can't be asked nothing is deleted. |
| `LISTENBRAINZ_USER` | `""` | Your ListenBrainz user name, for daily mixes (`crate daily preview` and `crate daily run`). Your listens must be public; no token is needed. |
| `DAILY_MAX_MIXES` | `3` | Most daily mixes (one per genre). |
| `DAILY_ENABLED` / `DAILY_TIME` / `DAILY_TIMEZONE` | `true` / `05:00` / `Europe/Amsterdam` | When the daily job runs. It only runs if `LISTENBRAINZ_USER` is set. |
| `DAILY_NEW_PER_DAY` | `15` | Most new songs picked per day, shared by all mixes. |
| `YTDLP_AUTO_UPDATE` | `true` | Whether the container upgrades yt-dlp on start and periodically thereafter. See [Keeping yt-dlp current](#keeping-yt-dlp-current). Docker only — read by the entrypoint, not by `config.py`. |
| `YTDLP_UPDATE_INTERVAL_HOURS` | `24` | How often the running container re-checks for a newer yt-dlp. Ignored when `YTDLP_AUTO_UPDATE` is off. |
| `MALOJA_URL`, `MALOJA_API_KEY` | `""` | Your Maloja server, for [FLAC upgrade picks](#flac-upgrade-picks). Unset turns the feature off. |
| `UPGRADES_THRESHOLD` | `10` | All-time plays before a song is offered as an upgrade. |
| `UPGRADES_QUEUE_SIZE` | `5` | How many songs "Today's upgrade picks" shows. |
| `AUTO_SWAP_ENABLED`, `AUTO_SWAP_INTERVAL_HOURS` | `true`, `24` | Allow the daily swap of crate's YouTube copy for a lossless copy in your library, which also has a switch under [Extras](#extras). See [Automatic swap to a better copy](#automatic-swap-to-a-better-copy). |
| `LIDARR_URL`, `LIDARR_API_KEY` | `""` | Your Lidarr server. Setting both turns on **Get FLAC** on upgrade picks. |
| `LIDARR_QUALITY_PROFILE`, `LIDARR_METADATA_PROFILE` | `Lossless`, `Standard` | Names of the Lidarr profiles used for the albums crate asks for. |
| `LIDARR_ROOT_FOLDER` | `""` | Where Lidarr puts new artists. Blank uses Lidarr's first root folder. |
| `UPGRADES_MAX_REQUESTS` | `3` | Get FLAC requests running at once. |
| `UPGRADES_GIVE_UP_DAYS` | `7` | Days Lidarr may find nothing before the song is marked "needs you". |
| `UPGRADES_HOUR` | `6` | Local hour of the daily refresh. |
| `UPGRADES_DIGEST`, `DISCORD_WEBHOOK_URL`, `PUBLIC_URL` | `true`, `""`, `""` | One Discord message a day when new songs reach the threshold. `PUBLIC_URL` adds a link to crate. |
| `FAILURE_ALERTS` | `true` | Send a Discord message when a scheduled job fails (needs `DISCORD_WEBHOOK_URL`). |
| `TRASH_DAYS` | `7` | How long swapped and pruned songs stay restorable, in `.crate/trash`. `0` deletes at once. |
| `LOG_LEVEL` | `INFO` | Standard Python logging level. |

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
    Stop tracking a playlist. --purge additionally deletes pool files
    that no other playlist still uses; shared tracks always survive.

crate reconcile [--apply]
    Report pool files your own library already covers. Without --apply
    this only reports. With it, you are shown exactly what will happen
    and must type 'yes'. See Duplicate detection.

crate fingerprint-index [--delay SECONDS]
    Fingerprint library songs that aren't indexed yet, in the foreground.
    The running app already does this daily. See Fingerprint matching.

crate artists list | apply FILE | undo
    Correct wrong artist names. list asks YouTube who it credits and
    prints suspects as a tab-separated file, sure mistakes first and then
    rows to check. It changes no song. Write yes in the apply column of the rows
    you agree with (new_artist can be edited), then apply that file. Only
    those artist tags change, no file moves, and undo puts them back. Both
    have Jellyfin re-read each changed song (other edits made to that
    song in Jellyfin, unless locked, are replaced by the file's tags).

crate --version
    Print the installed version and exit.
```

## HTTP API reference

The same FastAPI app (`crate/api.py`) that serves the web UI also exposes a
plain JSON API: everything the UI does, you can script.

| Method | Path | Description |
|---|---|---|
| `GET` | `/` | The web page. |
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
| `GET` | `/fingerprint/status` | Progress of the library fingerprint index. |
| `POST` | `/fingerprint/index` | Look for new library songs to fingerprint now. A no-op if a pass is already running. |
| `POST` | `/jellyfin/scan` | Manually trigger a Jellyfin library scan. |
| | `/listen/api/...` | What the web page uses: search, playlists and their songs, added songs, the phone's queue, upgrades, trash, scheduled jobs, connected phones and the extras' switches. |
| | `/app/api/...` | What the phone app uses, with the phone's own key. |
| | `/guest/{token}` | The guests' page. |
| `GET` | `/health` | Liveness check (includes the running version). Also used by the Docker `HEALTHCHECK`. |

## Jellyfin integration

Crate never touches Jellyfin's own database or file organization. It writes
files into `MUSIC_ROOT`, which you point a Jellyfin music library at, and
optionally calls its API to nudge a rescan after a pull.

Set `JELLYFIN_URL` + `JELLYFIN_API_KEY` for scanning. Matching against your
own library additionally needs `JELLYFIN_USER_ID` and `EXTERNAL_LIBRARY_IDS`.

To find a library id: open it in Jellyfin's web UI and read the URL —
`.../web/#/music?topParentId=<this is it>`. `JELLYFIN_LIBRARY_ID` scopes
rescans (leave unset for a full refresh, slower but zero setup);
`EXTERNAL_LIBRARY_IDS` lists the libraries holding *your own* music.

Playlists appear under Jellyfin's Playlists tab, because crate writes real
`.m3u` files that Jellyfin indexes. An `.m3u` entry may point into a
different library than the one it lives in, which is what lets a crate
playlist include a track from your own collection without copying it.

## Data model / on-disk layout

```
MUSIC_ROOT/
├── pool/                     # every track crate owns, flat, once each
│   ├── Song Title [dQw4w9WgXcQ].m4a
│   └── Another Track [jNQXAC9IVRw].m4a
├── playlists/
│   ├── lofi-beats.m3u        # ../pool/... plus, optionally, your own files
│   └── roadtrip.m3u
└── .crate/
    ├── state.db
    ├── archive.txt           # one global yt-dlp download archive
    └── covers/<slug>.jpg     # outside the library, so it isn't album art
```

The video id in each pool filename is what makes a flat namespace safe:
titles collide constantly across playlists, ids don't.

`state.db` (`crate/db.py`):

- **`playlists`**: one row per tracked playlist. Slug, title, source URL,
  sync flag, per-playlist interval override, last-checked timestamp.
- **`pool_tracks`**: the pool, keyed by source video id. One row per file
  crate owns, regardless of how many playlists use it.
- **`external_tracks`**: files in *your* library that crate references but
  must never modify. `server_path` is stored exactly as the media server
  reported it, since that's the namespace the `.m3u` is resolved in —
  crate usually can't even see these paths. `missing_since` records when
  an item stopped resolving; a single 404 is never acted on, because it's
  usually a mid-scan blip.
- **`playlist_items`**: membership and ordering. Surrogate primary key with
  `UNIQUE(slug, position)`, so reordering can't collide mid-update and the
  same song may legitimately appear twice in one playlist. Both foreign
  keys are `ON DELETE RESTRICT`, so SQLite itself refuses to drop a pool
  row a playlist still points at.
- **`jobs`** / **`runs`**: live progress for the UI, and completed-run
  history per playlist.
- **`meta`**: key/value bookkeeping (schema/migration state).

## Upgrading from 0.2.x

Run version 0.4.0 once (`ghcr.io/nikolasdmn/crate:0.4.0`), which moves the songs to
the pool, then this one. Until that is done crate starts but refuses to sync.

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
around it; crate only writes into `MUSIC_ROOT` and optionally asks for a
rescan. Deleting crate's SQLite state doesn't touch your files, and
deleting your files doesn't touch Jellyfin's library database.

**How do I reset crate's state without losing downloaded music?**
Stop the container, delete `MUSIC_ROOT/.crate/`, restart. Your pool files
stay where they are. Note that the download archive lives there too, so
crate will re-download anything it no longer has a record of — and, since
the pool filenames carry video ids, you'd end up with duplicates. Keep
`archive.txt` if you only want to reset the database.

**Why don't pool files get a per-playlist album tag?**
Because a pooled file can belong to several playlists at once, and a tag
can only hold one value. Earlier versions stamped `album = playlist title`
onto every file in a per-playlist folder; with a shared pool, each
playlist would restamp every file it touches and the tags would flip-flop
on every sync. Playlists are `.m3u` files now, browsable under Jellyfin's
Playlists tab, and `albumartist` still keeps the pool visually separate
from your own library.

**Why does `crate pull` on an already-downloaded single video say
`0 new track(s), 1 already had` rather than nothing?**
`downloader.py` works around a yt-dlp quirk: for a lone non-playlist video
already in the archive, `extract_info` returns `None` outright instead of
a dict describing a skipped entry. crate falls back to a flat probe so the
skipped/failed counts stay accurate instead of silently reporting zero.

**What happens if Jellyfin is briefly unreachable during a sync?**
The lookup raises rather than returning "nothing found", crate logs it
loudly, and the track is downloaded. A flaky server can only ever make
crate download something it might otherwise have skipped. It can never
cause a wrongful skip or a wrongful delete. This distinction is load-
bearing: conflating "couldn't ask" with "no duplicate" is what made 0.2.2
silently do nothing for an entire release.

**How do I know crate won't delete my own music?**
Three independent reasons. Candidate lookups are scoped server-side to
`EXTERNAL_LIBRARY_IDS`, so your library is only ever a source of matches,
never a target. Deleting requires positive proof the file is crate's own
(`CRATE_MANAGED` marker, a pool row, and residing under the pool
directory). And crate's own copy only goes after Jellyfin has shown that it
serves yours, and then to the trash for `TRASH_DAYS` days.

**Why is `reconcile` so cautious?**
Because the 0.2 version of it wasn't, and deleted an entire playlist. It
decided two songs were the same from an exact title+artist string match —
no duration, no ownership check — and then called `unlink()`. The current
design assumes any single signal can be wrong and requires several
independent ones to agree, including asking Jellyfin to confirm the
replacement actually works before removing anything.

## Troubleshooting

**`docker compose pull` fails with `denied` pulling the GHCR image.**
The package is set to private. If you run your own fork, open the package's
settings on GitHub and make it public. Otherwise, run
`docker login ghcr.io -u <github-username>` on the host, using a classic
Personal Access Token with the `read:packages` scope as the password. Your
regular GitHub password won't work here.

**`docker compose up` fails with `manifest unknown`.**
The image was never actually built for the tag you're pulling. Check that
[`.github/workflows/docker-build.yml`](.github/workflows/docker-build.yml)
has actually run (Actions tab) and that its `on.push.branches` matches your
repo's real default branch name (`master` here, not `main`).

**A playlist shows the wrong track count / no cover art.**
The count covers downloaded songs and [songs of your own](#duplicate-detection).
If it looks wrong for downloaded ones, check that `MUSIC_ROOT` inside the
container actually points at the volume you think it does. Cover art only
appears if at least one downloaded track had embedded ID3 art to extract;
not every YouTube upload has any, and dedupe-matched external tracks are
never scanned for cover art since crate never touches that file.

## License

[MIT](LICENSE)
