from __future__ import annotations

import logging
import sys

import typer

from . import __version__, artist_repair, core, daily, db, m3u, media, migration
from .config import settings

logging.basicConfig(level=settings.log_level)

app = typer.Typer(help="crate -- YouTube playlist -> Jellyfin automation")
sync_app = typer.Typer(help="Manage per-playlist sync state")
app.add_typer(sync_app, name="sync")
daily_app = typer.Typer(help="Daily mixes from ListenBrainz")
app.add_typer(daily_app, name="daily")
artists_app = typer.Typer(help="Correct wrong artist names on downloaded songs")
app.add_typer(artists_app, name="artists")


def _print_version(value: bool) -> None:
    if value:
        typer.echo(__version__)
        raise typer.Exit()


@app.callback()
def _init(
    ctx: typer.Context,
    version: bool = typer.Option(
        False, "--version", callback=_print_version, is_eager=True, help="Show the version and exit."
    ),
) -> None:
    settings.ensure_dirs()
    db.init_db()
    # `crate migrate` inspects and recovers the migration, so it must not
    # have already been migrated out from under it by this callback --
    # otherwise --dry-run and --rollback can never actually be used.
    if ctx.invoked_subcommand == "migrate":
        return
    try:
        migration.run()
        core.backfill_pool_metadata()
        core.fix_hidden_pool_files()
        m3u.rewrite_missing_bom()
        core.backfill_pool_markers()
    except Exception as exc:  # noqa: BLE001
        core.set_migration_error(str(exc))
        typer.secho(f"Storage migration failed: {exc}", fg=typer.colors.RED, err=True)


def _summarize(result: core.RunResult) -> str:
    parts = [f"{result.added} new track(s)"]
    if result.skipped:
        parts.append(f"{result.skipped} already had")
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
        False, "--purge", help="Also delete pool files no other playlist still uses"
    ),
) -> None:
    """Stop tracking a playlist. Keeps downloaded files unless --purge is given."""
    try:
        removed = core.remove_playlist(playlist_name, purge=purge)
    except ValueError as exc:
        typer.secho(str(exc), fg=typer.colors.RED)
        raise typer.Exit(1)
    if purge:
        typer.echo(f"Removed {playlist_name}; removed {removed} now-unused pool file(s).")
    else:
        typer.echo(f"Removed {playlist_name} (pool files kept).")


@app.command()
def rescan(playlist_name: str = typer.Argument(None)) -> None:
    """Regenerate m3u(s) + trigger a Jellyfin scan without downloading."""
    if playlist_name:
        core.rescan(playlist_name)
    else:
        core.rescan_all()
    typer.echo("Rescan complete.")


@app.command()
def reconcile(
    apply: bool = typer.Option(False, "--apply", help="Actually reclaim (asks for confirmation)"),
) -> None:
    """Report pool files your own library already covers, and optionally
    reclaim them.

    Without --apply this only reports. With it, you are shown exactly what
    will happen and must type 'yes'. Deleting is never automatic: this is
    the operation that wiped a playlist in v0.2.
    """
    from . import reconcile as rec

    plan = rec.preview()
    proposals = plan["proposals"]
    if not proposals:
        typer.echo("Nothing in the pool is duplicated in your own library.")
        if plan["lookup_failures"]:
            typer.secho(
                f"({plan['lookup_failures']} lookup(s) failed -- results are incomplete)",
                fg=typer.colors.YELLOW,
            )
        return

    for p in proposals:
        mark = "reclaim" if p["ready"] else "hold   "
        colour = typer.colors.GREEN if p["ready"] else typer.colors.YELLOW
        typer.secho(f"[{mark}] {p['title']} -- {p['artist'] or 'unknown artist'}", fg=colour)
        typer.echo(f"           pool: {p['pool_path']}")
        typer.echo(f"           yours: {p['server_path']}")
        typer.echo(f"           playlists: {', '.join(p['playlists']) or '(none)'}")
        if p.get("match_detail"):
            typer.echo(f"           why: {p['match_detail']}")
        if p["blocked_reason"]:
            typer.echo(f"           held: {p['blocked_reason']}")

    mb = plan["bytes_reclaimable"] / (1024 * 1024)
    typer.echo(
        f"\n{plan['ready_count']} ready, {plan['blocked_count']} held, "
        f"{mb:.1f} MiB reclaimable"
    )
    if plan["lookup_failures"]:
        typer.secho(
            f"{plan['lookup_failures']} lookup(s) failed -- this report is incomplete",
            fg=typer.colors.YELLOW,
        )

    if not apply:
        typer.echo("\nReport only. Re-run with --apply to reclaim.")
        return

    ready = [p["video_id"] for p in proposals if p["ready"]]
    if not ready:
        typer.echo("\nNothing is ready to reclaim yet.")
        return

    typer.secho(f"\nThis REMOVES {len(ready)} pool file(s). "
                + (f"They stay in the trash for {settings.trash_days} day(s)." if settings.trash_days > 0 else "There is no undo."), fg=typer.colors.RED)
    if typer.prompt("Type 'yes' to proceed", default="no") != "yes":
        typer.echo("Aborted.")
        return

    result = rec.apply(plan["plan_token"], ready)
    typer.secho(f"Reclaimed {len(result['applied'])} file(s).", fg=typer.colors.GREEN)
    for f in result["failed"]:
        typer.secho(f"  failed {f['video_id']}: {f['error']}", fg=typer.colors.RED)


@app.command("fingerprint-index")
def fingerprint_index_cmd(
    delay: float = typer.Option(
        None, "--delay", help="Seconds to pause between files (default: FINGERPRINT_INDEX_DELAY_SECONDS)"
    ),
) -> None:
    """Fingerprint library songs that aren't indexed yet.

    The running app already does this daily; this is for running a pass
    by hand and watching it.
    """
    from . import fingerprint

    if not fingerprint.available():
        typer.secho("fpcalc not found -- install chromaprint's fpcalc first.", fg=typer.colors.RED)
        raise typer.Exit(1)
    result = fingerprint.index_library(delay_seconds=delay)
    typer.echo(result)
    typer.echo(fingerprint.index_status())


@app.command("migrate")
def migrate_cmd(
    dry_run: bool = typer.Option(False, "--dry-run", help="Report what would happen, change nothing"),
    rollback: bool = typer.Option(False, "--rollback", help="Restore the pre-migration database"),
    ledger: str = typer.Option(None, "--ledger", help="Ledger dir to roll back to (default: newest)"),
) -> None:
    """Inspect or recover the storage migration.

    The migration itself runs automatically at startup; these are the
    inspection and recovery handles.
    """
    if rollback:
        result = migration.rollback(ledger)
        typer.secho(f"Rolled back from {result['ledger']}", fg=typer.colors.GREEN)
        return

    if dry_run:
        p = migration.plan()
        if p.get("already_migrated"):
            typer.echo("Already migrated to the v3 pool; nothing to do.")
            return
        if not p["legacy_rows"]:
            typer.echo("No legacy layout found; nothing to migrate.")
            return
        typer.echo(f"legacy rows        : {p['legacy_rows']}")
        typer.echo(f"distinct videos    : {p['distinct_videos']}")
        typer.echo(f"pool files to write: {p['pool_files']}")
        typer.echo(f"playlists          : {', '.join(p['playlists']) or '(none)'}")
        if p["collapsed_videos"]:
            typer.echo(f"collapsed duplicates ({len(p['collapsed_videos'])}):")
            for vid, paths in p["collapsed_videos"].items():
                typer.echo(f"  {vid}")
                for path in paths:
                    typer.echo(f"    {path}")
        if p["external_rows_dropped"]:
            typer.echo(f"legacy external rows dropped: {p['external_rows_dropped']}")
        return

    result = migration.run()
    typer.echo(f"status: {result['status']}")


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
            track_count = len(db.playlist_items_for(conn, p.slug))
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


@artists_app.command("list")
def artists_list() -> None:
    """Print songs whose artist looks wrong, as a tab-separated list. Changes no song."""
    def progress(done: int, total: int) -> None:
        if done % 50 == 0 or done == total:
            typer.echo(f"checked {done} of {total} songs", err=True)

    rows = artist_repair.suspects(progress)
    artist_repair.write_list(rows, sys.stdout)
    sure = sum(r["group"] == "sure" for r in rows)
    typer.echo(f"{sure} sure mistake(s), {len(rows) - sure} to check", err=True)


@artists_app.command("apply")
def artists_apply(listing: typer.FileText = typer.Argument(..., help="The list, or - for stdin")) -> None:
    """Retag the rows you marked "yes" in the apply column."""
    changed, skipped, warning = artist_repair.apply(listing)
    for line in [*skipped, *filter(None, [warning])]:
        typer.echo(line, err=True)
    typer.echo(f"{changed} song(s) retagged, {len(skipped)} skipped. 'crate artists undo' puts them back.")


@artists_app.command("undo")
def artists_undo() -> None:
    """Put back every artist name that 'apply' replaced."""
    restored, skipped, warning = artist_repair.undo()
    for line in [*skipped, *filter(None, [warning])]:
        typer.echo(line, err=True)
    typer.echo(f"{restored} song(s) restored, {len(skipped)} skipped")


@daily_app.command("preview")
def daily_preview(
    resolve: bool = typer.Option(True, "--resolve/--no-resolve", help="Look up YouTube videos for the new songs"),
) -> None:
    """Show today's mixes and the pool files a prune would delete. Changes nothing."""
    try:
        mixes = daily.plan(resolve=resolve)
    except daily.DailyFailed as exc:
        typer.secho(f"Failed: {exc}", fg=typer.colors.RED)
        raise typer.Exit(1)
    if not mixes:
        typer.echo("No mixes: not enough listening history with genre tags.")
    for mix in mixes:
        counts = {k: sum(1 for p in mix.picks if p.kind == k) for k in ("known", "library", "new")}
        typer.secho(
            f"{mix.title} ({mix.slug}): {counts['known']} known, {counts['library']} library, {counts['new']} new",
            bold=True,
        )
        for p in mix.picks:
            extra = f"  https://music.youtube.com/watch?v={p.video_id}" if p.video_id else ""
            typer.echo(f"  [{p.kind:7}] {p.song.artist} - {p.song.title}{extra}")
    try:
        orphans, kept = core.find_orphans()
        typer.echo(f"\nA prune would delete {len(orphans)} pool file(s); {len(kept)} kept by other playlists.")
        for row in orphans[:20]:
            typer.echo(f"  {row['path']}")
    except media.LookupFailed as exc:
        typer.echo(f"\nCan't check what a prune would delete: {exc}")


@daily_app.command("run")
def daily_run() -> None:
    """Build today's mixes now: write the playlists, download the new songs, prune."""
    try:
        results = daily.run()
    except daily.DailyFailed as exc:
        typer.secho(f"Failed: {exc}", fg=typer.colors.RED)
        raise typer.Exit(1)
    if not results:
        typer.echo("No mixes: not enough listening history with genre tags.")
    for slug, text in results.items():
        typer.echo(f"{slug}: {text}")


if __name__ == "__main__":
    sys.exit(app())
