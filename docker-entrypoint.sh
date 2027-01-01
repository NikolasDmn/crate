#!/bin/sh
# Keeps yt-dlp current inside a long-lived container: once before the app
# starts, then every YTDLP_UPDATE_INTERVAL_HOURS while it runs. How a version is
# tried first, and taken back, is in crate/ytdlp_update.py.
#
# The running app has loaded its yt-dlp already, so what the loop finds is used
# from the next start. All of it lives in the container, and is fetched again
# after the container is recreated.
#
# Nothing here may stop the app from booting: every failure is logged and the
# yt-dlp in use keeps serving.

set -eu

# Upper bound on any single upgrade. At startup it caps how long an
# unreachable PyPI can delay boot (keep the Dockerfile's HEALTHCHECK
# --start-period comfortably above this); in the loop it stops one wedged
# update from silently ending all further updates for the container's life.
UPDATE_TIMEOUT_SECONDS=200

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
    python3 -m yt_dlp --version 2>/dev/null || echo "unknown"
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

export YTDLP_DIR="${YTDLP_DIR:-/opt/yt-dlp}"
export PYTHONPATH="$YTDLP_DIR/current${PYTHONPATH:+:$PYTHONPATH}"

update_ytdlp() {
    timeout "$UPDATE_TIMEOUT_SECONDS" python3 -m crate.ytdlp_update ||
        log "yt-dlp was not updated; continuing on $(ytdlp_version)"
}

YTDLP_AUTO_UPDATE="${YTDLP_AUTO_UPDATE:-true}"
YTDLP_UPDATE_INTERVAL_HOURS="${YTDLP_UPDATE_INTERVAL_HOURS:-24}"

if is_disabled "$YTDLP_AUTO_UPDATE"; then
    log "yt-dlp auto-update off (YTDLP_AUTO_UPDATE=$YTDLP_AUTO_UPDATE), staying on $(ytdlp_version)"
else
    log "looking for a newer yt-dlp (now $(ytdlp_version))..."
    update_ytdlp

    interval="$(parse_interval "$YTDLP_UPDATE_INTERVAL_HOURS")"
    sleep_seconds="${interval% *}"
    log "scheduling yt-dlp updates every ${interval#* } (${sleep_seconds}s)"
    (
        while true; do
            sleep "$sleep_seconds"
            update_ytdlp
        done
    ) &
fi

exec "$@"
