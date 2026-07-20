FROM python:3.12-slim-bookworm

ENV DEBIAN_FRONTEND=noninteractive \
    PYTHONUNBUFFERED=1

RUN apt-get update && apt-get install -y --no-install-recommends \
        ffmpeg \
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

ENV MUSIC_ROOT=/data/music-misc
VOLUME /data/music-misc
EXPOSE 8000

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s \
    CMD curl -f http://localhost:8000/health || exit 1

CMD ["uvicorn", "crate.api:app", "--host", "0.0.0.0", "--port", "8000"]
