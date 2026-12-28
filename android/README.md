# crate for Android

The native player. It needs only a Jellyfin, Navidrome or other Subsonic server,
and talks to it directly. The crate server in this repository is optional.

This is an early test build: sign in, browse albums, gapless playback with the
screen off, and downloads. Playlists, search across songs and syncing come next.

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

CI also runs one listening session on an emulator and compares the samples sent
to the audio output with the original recording.

## Notes

- Passwords are not stored. The server's token (or Subsonic's salted hash) is
  encrypted with a key held by the phone.
- Plain http is tried by itself only for home-network addresses.
- Every change to `master` publishes the `android-test` pre-release, signed with a
  throwaway key. Uninstall the previous test build before installing a new one.
- The typeface is Schibsted Grotesk, under the SIL Open Font License
  (`SCHIBSTED_GROTESK_OFL.txt`).
