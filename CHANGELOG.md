# Changelog

All notable changes to this project are documented here. Format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/). This project uses
[semantic versioning](https://semver.org/).

## [Unreleased]

### Added

- A song on the web page can be added to the queue of your phone. The phone takes
  it while the app is open, or while it plays on Wi-Fi.
- The phone goes on answering guests while the music is paused and the screen is
  off. A notification shows that the page is open and can close it. It closes by
  itself after 12 hours.
- Songs that were added to the queue by hand or by guests stay next when
  something else is played. Before, a new album or playlist threw them away.
- The listening history shows the top songs, albums and artists of last month.
- When a song can't be played, the Android app goes on with the next one. Without
  a connection it goes on with the next song that is on the phone.
- An album or playlist can be put on the phone's home screen. A tap plays it, or
  goes on with it if it played last.
- Android Auto starts with "Shuffle all" and what was played last, groups its lists
  under headings, finds artists, has shuffle and repeat on the playing screen, and
  offers only what is on the phone when there is no connection.
- Every extra has a switch on the web page: YouTube, swapping for library copies,
  Maloja, Lidarr, daily mixes and Discord. What a server already uses stays on.
- `python3 -m crate.ytdlp_update undo` takes a yt-dlp update back.
- Guests can add songs to the queue of the Android app. They scan a code and use
  a page on crate, without an account and on any network that reaches it. The
  phone searches and decides, and crate keeps nothing of it. A login page in
  front of crate has to let `/guest/` through.
- Headphones and speakers can start the music and set the volume when they
  connect, each in its own way, also while the Android app is closed.
- Playlists can be deleted in the Android app, with Undo right after and a list
  of deleted playlists to bring one back from for 30 days.
- The Android app writes a backup to Downloads/crate every week, and keeps the
  last four. Backups now hold the listening history too.
- A favourite follows a song when crate swaps it for a library copy, and pruning
  never removes a song that is anybody's favourite. Navidrome shows crate only
  the favourites of its own account, so with several accounts there crate
  doesn't prune.
- `crate artists apply` and `undo` now have Jellyfin re-read each renamed
  song. A library scan alone kept the old name.
- `crate artists list`, `apply` and `undo` correct wrong artist names on songs
  already downloaded. Only the rows you approve change.
- The Android app can play a whole album, artist, genre or mix next, or add it to
  the queue. Hold an album's cover for the same.
- Swipe a song to the right to add it to the queue.
- Select several songs at once, from a song's menu, to queue them or put them on
  a playlist.
- Albums can also be listed by release year, most played or last played, and
  songs by artist, newest, most played or last played. The choice is remembered.
- Playlists that fill themselves, from rules such as genre, decade, favourites or
  songs not played in a while. They stay on the phone.
- Swipe the small player to change songs.
- A song's menu has its details: format, bit rate, size, plays and more.
- Search keeps your recent searches.
- Back up what lives only on the phone, favourite and self-filling playlists and
  settings, to a file, and restore it. It holds no passwords.
- Removing a song from the queue can be undone.
- "Play more like this" in a song's menu fills the queue with songs from your
  library that go with it.
- Shuffle no longer plays one artist twice in a row, or one album when the
  artist has several, unless there is nothing else left to put between.
- The sleep timer can stop when the album ends.
- "Shuffle albums" on the Albums page plays whole albums in a random order.
- Even volume can be set quieter or louder. Louder never pushes a song past
  its own level, so nothing clips.
- The screen stays on while timed lyrics follow a playing song.
- The queue has "Clear", which drops everything after the playing song and can
  be undone.
- Downloading a song also keeps its lyrics, so they show without a connection.
- Albums, artists and mixes have "Play something like this", which plays other
  music from your library that goes with them.
- "Play more like this" on the playing song no longer brings songs that already
  played back into the queue when shuffle is on.
- Tap the cover twice on its left or right side to jump ten seconds back or
  forward.
- The queue says how many songs are still to come and how long they last.
- Tap the length of a song in the player to see how much of it is left.
- An artist's page starts with the songs of theirs you play most.
- A listening history, by day, of what was played on this phone. Open it from
  "History" beside "Recently played" on the home page.
- A paused song comes back softly instead of at full volume at once.
- Crossfade has a "Smart" setting, which fits each join to its two songs: it
  follows a fade-out, keeps a hard ending short and passes over silence.
- Search finds Greek and Japanese names typed in Latin letters, forgives one
  wrong letter, and finds songs by a line of their lyrics, for lyrics the phone
  already has.
- The listening history also shows what you played most over 7 days, 30 days
  or all time, with the time listened.
- Favourite songs can be downloaded automatically, from the Downloads page.
- Long playlists have a box to find a song in them.
- Swipe a song to the left to play it next.
- Your top songs can be saved as a playlist.
- A running sleep timer can be given ten more minutes.
- The Sound page can skip long silences. It is off unless turned on.
- A long press on the app's icon offers "Shuffle all" and "Favourites".
- Recordings of 15 minutes or more, such as mixes and live sets, go on from
  where they were left.
- A heart on the notification and lock screen marks the playing song as a favourite.
- Albums can be shown as a list, and downloaded playlists say how much room they take.
- Crossfade in the Android app, for songs of different albums. Off until
  switched on.
- The Android app connects to crate with the account it already uses on the music
  server: type crate's address and it is done. A one-time code (typed, or scanned
  as a QR code, under Connect phone) works too. Either way the phone gets its own
  key. Phones can be disconnected on the same page. See "The phone app" in
  the README for the path a login proxy has to let through.
- A switch for YouTube, under Extras on the Playlists tab (admins). Off on a new
  install; a server that is updated keeps it on. While it is off there is no
  trace of YouTube on the listen page, and playlist syncs and daily mixes pause.
- `/app/api` for the phone app: search YouTube Music, play a song, and keep one
  in the library. A kept song is never pruned.
- While streaming, the Android app fetches the next songs ahead, so music goes on
  without a connection. Streamed songs are kept for a while, up to 1 GB.
- The Android app notices a new build once a day and installs it when told to. The
  new `android/new-key.sh` makes the signing key that lets it go over the old one,
  with downloads and sign-in kept.
- The Android app shows a waveform on the seek bar, measured on the phone.
- The Android app can stream smaller files on mobile data. Off until switched on.
- The Android app can go on with similar songs when the queue ends. Off until
  switched on.
- An equaliser in the Android app, remembered for each output, and playback speed.
- Animations in the Android app. Swipe the player's cover to skip, or down to
  close it.
- The Android app's first page shows favourite playlists, recently played albums,
  albums not heard lately or never played, the most played artists, and mixes.
  Play counts are read from the music server. Playlists have a heart, kept on the
  phone.
- Several servers in the Android app, each with its own library, queue, kept
  playlists and downloads.
- A tablet layout for the Android app.
- The Android app can cast to a Chromecast. Off until switched on.
- The Android app can send plays to ListenBrainz (or Maloja) and Last.fm. Off until
  connected.

- FLAC upgrades in the Android app, for admins of a crate server that has
  `MALOJA_URL` set: the songs played most that came from YouTube, and a button to
  get the FLAC when Lidarr is set up too.

### Removed

- The player and the recommendations on the web page. The page is for looking
  after the library; the Android app plays it.
- `JELLYFIN_PATH_FROM` and `JELLYFIN_PATH_TO`, which nothing used any more.
- The migration from 0.2 and `crate migrate`. A folder from 0.2 needs version
  0.4.0 to run once first. Until then crate starts but doesn't sync.
- The classic page. `/classic` now leads to the main page, which has everything
  it did except the shelf's filter and sort: swapping downloads for library copies
  (its `reconcile` button) is **Library copies** on the Playlists tab, and the
  link box there takes several links at once.

### Changed

- The Android app leaves out library code it doesn't use. An update is a much
  smaller download, and the app opens faster right after one.
- On Wi-Fi the Android app fetches the next 12 songs ahead instead of 4, as far as
  its storage for streamed songs allows. A song that can't be fetched no longer
  holds up the ones after it.
- A song that left a YouTube playlist is taken off only when two readings in a row
  agree that it is gone.
- A new yt-dlp has to fetch a song before it is used, and the one before is kept.
- Swapping downloads for library copies starts off on a new install.
- Titles and artists are compared the same way everywhere, in any script. Greek,
  Cyrillic and Japanese names used to count as empty in some places.
- The Android app is tidier. Sound has one button in the player, settings are in
  five groups, menus start short with "More" for the rest, and Home begins with
  four rows that can be changed. Phones with their own choice of rows keep it.
- Shuffled albums, mixes and similar songs never pick songs left out of shuffle.
- Signing out of the Android app keeps smart playlists, favourite playlists,
  history and unsent changes for the next sign-in. Erasing them is a choice.
- Listening history on the phone is no longer cut at 5,000 plays.
- Playlists on Jellyfin are changed in small steps instead of being emptied and
  filled again. A change that breaks off halfway is finished later, and the
  missing songs are never taken for removals.
- Songs from YouTube are kept as YouTube's own audio (`AUDIO_FORMAT=m4a`, or
  `opus`) instead of being converted to MP3. Songs that are already there stay as
  they are. `AUDIO_FORMAT=mp3` goes back to converting.

### Fixed

- "Undo" on a playlist, and "Done" after changing its order, keep a song that was
  added from elsewhere in the meantime. Opening the order and leaving it as it was
  could already take such a song away.
- A song added after the queue ran out is what plays next. Play started the old
  queue from the top instead.
- Switching to another account drops the songs that were selected in the last one.
- The listening history, the page with downloads and adding songs to a playlist stay
  quick with years of history or a large library.
- An album that has no songs any more says so. It said "Loading" for good.
- Moving along a paused song no longer shows the old place for up to a second. Search
  finds Japanese titles with sounds such as "ga", "da", "pa", "fa" and "ti" when they
  are typed in Latin letters.
- The widget shows the cover of a song from YouTube. A server's error message is no
  longer kept as a cover for Android Auto and the widget, and a song without a cover
  no longer keeps the colour of the one before.
- With thousands of downloads the Android app works much less while it downloads.
  Covers are fetched a few at a time, and never twice at once, which could leave a
  broken picture.
- Playlist files from old Windows players keep their accents when imported.
- One letter in the search no longer says that YouTube is being searched.
- The web page catches up after the phone slept, the connection dropped or crate
  restarted. Before, finished downloads could show as busy until a reload.
- A song being added is no longer also listed as a playlist download that never ends.
- A playlist removed while it downloads stays removed. It could come back on the
  media server under another name.
- An open playlist on the web page shows new songs by itself, and a double tap on
  Back no longer leaves the page.
- Headphones set to start the music leave a video, another player or a call alone.
- Android Auto plays the song that was tapped also when the list changed since it
  was shown, as when the connection drops in between. It could play another one.
- While crate or the music server restarts behind a proxy, the app waits and tries
  again. Before, it took the proxy's answer for the server's: a song on its way from
  YouTube stopped as failed, a deleted playlist came back, and the connection to
  crate could end.
- A YouTube song whose copy in the library was deleted can be added again. It said
  "Couldn't download that song" for good.
- Being stopped while it notes what was downloaded no longer makes crate fetch all
  songs again.
- With crossfade on, a song that was added to the queue and heard doesn't come
  along to the next album or playlist either.
- Play tries for as long as the first time when the music had stopped for want
  of a connection. Before, it gave up at the first failure.
- The sleep timer is on time while a Chromecast plays and the phone sleeps, and
  "At the end of this song" holds when the next song can't be loaded.
- A guest can pick a song that a long queue would have come to hours later. It moves
  up. Before, the page said that it was already coming up.
- The page for guests goes on when Android has ended the app and it is opened again.
- A song that was added to the queue and played to its end doesn't come along to
  the next album or playlist any more.
- A song that a guest or the web page adds after the queue has run out starts to
  play, every time.
- A playlist made in the app kept neither its download switch nor its place among
  the last played ones once the music server had it, so new songs in it were not
  downloaded.
- A download that failed is tried again at the next sync. Before, it stayed
  failed until someone tapped it.
- A song added from YouTube is still downloaded when the connection breaks just
  as it reaches the library.
- A damaged app update is fetched again.
- A new playlist is no longer made twice on the music server when the connection
  breaks at the wrong moment, and one deleted while it was being made stays gone.
- A playlist change that the music server accepts without making it is sent
  again. Before, it was lost.
- One playlist or song the music server refuses no longer holds up everything
  else that waits to be sent, or what is new on the server.
- "Shuffle" on a library of tens of thousands of songs could freeze the app for
  seconds. Such a library also takes less memory.
- A guest page that was stopped and started again could leave guests without an
  answer for up to 25 seconds.
- A song that a guest gave up on, because the phone didn't answer, is no longer
  added to the queue later.
- The first start on an empty folder could fail with "database is locked".
- A guest's search shows the songs of the library also when YouTube is slow.
- A YouTube song could be handed to the phone while its file was still being
  written, and then did not start. It now counts as ready once it is complete.
- Guests can add songs when accounts are on. Their browser was refused as if the
  form came from another site.
- New songs could get a stranger's name as their artist: whatever MusicBrainz
  listed first replaced the real one. It may now only change the spelling.
- An artist YouTube credits several times over is written once.
- The play, pause and skip buttons that launchers such as Niagara show for the
  playing app now work with the Android app.
- In the Android app, forms use all the room above the keyboard, and a Jellyfin
  server nobody named is no longer listed by its container id.
- A queue of thousands of songs in the Android app no longer makes Android's
  Bluetooth run out of memory. Other apps see only the playing song then.
- The Android app remembers a change of repeat made while paused.
- New downloads get their loudness written into the file. It was measured before,
  but never saved, so apps could not use it.
- A wrong setting for one scheduled job no longer stops crate from starting.

### Added

- `android/`: a native Android player for Jellyfin and Subsonic servers, as a
  test build. Gapless playback with the screen off, search, an editable queue,
  playlists that sync both ways and can be changed offline, favourites, lyrics,
  a sleep timer, even volume, and downloads that follow a playlist.
- The Android app shows up in Android Auto, has a home screen widget, opens the
  phone's equaliser, and resumes from a headphone button after it was stopped.
- `AUTH_MODE=proxy` can check authentik's signed `X-authentik-jwt`
  (`AUTH_JWT_SECRET`, `AUTH_JWT_ISSUER`, `AUTH_JWT_AUDIENCE`) instead of
  trusting the proxy's address.
- A trash for swapped and pruned songs: they are kept for 7 days
  (`TRASH_DAYS`, 0 to delete at once) and admins can restore them from the
  Activity tab. A restored song is not swapped by itself again.

### Changed

- Downloads on the Activity tab show the song's title and when it was added.
  Finished entries drop off after a day.
- Polish: keyboard shortcuts on desktop (space plays, `/` searches, Esc
  closes), visible focus, stronger grey text in the light theme, a loading and
  first-run message on the Playlists tab, no broken-image icon for missing
  covers, and the classic page can be zoomed.

### Added

- Take a song off a playlist from its + menu: any song on a playlist made in
  crate, and songs you added by hand to a YouTube one.

### Added

- The Activity tab shows admins how each scheduled job last went, and which
  songs the automatic swap left as MP3 and why. With `DISCORD_WEBHOOK_URL` set,
  a job that starts failing sends a message (`FAILURE_ALERTS=false` to stop).

### Added

- On Android, the installed app is in the share menu: share a YouTube link to
  crate and it lands in the import box.

### Added

- A sleep timer in the player: 15, 30 or 60 minutes, or the end of the song.

### Added

- The listen page picks up where you left off: the queue and your place in the
  song survive closing the app, and the Search tab shows what you played last
  and your playlists. Kept on the device, per account, and cleared on sign out.

### Changed

- The Playlists tab shows your playlists first; upgrade picks fold up below
  them. On a playlist, auto-sync, check now and remove sit behind More, and a
  synced one says when it was last checked.

### Added

- Optional personal accounts (`AUTH_MODE`): sign in with your Jellyfin or
  Navidrome account, or let a reverse proxy such as Authentik say who you are.
  The library stays shared; each person's playlists are their own. Off by
  default. Existing playlists belong to the server owner.
- `AUTH_SERVICE_TOKEN`: a read-only token for monitoring scripts when accounts
  are on.

### Security

- A prune no longer deletes a file that is only on another Jellyfin user's
  private playlist.

### Changed

- With Jellyfin, crate now keeps its playlists as real Jellyfin playlists
  (made and updated through the API) instead of `.m3u` files, because Jellyfin
  can't edit an `.m3u` playlist. Songs added to one in the app stay through
  every sync and are never pruned; only songs from the source playlist are
  removed. Existing playlists move over on the next start or sync, and their
  `.m3u` files are removed. Set `JELLYFIN_NATIVE_PLAYLISTS=false` to keep the
  old behaviour. A hand-added song taken off the playlist in Jellyfin is
  dropped from crate too; a song from the source comes back on the next sync.

### Fixed

- Songs you add to a synced playlist in Jellyfin (or Navidrome) now stay.
  Before each sync crate asks the server what the playlist holds and keeps
  anything it didn't write as a hand-added song, so a sync only removes songs
  that came from the source playlist, and a prune never deletes a kept one.
- Daily mixes: when ListenBrainz has no quarter stats the mix uses this
  year's, then all-time listening. New-song slots are filled from
  ListenBrainz's weekly playlists and YouTube Music's radio as well as its
  recommendations, and a mix that is still short is topped up with library
  songs.

- `PRUNE_REMOVED` keeps a song that is on any playlist the music server has
  that crate doesn't manage, and deletes nothing if the server's playlists
  can't be read.

- Library albums on the listen page open again (broken since the music
  server refactor).
- Navidrome: adding a song whose path Navidrome makes up (Report Real Path
  off) is refused instead of writing an entry that resolves to nothing, and
  crate sends a fixed user agent so Navidrome keeps the Report Real Path
  setting across crate updates.

### Added

- **Automatic swap to a better copy.** Once a day, a song crate downloaded
  is swapped for a lossless copy in your library when the audio fingerprint
  confirms it is the same recording. The MP3 is deleted only after the server
  proves it serves the replacement. `AUTO_SWAP_ENABLED=false` turns it off.
- **Get FLAC on upgrade picks.** With `LIDARR_URL` and `LIDARR_API_KEY` set,
  a pick can be sent to Lidarr: crate finds the album on MusicBrainz, asks
  Lidarr for just that album as lossless, follows it, and swaps the song for
  the FLAC when it arrives, but only when the audio fingerprint confirms it.
  Anything else is held and shown on the page.
- **FLAC upgrade picks.** With `MALOJA_URL` set, the Playlists tab shows
  "Today's upgrade picks": the songs you play most that crate only has as an
  MP3, ranked by recent and all-time plays from Maloja. Mark each Not now or
  Never, and get one Discord message a day when new songs qualify.

- **Daily mixes.** With `LISTENBRAINZ_USER` set, crate builds up to 3 genre
  playlists (`daily-mix-1` ...) every day at 05:00 and also with
  `crate daily run`. They are normal crate playlists, so the usual sync, m3u
  and prune apply: a song that drops out of a mix and is on no other playlist
  is deleted when `PRUNE_REMOVED` is on. Songs you add to a mix by hand stay.

- **`crate daily preview`** shows the daily mixes crate would build from
  ListenBrainz (about half songs you know, a quarter library songs you
  hardly play, a quarter new songs), plus what a prune would delete. It
  changes nothing. Set `LISTENBRAINZ_USER`.

- **Navidrome support.** Set `MEDIA_SERVER=navidrome` to use Navidrome instead
  of Jellyfin for search, playing, scans, playlists and library matching.
  Jellyfin stays the default. Playlist m3u files now also carry a
  `#PLAYLIST:` name line. See README, "Using Navidrome".

- **Recommendations on a playlist.** A Recommended button suggests songs
  that fit, from YouTube Music's radio for a sample of the playlist's songs.
  Songs more than one radio suggests come first; songs already in the
  playlist are left out, and ones you own are marked "In library". Play,
  queue all, add to a playlist, or refresh for a new batch.
- **One page for everything, at `/`.** The listen page now holds search,
  playing, adding to playlists, YouTube playlist import, sync controls and
  download progress, in the classic page's look. The old page is at
  `/classic`, and `/listen` redirects to `/`.
- **Background playback.** YouTube songs no longer use YouTube's embedded
  player. Crate fetches the audio into a small play cache and plays it
  through a normal audio element, so music continues with the screen locked
  and shows lock-screen controls.
- **A fuller player:** shuffle, repeat, a queue you can reorder and trim,
  play next / add to queue, volume on desktop, and Play / Shuffle on albums
  and playlists. The phone's back gesture closes the open sheet instead of
  leaving the app.
- **A listen page at `/listen`.** Search your Jellyfin library and YouTube
  Music in one box, play songs, and add them to playlists from your phone.
  Songs you own show once and come first. A YouTube song you add is matched
  against your library (by name, then by audio fingerprint after download)
  before anything is kept, and shows a live status chip. You can make new
  playlists there; they have no YouTube source and are never synced. Songs
  added by hand to a synced playlist now survive its next sync. New
  dependency: `ytmusicapi`.

- **Fingerprint matching in reconcile.** crate builds a Chromaprint
  fingerprint index of your own library (streamed from Jellyfin, one file
  at a time, first two minutes only) and compares pool files against it.
  The same song now matches across languages and differently written
  titles, and a name match whose audio differs is dropped. Configure with
  `FINGERPRINT_ENABLED`, `FINGERPRINT_INDEX_DELAY_SECONDS` and
  `FINGERPRINT_INDEX_INTERVAL_HOURS`. The image now ships `fpcalc`.

### Fixed

- **Broken bottom bar on phones after an update.** The page's CSS and
  script were cached under the release number, which doesn't change between
  fixes, so a phone could mix old styles with new markup. The links now carry
  a fingerprint of the files and the page is always revalidated.
- **"Couldn't play that song" now says why.** The player asks the server what
  went wrong and shows it, and the server logs when the music server refuses
  or can't be reached.
- **The listen page works on a computer.** On a wide screen it now has a
  side nav, a centered column, a transport bar along the bottom, and the
  player docked on the right instead of a narrow column over a stretched
  page. Phone layout unchanged. Album and playlist pages no longer show
  stray text above the song list.
- **Fetching a YouTube song no longer looks hung.** The page starts the
  fetch and checks on it in short requests (retrying a slow one), shows a
  spinner with a seconds count, and says plainly when YouTube fails or
  takes too long. A 403 from YouTube is retried once. The image now
  includes a JavaScript runtime (Deno) and `yt-dlp[default]`, which
  yt-dlp needs for most YouTube audio.
- **The fingerprint index hung on its first file.** fpcalc could fill its
  output pipe while crate was still feeding it audio, and both sides
  waited forever. Output is now read as it arrives, and a stuck fpcalc is
  killed at the deadline.
- **Songs under two minutes failed to fingerprint.** fpcalc reports
  "Error decoding audio frame (End of file)" when a song ends before the
  two minutes it was asked for, even though its fingerprint is complete.
  crate now passes `-ignore-errors` and keeps any complete fingerprint
  fpcalc prints. Songs that failed this way are retried on the next index
  pass.

## [0.4.1] - 2026-12-16

### Fixed

- **Library matching found nothing on YouTube Music playlists.** Their
  entries have bare titles ("Loser", not "Beck - Loser"), so no artist
  could be parsed and every track was rejected as "artist differs". The
  artist now falls back to the uploading channel, with the " - Topic" and
  "VEVO" suffixes removed. An "Artist - Title" title still wins over the
  channel. Downloaded files get the same cleaned-up artist tag, and
  reconcile ignores the suffix on pool tracks tagged before this fix.
- **Every Jellyfin call failed with 401 on newer Jellyfin.** With legacy
  authorization off (the 10.11 default), Jellyfin rejects the
  `X-Emby-Token` header, so lookups failed and library matching, reconcile
  and scans silently stopped. crate now sends
  `Authorization: MediaBrowser Token="..."`, which every version accepts.

## [0.4.0] - 2026-08-23

The container now keeps yt-dlp current on its own. Nothing about the
library, the database or the on-disk layout changes -- upgrading is a
straight image pull.

### Added

- **yt-dlp is upgraded inside the container**, by a new
  `docker-entrypoint.sh`: once before the app starts, then every
  `YTDLP_UPDATE_INTERVAL_HOURS` (default 24) for as long as it runs.
  YouTube breaks yt-dlp's extractors far more often than crate is
  released, so an image-pinned yt-dlp starts failing downloads well before
  the next crate image exists.

  Set `YTDLP_AUTO_UPDATE=false` to stay on exactly what the image shipped
  with. Both passes are best-effort -- a failed or slow upgrade is logged
  and the installed version keeps serving -- and any single upgrade is
  capped at 120s, so an unreachable PyPI cannot wedge boot.

  Note that crate imports `yt_dlp` as a library rather than shelling out
  to it, so only the startup pass changes what the running process uses.
  The periodic pass writes the new version to disk and logs that a restart
  is needed to pick it up; it deliberately does not restart the app, which
  would kill an in-flight download.

### Changed

- **One seam for the music server.** Everything that talks to Jellyfin now goes
  through `crate/media.py`, so another server can be added as a backend without
  touching the rest. Nothing changes for Jellyfin. Listen page song ids now
  start with `lib:` instead of `jf:` (old album links still open).

- The Docker `HEALTHCHECK`'s `--start-period` goes from 10s to 150s, to
  cover the startup yt-dlp upgrade -- nothing is listening on port 8000
  until it finishes. A healthy reply ends the period early, so a fast pull
  costs nothing.

## [0.3.5] - 2026-07-31

### Fixed

- `reconcile` repointed the playlist correctly and then hung on "verifying
  against Jellyfin" until it timed out and rolled back, so nothing was ever
  reclaimed. Verification looked up the playlist by comparing Jellyfin's
  reported path against crate's own -- `/media/music-misc/playlists/x.m3u`
  against `/data/music-misc/playlists/x.m3u` -- which can never match.
  It now matches on the filename, which is the one part both namespaces
  agree on.
- Rolling back a failed reconcile restored the `.m3u` on disk but never
  told Jellyfin, so the playlist kept showing the replacement crate had
  just backed out of. Rollback now triggers a rescan.

## [0.3.4] - 2026-07-31

### Fixed

- `reconcile` found genuine duplicates but held every one with "no
  CRATE_MANAGED marker". The 0.2 -> 0.3 migration copied files into the
  pool without stamping ownership -- only fresh downloads were marked --
  so reconcile could not prove any pre-0.3 file was crate's, which is the
  whole migrated library.

  The migration now stamps each file as it lands, and a startup backfill
  claims files that came through 0.3.0-0.3.3 unstamped. Claiming ownership
  is not done loosely: the backfill only stamps a file when it sits under
  the pool directory, a pool row points at it, and the video id in its
  filename matches that row. Anything else is left unmarked and reconcile
  keeps refusing it.

## [0.3.3] - 2026-07-31

### Changed

- **Dropped the 24h confirmation delay and the 3-per-run cap on
  `reconcile`.** Both existed to bound an *unattended* delete, and
  reconcile is not unattended: you are shown the exact diff and click
  Apply. What actually prevents a wrong deletion is unchanged --
  library-scoped candidates, ownership proof, and per-item verification
  against Jellyfin with rollback. In practice the delay meant a fresh
  install offered nothing actionable for a day, with every row disabled.
- Reconcile rows now show the quality swap (`mp3 320k -> flac`) alongside
  the reclaimed size. Space was the weakest reason to reconcile -- roughly
  100 MB across a typical duplicate set -- while the real benefit is the
  playlist pointing at the copy you already own. A same-format swap now
  shows as `mp3 -> mp3` rather than implying an upgrade.

### Fixed

- Reconcile checkboxes could not be clicked. As flex children they
  defaulted to `align-self: stretch` and rendered 13x54px, and every row
  was additionally `disabled` by the confirmation delay above. Now a fixed
  15x15 box, with the whole row as a click target.
- Added `[ SELECT ALL ]` / `[ CLEAR ]` to the reconcile modal.
- Static assets are served with a `?v=<version>` query string, so an
  upgrade cannot leave a browser running the previous release's CSS/JS
  against new markup.
- Added HTTP smoke tests. The suite had no coverage of any route, so a
  refactor that removed a `db` helper left the index page returning 500
  with every test still green.

## [0.3.2] - 2026-07-31

### Fixed

- `reconcile` reported nothing on a migrated install, even for tracks the
  user demonstrably owned. The 0.2 -> 0.3 migration only had filenames to
  work from, so it wrote pool rows with `artist` and `duration_ms` NULL.
  Matching requires both and refuses when either is missing -- correctly,
  since title+artist alone is the rule that deleted a playlist in 0.2 --
  which left every migrated track permanently unmatchable. It looked like
  "no duplicates" when the truth was "cannot tell".

  The migration now reads title/artist/duration back off each file's tags,
  and a startup backfill repairs rows already written without them, so
  installs migrated by 0.3.0/0.3.1 fix themselves on the next restart. The
  backfill only touches rows still missing something, so it no-ops
  thereafter.

## [0.3.1] - 2026-07-31

### Fixed

- The storage migration aborted with `PermissionError: [Errno 1] Operation
  not permitted` on filesystems where the process can create a file but not
  own it -- NFS, and TrueNAS/ZFS datasets whose owning UID or ACLs differ
  from the container's. `shutil.copy2` copies the bytes and then sets
  mode/mtime, and that second step raised. Mode and mtime on a copied media
  file are cosmetic and nothing reads them, so they are now best-effort.
  Reported on a real deploy, where it failed on the very first write.

  The failure was safe -- the ledger backup precedes any file being touched,
  so nothing had moved and syncing was blocked rather than presenting an
  empty library -- but the migration could not proceed at all.

## [0.3.0] - 2026-07-31

Rearchitected around a shared pool. **Upgrading migrates your storage
automatically on first start** — read the note at the end before deploying.

### Changed

- **All audio now lives in one flat `MUSIC_ROOT/pool/`**, stored once per
  source video, with playlists expressed as `.m3u` files over it. A song
  used by several playlists is downloaded and stored exactly once. One
  global yt-dlp archive replaces the per-playlist ones, so cross-playlist
  duplicates stop being something to detect and become impossible to
  create.
- Pool files no longer carry a per-playlist `album` tag. A pooled file can
  belong to many playlists, so a playlist-derived album would flip-flop on
  every sync as each playlist restamped it. `albumartist` still walls the
  pool off from your own library; browse playlists under Jellyfin's
  Playlists tab.
- Deleting a playlist no longer removes a folder wholesale (which would
  have destroyed files other playlists reference). `--purge` now collects
  only pool files nothing points at.
- Jellyfin only. The Navidrome backend and the media-server abstraction
  are gone, so there is one path-translation surface to get right instead
  of two.

### Added

- Optional matching against your own music library before downloading: if
  you already own a track, the playlist points at your copy and nothing is
  downloaded. Requires `EXTERNAL_LIBRARY_IDS`. Strictly additive — it can
  only avoid a download.
- `crate reconcile` and a reconcile button in the web UI, to reclaim pool
  files your own library already covers. Never automatic, capped, two-phase,
  and it proves the replacement works via Jellyfin before deleting anything.
- Ownership markers (`CRATE_MANAGED`, `CRATE_VIDEO_ID`) written into every
  pool file, so crate can prove a file is its own even if the database is
  lost.
- A test suite (60 tests) covering the paths that previously lost data, run
  in CI.

### Fixed

- **Removed the 0.2 duplicate-detection logic entirely.** It decided two
  songs were the same from an exact title+artist string match — no
  duration, no ownership check — and then deleted a file. That caused both
  0.2.1 (deleted an entire playlist) and 0.2.2 (silently disabled itself).
  Three further holes were still live: the quality gate could be bypassed
  by two candidates, `AUDIO_QUALITY="0"` made every candidate look better,
  and a 320k VBR MP3 reports 321-330 kbps, i.e. better than itself.
- Matching now requires title, artist *and* duration to agree; a missing
  duration is a refusal. Candidate lookups are scoped server-side to your
  libraries, so crate cannot match its own files at all.
- A failed lookup raises instead of returning "nothing found", so
  "couldn't ask" is never read as "no duplicate".
- `record_pool_track` used `INSERT OR REPLACE`, which deletes before
  inserting and tripped the new `ON DELETE RESTRICT` foreign key whenever a
  playlist referenced the track.

### Upgrade note

The first 0.3.0 start copies every file into the pool (verifying by
sha256), rebuilds the database, rewrites the playlists, then removes the
old folders. It is idempotent and resumable, writes a rollback ledger to
`.crate/migration-<timestamp>/`, and refuses to sync if it fails rather
than presenting an empty library.

**Every file's path changes, so Jellyfin re-indexes them as new items:
play counts, favourites and date-added reset for every track crate
manages.** This is unavoidable with a flat pool. Your own library is
untouched.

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
