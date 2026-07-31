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
