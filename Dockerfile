FROM python:3.12-slim-bookworm

ENV DEBIAN_FRONTEND=noninteractive \
    PYTHONUNBUFFERED=1

RUN apt-get update && apt-get install -y --no-install-recommends \
        ffmpeg \
        libchromaprint-tools \
        curl \
        ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# rsgain isn't reliably packaged in Debian's own repos yet -- grab the
# upstream .deb release instead (has no Alpine/musl build, hence Debian base).
ARG RSGAIN_VERSION=3.7
RUN curl -fsSL -o /tmp/rsgain.deb \
        "https://github.com/complexlogic/rsgain/releases/download/v${RSGAIN_VERSION}/rsgain_${RSGAIN_VERSION}_amd64.deb" \
    && apt-get update \
    && apt-get install -y --no-install-recommends /tmp/rsgain.deb \
    && rm -f /tmp/rsgain.deb \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app
COPY pyproject.toml .
COPY crate ./crate
RUN pip install --no-cache-dir .

# A JavaScript runtime for yt-dlp. YouTube now needs one to unlock most
# audio formats; without it yt-dlp warns "JS runtimes: none" and some
# downloads fail with 403.
RUN pip install --no-cache-dir deno

COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh
RUN chmod +x /usr/local/bin/docker-entrypoint.sh

ENV MUSIC_ROOT=/data/music-misc \
    YTDLP_AUTO_UPDATE=true \
    YTDLP_UPDATE_INTERVAL_HOURS=24
VOLUME /data/music-misc
EXPOSE 8000

# start-period covers the entrypoint's startup yt-dlp upgrade (bounded at
# 120s there), during which nothing is listening on 8000 yet. A healthy
# reply ends the period early, so this costs nothing on a fast pull.
HEALTHCHECK --interval=30s --timeout=5s --start-period=150s \
    CMD curl -f http://localhost:8000/health || exit 1

ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]
# No proxy-header rewriting: AUTH_MODE=proxy must see who really connected.
CMD ["uvicorn", "crate.api:app", "--host", "0.0.0.0", "--port", "8000", "--no-proxy-headers"]
