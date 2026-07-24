from __future__ import annotations

import logging
import sys

import typer

from . import __version__, core, db, mediaserver
from .config import settings

logging.basicConfig(level=settings.log_level)

app = typer.Typer(help="crate -- YouTube playlist -> Jellyfin automation")
sync_app = typer.Typer(help="Manage per-playlist sync state")
app.add_typer(sync_app, name="sync")


def _print_version(value: bool) -> None:
    if value:
        typer.echo(__version__)
        raise typer.Exit()


@app.callback()
def _init(
    version: bool = typer.Option(
        False, "--version", callback=_print_version, is_eager=True, help="Show the version and exit."
    )
) -> None:
    settings.ensure_dirs()
    mediaserver.validate_single_backend()
    db.init_db()


def _summarize(result: core.RunResult) -> str:
    parts = [f"{result.added} new track(s)"]
    if result.skipped:
        parts.append(f"{result.skipped} already had")
    if result.deduped:
        parts.append(f"{result.deduped} deduped")
    if result.failed:
        parts.append(f"{result.failed} failed")
    return ", ".join(parts)


@app.command()
def pull(url: str) -> None:
    """One-off pull of a playlist (not marked synced)."""
    result = core.pull_playlist(url)
    if result.error:
        typer.secho(f"Failed: {result.error}", fg=typer.colors.RED)
        raise typer.Exit(1)
    typer.secho(f"'{result.title}' ({result.slug}): {_summarize(result)}", fg=typer.colors.GREEN)


@sync_app.command("enable")
def sync_enable(playlist_name: str) -> None:
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, playlist_name)
        if playlist is None:
            typer.secho(f"No such playlist: {playlist_name}", fg=typer.colors.RED)
            raise typer.Exit(1)
        db.set_synced(conn, playlist_name, True)
    typer.echo(f"Sync enabled for {playlist_name}")


@sync_app.command("disable")
def sync_disable(playlist_name: str) -> None:
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, playlist_name)
        if playlist is None:
            typer.secho(f"No such playlist: {playlist_name}", fg=typer.colors.RED)
            raise typer.Exit(1)
        db.set_synced(conn, playlist_name, False)
    typer.echo(f"Sync disabled for {playlist_name}")


@sync_app.command("interval")
def sync_interval(
    playlist_name: str, hours: float = typer.Argument(None, help="Omit to clear override")
) -> None:
    """Set (or clear) a per-playlist sync-check interval override.

    Without HOURS, clears the override so this playlist falls back to the
    global SYNC_INTERVAL_HOURS default.
    """
    with db.get_conn() as conn:
        playlist = db.get_playlist_by_slug(conn, playlist_name)
        if playlist is None:
            typer.secho(f"No such playlist: {playlist_name}", fg=typer.colors.RED)
            raise typer.Exit(1)
        db.set_interval(conn, playlist_name, hours)
    if hours is None:
        typer.echo(f"Interval override cleared for {playlist_name} (using global default)")
    else:
        typer.echo(f"{playlist_name} will be checked every {hours}h")


@sync_app.command("check")
def sync_check(playlist_name: str) -> None:
    """Force an out-of-band sync run now, regardless of schedule."""
    try:
        result = core.sync_check(playlist_name)
    except ValueError as exc:
        typer.secho(str(exc), fg=typer.colors.RED)
        raise typer.Exit(1)
    if result.error:
        typer.secho(f"Failed: {result.error}", fg=typer.colors.RED)
        raise typer.Exit(1)
    typer.secho(f"{result.slug}: {_summarize(result)}", fg=typer.colors.GREEN)


@sync_app.command("list")
def sync_list() -> None:
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    if not playlists:
        typer.echo("No playlists yet.")
        return
    for p in playlists:
        state = "synced" if p.synced else "one-off"
        last = p.last_checked or "never"
        interval = f" (every {p.interval_hours}h)" if p.interval_hours else ""
        typer.echo(f"{p.slug:30} {state:8}{interval} last checked: {last}")


@app.command()
def rm(
    playlist_name: str,
    purge: bool = typer.Option(
        False, "--purge", help="Also delete the downloaded tracks, m3u, and archive on disk"
    ),
) -> None:
    """Stop tracking a playlist. Keeps downloaded files unless --purge is given."""
    try:
        core.remove_playlist(playlist_name, purge=purge)
    except ValueError as exc:
        typer.secho(str(exc), fg=typer.colors.RED)
        raise typer.Exit(1)
    if purge:
        typer.echo(f"Removed {playlist_name} and deleted its files.")
    else:
        typer.echo(f"Removed {playlist_name} (files kept on disk).")


@app.command()
def rescan(playlist_name: str = typer.Argument(None)) -> None:
    """Regenerate m3u(s) + trigger a Jellyfin scan without downloading."""
    if playlist_name:
        core.rescan(playlist_name)
    else:
        core.rescan_all()
    typer.echo("Rescan complete.")


@app.command()
def status() -> None:
    """Show last run + per-playlist track counts."""
    with db.get_conn() as conn:
        playlists = db.list_playlists(conn)
    if not playlists:
        typer.echo("No playlists yet.")
        return
    for p in playlists:
        with db.get_conn() as conn:
            track_count = len(db.tracks_for_playlist(conn, p.slug))
            run = db.last_run(conn, p.slug)
        run_summary = "no runs yet"
        if run:
            if run["error"]:
                run_summary = f"last run FAILED: {run['error']}"
            else:
                bits = [f"added {run['added']}"]
                if run["skipped"]:
                    bits.append(f"skipped {run['skipped']}")
                if run["failed"]:
                    bits.append(f"failed {run['failed']}")
                run_summary = f"last run: {', '.join(bits)} at {run['finished_at']}"
        typer.echo(f"{p.slug} -- {track_count} track(s) -- {run_summary}")


@app.command()
def history(playlist_name: str, limit: int = 20) -> None:
    """Show recent run history for a playlist (not just the latest run)."""
    with db.get_conn() as conn:
        if db.get_playlist_by_slug(conn, playlist_name) is None:
            typer.secho(f"No such playlist: {playlist_name}", fg=typer.colors.RED)
            raise typer.Exit(1)
        runs = db.recent_runs(conn, playlist_name, limit=limit)
    if not runs:
        typer.echo("No runs yet.")
        return
    for run in runs:
        when = run["finished_at"] or f"{run['started_at']} (in progress)"
        if run["error"]:
            typer.echo(f"{when} -- FAILED: {run['error']}")
        else:
            typer.echo(
                f"{when} -- added {run['added']}, skipped {run['skipped']}, failed {run['failed']}"
            )


if __name__ == "__main__":
    sys.exit(app())
