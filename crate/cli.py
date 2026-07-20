from __future__ import annotations

import logging
import sys

import typer

from . import core, db
from .config import settings

logging.basicConfig(level=settings.log_level)

app = typer.Typer(help="crate -- YouTube playlist -> Jellyfin automation")
sync_app = typer.Typer(help="Manage per-playlist sync state")
app.add_typer(sync_app, name="sync")


@app.callback()
def _init() -> None:
    settings.ensure_dirs()
    db.init_db()


@app.command()
def pull(url: str) -> None:
    """One-off pull of a playlist (not marked synced)."""
    result = core.pull_playlist(url)
    if result.error:
        typer.secho(f"Failed: {result.error}", fg=typer.colors.RED)
        raise typer.Exit(1)
    typer.secho(
        f"'{result.title}' ({result.slug}): {result.added} new track(s)",
        fg=typer.colors.GREEN,
    )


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
    typer.secho(f"{result.added} new track(s) for {result.slug}", fg=typer.colors.GREEN)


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
        typer.echo(f"{p.slug:30} {state:8} last checked: {last}")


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
        track_count = len(list(settings.playlist_dir(p.slug).glob("*.mp3")))
        with db.get_conn() as conn:
            run = db.last_run(conn, p.slug)
        run_summary = "no runs yet"
        if run:
            if run["error"]:
                run_summary = f"last run FAILED: {run['error']}"
            else:
                run_summary = f"last run added {run['added']} track(s) at {run['finished_at']}"
        typer.echo(f"{p.slug} -- {track_count} track(s) -- {run_summary}")


if __name__ == "__main__":
    sys.exit(app())
