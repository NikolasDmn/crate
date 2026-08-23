#!/bin/sh
# Keeps yt-dlp current inside a long-lived container.
#
# YouTube breaks yt-dlp's extractors far more often than crate itself
# changes, so a yt-dlp pinned to whatever was current at image build time
# starts failing downloads weeks before the next crate release. This
# upgrades it in place: once before the app starts, then every
# YTDLP_UPDATE_INTERVAL_HOURS while it runs.
#
# Two things worth knowing about that:
#
#   * The upgrade lands in the container's own filesystem, not the image,
#     so it is lost when the container is recreated and re-applied on the
#     next start. That is fine -- the startup pass covers it.
#   * crate imports yt_dlp as a library (crate/downloader.py), so a
#     periodic upgrade does NOT reach the already-running process; it takes
#     effect on the next restart. Only the startup pass changes what this
#     process actually uses, which is why the loop logs loudly when it
#     installs a version the running app isn't using yet.
#
# Nothing here may stop the app from booting: every failure is logged and
# the already-installed yt-dlp keeps serving.

set -eu

# Upper bound on any single upgrade. At startup it caps how long an
# unreachable PyPI can delay boot (keep the Dockerfile's HEALTHCHECK
# --start-period comfortably above this); in the loop it stops one wedged
# pip from silently ending all further updates for the container's life.
UPDATE_TIMEOUT_SECONDS=120

log() {
    echo "[entrypoint] $(date '+%Y-%m-%d %H:%M:%S') $*"
}

# Anything that isn't a recognised negative counts as "on", matching how
# the rest of crate's boolean env vars behave (pydantic-settings).
is_disabled() {
    case "$(printf '%s' "${1:-}" | tr '[:upper:]' '[:lower:]')" in
        0 | false | no | off) return 0 ;;
        *) return 1 ;;
    esac
}

ytdlp_version() {
    yt-dlp --version 2>/dev/null || echo "unknown"
}

# Hours -> "<seconds> <label>", falling back to the default for anything
# unparseable or non-positive rather than sleeping zero and hammering PyPI.
parse_interval() {
    python3 - "${1:-}" <<'PY'
import sys

DEFAULT_HOURS = 24.0
raw = sys.argv[1] if len(sys.argv) > 1 else ""
try:
    hours = float(raw)
except ValueError:
    hours = 0.0
if hours <= 0:
    print(
        f"[entrypoint] YTDLP_UPDATE_INTERVAL_HOURS={raw!r} is not a positive "
        f"number; falling back to {DEFAULT_HOURS:g}h",
        file=sys.stderr,
    )
    hours = DEFAULT_HOURS
print(f"{int(hours * 3600)} {hours:g}h")
PY
}

update_ytdlp() {
    timeout "$UPDATE_TIMEOUT_SECONDS" pip install --no-cache-dir --upgrade \
        --disable-pip-version-check --no-input yt-dlp
}

YTDLP_AUTO_UPDATE="${YTDLP_AUTO_UPDATE:-true}"
YTDLP_UPDATE_INTERVAL_HOURS="${YTDLP_UPDATE_INTERVAL_HOURS:-24}"

if is_disabled "$YTDLP_AUTO_UPDATE"; then
    log "yt-dlp auto-update off (YTDLP_AUTO_UPDATE=$YTDLP_AUTO_UPDATE), staying on $(ytdlp_version)"
else
    installed="$(ytdlp_version)"
    log "updating yt-dlp (currently $installed)..."
    if update_ytdlp; then
        log "yt-dlp is now $(ytdlp_version)"
    else
        log "yt-dlp update failed or timed out; continuing on $installed"
    fi

    interval="$(parse_interval "$YTDLP_UPDATE_INTERVAL_HOURS")"
    sleep_seconds="${interval% *}"
    log "scheduling yt-dlp updates every ${interval#* } (${sleep_seconds}s)"
    (
        while true; do
            sleep "$sleep_seconds"
            installed="$(ytdlp_version)"
            if update_ytdlp; then
                current="$(ytdlp_version)"
                if [ "$current" != "$installed" ]; then
                    log "yt-dlp $installed -> $current on disk. The running crate" \
                        "process imported $installed at startup and keeps using it;" \
                        "restart the container to pick $current up."
                else
                    log "yt-dlp already up to date ($current)"
                fi
            else
                log "yt-dlp update failed; keeping $installed"
            fi
        done
    ) &
fi

exec "$@"
