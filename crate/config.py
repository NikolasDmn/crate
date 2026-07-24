from pathlib import Path

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_prefix="", extra="ignore")

    # Single shared root -- tracks and playlists both live under here.
    music_root: Path = Path("/data/music-misc")

    jellyfin_url: str = ""
    jellyfin_api_key: str = ""
    jellyfin_user_id: str = ""
    # Library (or item) id to scope scans to; if unset, a full library refresh is triggered.
    jellyfin_library_id: str = ""
    # Remote-path-mapping pair (same idea as Sonarr/Radarr): if Jellyfin
    # runs in a separate container mounting the same underlying storage at
    # a different in-container path than crate's own MUSIC_ROOT, set these
    # so crate can rewrite a reported Jellyfin path (e.g. "/music/...")
    # into crate's own equivalent (e.g. "/data/music-misc/..."). Leave both
    # blank if crate and Jellyfin share identical absolute paths already.
    jellyfin_path_from: str = ""
    jellyfin_path_to: str = ""

    # crate only supports one media server backend at a time -- see
    # mediaserver.validate_single_backend(). Leave all four blank to run
    # without Navidrome integration.
    navidrome_url: str = ""
    navidrome_username: str = ""
    navidrome_password: str = ""
    # Absolute path, from crate's own filesystem view, corresponding to
    # Navidrome's configured music root. Required for dedupe (not scanning)
    # because Subsonic's search3 API returns song paths relative to that
    # root, not absolute -- this is what turns them back into real paths.
    navidrome_music_root: Path = Path("")

    sync_interval_hours: float = 12.0
    # How often the scheduler wakes up to check which synced playlists are due.
    scheduler_poll_minutes: float = 15.0

    audio_quality: str = "320k"  # passed to yt-dlp --audio-quality
    rsgain_mode: str = "track"  # "track" or "album"

    # Fake albumartist stamped onto every track in a playlist folder, so
    # Jellyfin groups the whole folder as one cohesive "album" named after
    # the playlist instead of fragmenting on whatever real album each track
    # happens to claim.
    playlist_albumartist: str = "crate"

    musicbrainz_lookup: bool = True
    musicbrainz_contact: str = "crate-app (no-contact-configured)"
    musicbrainz_timeout_seconds: float = 5.0

    # Off by default: tracks are only ever added, never removed, even if
    # they disappear from the source YouTube playlist. Flip this on if you'd
    # rather crate mirror the source playlist exactly (delete-on-removal).
    prune_removed: bool = False

    # On by default: before downloading a track, check whether it already
    # exists somewhere in the configured media server library (Jellyfin or
    # Navidrome -- see mediaserver.py) and skip it if so (pointing the m3u
    # at the existing file instead); on every sync, also re-check
    # previously-downloaded tracks and delete+repoint them if they turn out
    # to duplicate something added to the library afterward. No-ops
    # entirely if no backend is configured. Flip off to disable both checks.
    dedupe_enabled: bool = True

    log_level: str = "INFO"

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
    def archives_dir(self) -> Path:
        return self.state_dir / "archives"

    def playlist_dir(self, slug: str) -> Path:
        return self.music_root / slug

    def archive_path(self, slug: str) -> Path:
        return self.archives_dir / f"{slug}.txt"

    def ensure_dirs(self) -> None:
        self.music_root.mkdir(parents=True, exist_ok=True)
        self.playlists_dir.mkdir(parents=True, exist_ok=True)
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.archives_dir.mkdir(parents=True, exist_ok=True)


settings = Settings()
