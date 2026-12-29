from pathlib import Path
from typing import Literal

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_prefix="", extra="ignore")

    # Single shared root -- tracks and playlists both live under here.
    music_root: Path = Path("/data/music-misc")

    # Which server plays the music: "jellyfin" or "navidrome".
    media_server: str = "jellyfin"

    # Navidrome (Subsonic API). Use the admin account: Navidrome imports
    # crate's .m3u files as that user's playlists. EXTERNAL_LIBRARY_IDS then
    # holds Navidrome library ids instead of Jellyfin ones.
    navidrome_url: str = ""
    navidrome_username: str = ""
    navidrome_password: str = ""

    # Personal accounts (see crate/accounts.py). "off": no accounts, everyone
    # sees everything. "server": sign in with your Jellyfin or Navidrome
    # account. "proxy": a trusted reverse proxy names you in a header.
    auth_mode: str = "off"
    # Addresses or CIDR ranges of the proxy, comma separated. The header is
    # ignored from anywhere else.
    auth_trusted_proxies: str = ""
    # Or check authentik's signed X-authentik-jwt, so no address is needed. All
    # three: the provider's client secret, issuer and client ID.
    auth_jwt_secret: str = ""
    auth_jwt_issuer: str = ""
    auth_jwt_audience: str = ""
    auth_proxy_header: str = "X-authentik-username"
    auth_session_days: int = 30
    # For your own monitoring scripts, which can't sign in. Read-only, and
    # only the routes in accounts.SERVICE_ROUTES. Empty turns it off.
    auth_service_token: str = ""

    jellyfin_url: str = ""
    jellyfin_api_key: str = ""
    jellyfin_user_id: str = ""
    # Library (or item) id to scope scans to; if unset, a full library refresh is triggered.
    jellyfin_library_id: str = ""
    # Keep crate's playlists as real Jellyfin playlists (made and updated
    # through the API) instead of .m3u files. Jellyfin can't edit an .m3u
    # playlist, so this is what lets songs be added to one from the app.
    jellyfin_native_playlists: bool = True
    # Remote-path-mapping pair (same idea as Sonarr/Radarr), for when
    # Jellyfin mounts the same storage at a different in-container path than
    # crate's MUSIC_ROOT. DIAGNOSTICS ONLY as of v3 -- both v0.2 data-loss
    # bugs were prefix-math failures here, so nothing safety-critical is
    # allowed to depend on it. See jellyfin.translate_path.
    jellyfin_path_from: str = ""
    jellyfin_path_to: str = ""

    sync_interval_hours: float = 12.0
    # How often the scheduler wakes up to check which synced playlists are due.
    scheduler_poll_minutes: float = 15.0

    # What crate keeps from YouTube. "m4a" and "opus" are YouTube's own audio,
    # copied without converting it. "mp3" converts, at audio_quality.
    audio_format: Literal["m4a", "opus", "mp3"] = "m4a"
    audio_quality: str = "320k"  # passed to yt-dlp --audio-quality
    rsgain_mode: str = "track"  # "track" or "album"

    # Albumartist stamped onto every pool file. Walls the pool off from the
    # user's own library in Jellyfin's Artists/Albums views, and doubles as a
    # coarse ownership hint. Note v3 no longer stamps `album` per playlist:
    # a pooled file can belong to N playlists, so a playlist-derived album
    # tag would flip-flop on every sync as each playlist restamped it.
    # Browsing is via the Playlists tab; album stays whatever the source said.
    playlist_albumartist: str = "crate"

    musicbrainz_lookup: bool = True
    musicbrainz_contact: str = "crate-app (no-contact-configured)"
    musicbrainz_timeout_seconds: float = 5.0

    # Off by default: tracks are only ever added, never removed, even if
    # they disappear from the source YouTube playlist. Flip this on if you'd
    # rather crate mirror the source playlist exactly (delete-on-removal).
    prune_removed: bool = False

    # Skip downloading a track that already exists in the user's own
    # Jellyfin library, pointing the playlist at that copy instead. Purely
    # additive -- it can only avoid a download, never delete anything.
    # Reclaiming already-downloaded pool files is a separate, explicitly
    # user-triggered operation (see crate/reconcile.py); it is never
    # automated and is not governed by this flag.
    dedupe_enabled: bool = True

    # Comma-separated Jellyfin library ids holding the user's OWN music --
    # the ones crate may defer to but must never modify. Every candidate
    # lookup is scoped server-side to these ids, so crate's own library is
    # not merely filtered out of the results, it is never in them.
    #
    # This is the load-bearing safety mechanism. Both v0.2 data-loss bugs
    # were failures to recognise crate's own files by path arithmetic;
    # scoping by library id removes paths from that decision entirely.
    # Leave blank to disable matching against the user's library outright
    # (pool dedupe still works -- it needs no server at all).
    external_library_ids: str = ""

    # How far two durations may differ and still be considered the same
    # recording. yt-dlp durations include outros and run a second or two
    # long against a CD rip, so some tolerance is required; too much and
    # radio edits, remasters and karaoke versions start matching.
    # Deletion uses a tighter bound -- see reconcile.
    match_duration_tolerance_ms: int = 3000

    # Audio fingerprint matching (see crate/fingerprint.py). Needs fpcalc,
    # which the image ships. The library index streams each of the user's
    # files from Jellyfin once, one at a time, pausing this long between
    # files so the first pass over a big library stays gentle on its disks.
    fingerprint_enabled: bool = True
    fingerprint_index_delay_seconds: float = 3.0
    # How often to look for new library items to fingerprint.
    fingerprint_index_interval_hours: float = 24.0

    # FLAC upgrade picks (see crate/upgrades.py). Off until MALOJA_URL is set.
    # Plays come from Maloja's HTTP API, never its database file.
    maloja_url: str = ""
    maloja_api_key: str = ""
    # All-time plays a pool song needs before it is offered as an upgrade.
    upgrades_threshold: int = 10
    # How many picks "Today's upgrade picks" shows.
    upgrades_queue_size: int = 5
    # Local hour the picks refresh each day.
    upgrades_hour: int = 6
    # One Discord message a day when new songs cross the threshold. Needs
    # DISCORD_WEBHOOK_URL; PUBLIC_URL (where you open crate) adds a link.
    upgrades_digest: bool = True
    discord_webhook_url: str = ""
    # Days a swapped or pruned song stays restorable. 0 deletes at once.
    trash_days: int = 7
    # A Discord message when a scheduled job starts failing.
    failure_alerts: bool = True
    public_url: str = ""

    # Lidarr, for Get FLAC on an upgrade pick. Off until both are set.
    lidarr_url: str = ""
    lidarr_api_key: str = ""
    lidarr_quality_profile: str = "Lossless"
    lidarr_metadata_profile: str = "Standard"
    # Blank uses Lidarr's first root folder.
    lidarr_root_folder: str = ""
    # Lidarr requests running at once, and how long one may find nothing.
    upgrades_max_requests: int = 3
    upgrades_give_up_days: int = 7

    # Swap a pool MP3 for a lossless library copy by itself, when the audio
    # fingerprint confirms it is the same recording. Runs this often.
    auto_swap_enabled: bool = True
    auto_swap_interval_hours: float = 24.0

    @property
    def external_library_id_list(self) -> list[str]:
        return [s.strip() for s in self.external_library_ids.split(",") if s.strip()]

    # Daily mixes (see crate/daily.py). Needs the ListenBrainz user name;
    # their listens and recommendations are public, so no token is needed.
    listenbrainz_user: str = ""
    daily_max_mixes: int = 3
    # New songs downloaded per day, shared by all mixes.
    daily_new_per_day: int = 15
    # Build the mixes every day at this local time. Only when
    # LISTENBRAINZ_USER is set.
    daily_enabled: bool = True
    daily_time: str = "05:00"
    daily_timezone: str = "Europe/Amsterdam"

    log_level: str = "INFO"

    @property
    def pool_dir(self) -> Path:
        """Every audio file crate owns, flat. A song lives here exactly once
        no matter how many playlists reference it -- that's what makes
        cross-playlist duplicates impossible by construction rather than by
        detection."""
        return self.music_root / "pool"

    @property
    def playlists_dir(self) -> Path:
        return self.music_root / "playlists"

    @property
    def state_dir(self) -> Path:
        return self.music_root / ".crate"

    @property
    def db_path(self) -> Path:
        return self.state_dir / "state.db"

    @property
    def archive_path(self) -> Path:
        """One yt-dlp download archive for the whole pool, replacing v2's
        per-playlist archives. This is the mechanism that stops the same
        video being downloaded twice for two different playlists."""
        return self.state_dir / "archive.txt"

    @property
    def covers_dir(self) -> Path:
        """Playlist cover art. Deliberately under .crate/ (outside the media
        library) so Jellyfin doesn't index these as album art for the pool."""
        return self.state_dir / "covers"

    def cover_path(self, slug: str) -> Path:
        return self.covers_dir / f"{slug}.jpg"

    def m3u_path(self, slug: str) -> Path:
        return self.playlists_dir / f"{slug}.m3u"

    def ensure_dirs(self) -> None:
        self.music_root.mkdir(parents=True, exist_ok=True)
        self.pool_dir.mkdir(parents=True, exist_ok=True)
        self.playlists_dir.mkdir(parents=True, exist_ok=True)
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.covers_dir.mkdir(parents=True, exist_ok=True)


settings = Settings()
