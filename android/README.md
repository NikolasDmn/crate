# crate for Android

The native player. It needs only a Jellyfin, Navidrome or other Subsonic server,
and talks to it directly. The crate server in this repository is optional.

These are still test builds.

- **Plays** albums without gaps, with the screen off, and picks up where it
  stopped after a restart. Even volume only ever turns songs down.
- **Finds** songs, albums, artists, genres and playlists as you type. The library
  is copied to the phone, so browsing and searching work without a connection.
- **Syncs** playlists, favourites and play counts both ways. Changes made offline
  are sent later. If a playlist was reordered in both places, the phone's order
  wins; the replaced version stays under "Earlier versions" for 30 days.
- **Plays through dead spots**. While streaming it fetches the whole song and the next
  four, or two on mobile data. Streamed songs stay for a while, up to 1 GB, so
  hearing one again costs no data.
- **Downloads** songs, albums or whole playlists. A kept playlist fetches new
  songs by itself, on Wi-Fi and up to 32 GB unless you change that. Songs that
  leave the playlist stay on the phone until you remove them.
- **Keeps several servers apart**. Each has its own library, queue, kept playlists
  and downloads; the storage limit covers them all. Switch in Settings. The ones
  not on screen still sync, and fetch for kept playlists, a few times a day.
- **Moves with you**: pages slide the way you go, covers follow the song, and the
  player can be pulled down to close or swiped to skip. Android's own "Remove
  animations" switches all of it off.
- **Shows the shape of the song** on the seek bar, measured on the phone once all
  of the song is there. It costs no data; until then the bar is a plain line.
- **A first page from your own listening**: favourite playlists, new albums, what
  you played lately, what you have not heard in a month and what you never played,
  and mixes of the same. Play counts come from your server, so a new phone knows
  them too. A row with too little in it stays away.
- **Fits a tablet**: tabs at the side, and on a wide screen the playlists and the
  player stay in view next to the page.
- **Casts to a Chromecast**, once switched on in Settings. The speaker fetches the
  original file from your server itself, so it must be able to reach it, and the
  address it is given holds your sign-in. Files it can't play are converted to
  MP3 by the server. Songs from YouTube stay on the phone. The app needs Google
  Play services for this and for nothing else.
- **Shares what you play** with ListenBrainz, a server that works like it (Maloja,
  for one) or Last.fm, once you connect one in Settings. It goes straight from the
  phone, and plays made offline are sent later. Last.fm needs an API key of your
  own. Leave a service off here if your music server already sends plays to it.
- **Works outside the app**: Android Auto (browse, search and voice), a home
  screen widget, headphone buttons, and the phone's own equaliser if it has one.
- **Crossfades**, if you like: a song runs into the next one. Songs of one album
  are never mixed. Off until switched on.
- **Saves mobile data**, if you like: big files come as MP3 while you are not on
  Wi-Fi. Downloads and Wi-Fi always get the file as it is.
- **Keeps going**, if you like: similar songs from your own library when the queue
  ends. Your server's suggestions come first, then the tags decide.
- **Sounds the way you like**: a ten band equaliser that each pair of headphones or
  speaker keeps for itself, and playback speed. With them and even volume off, every
  sample goes to the output exactly as it is in the file.
- **Adds YouTube**, only if you connect a crate server that has it switched on.
  Search then shows songs from there too; they play right away and can be put in
  the library or on a playlist. Without one there is no trace of it.
- **Offers FLAC upgrades** to admins of a crate server that has them switched on:
  the songs you play most that came from YouTube, and getting the FLAC through
  Lidarr. Crate's daily mixes are ordinary playlists, so they simply show up.

## Layout

- `core/`: servers, sign-in and models. Plain Kotlin, no Android.
- `app/`: playback (Media3), downloads and the interface (Compose).
- `testservers/`: starts real Navidrome and Jellyfin servers with generated music.

## Build and test

Needs JDK 17 or newer and the Android SDK.

```
./gradlew :core:test :app:assembleDebug
```

To test against real servers (needs Docker and ffmpeg):

```
python3 testservers/start.py /tmp/servers
CRATE_TEST_NAVIDROME=http://localhost:4533 CRATE_TEST_JELLYFIN=http://localhost:8096 \
CRATE_TEST_MUSIC=/tmp/servers/music ./gradlew :core:test
```

`testservers/crate_server.py` starts a crate server beside them, with generated
songs in place of YouTube. Set `CRATE_TEST_CRATE=http://localhost:8124` to test it.

CI also runs a listening session on an emulator (`testservers/on-device.sh`). It
compares the samples sent to the audio output with the original recording, edits
playlists and reads them back from the server, turns the network off and on, and
stops the app to check that it resumes.

## Notes

- Passwords are not stored. The server's token (or Subsonic's salted hash) is
  encrypted with a key held by the phone.
- Android Auto lists apps that are not from Google Play only after "Unknown
  sources" is switched on in its developer settings.
- Plain http is tried by itself only for home-network addresses.
- Every change to `master` publishes the `android-test` pre-release, and so does
  running the workflow by hand on `master`. The app asks
  GitHub for a newer one once a day while it is open, unless that is switched off
  in Settings, and installs it only when told to.
- To make a new build install over the old one, run `sh new-key.sh` once. It makes
  a signing key and stores it as the repository secrets `ANDROID_KEY` and
  `ANDROID_KEY_PASSWORD`. Without them each build is signed with a throwaway key,
  and the previous one has to be uninstalled first.
- The typeface is Schibsted Grotesk, under the SIL Open Font License
  (`SCHIBSTED_GROTESK_OFL.txt`).
