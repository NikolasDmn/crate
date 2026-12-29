"""Tags, crate's ownership marks and covers in the files crate keeps.

MP3 (ID3), M4A (MP4 atoms) and Opus (Vorbis comments) keep the same things in
different places; the rest of crate only sees the functions here. Reading
never guesses: a file that can't be read raises, and the caller decides.
"""
from __future__ import annotations

import base64
from pathlib import Path

from mutagen.easyid3 import EasyID3
from mutagen.easymp4 import EasyMP4
from mutagen.flac import Picture
from mutagen.id3 import ID3, TXXX, ID3NoHeaderError
from mutagen.mp3 import MP3
from mutagen.mp4 import MP4, MP4Cover, MP4FreeForm
from mutagen.oggopus import OggOpus

# Every kind of file a pool can hold.
SUFFIXES = (".mp3", ".m4a", ".opus")

TITLE, ARTIST, ALBUMARTIST, TRACK = "title", "artist", "albumartist", "tracknumber"
_ATOM = "----:com.apple.iTunes:"


def _kind(path: Path) -> str:
    suffix = path.suffix.lower()
    return suffix if suffix in (".m4a", ".opus") else ".mp3"


def _easy(path: Path):
    kind = _kind(path)
    if kind == ".m4a":
        return EasyMP4(path)
    if kind == ".opus":
        return OggOpus(path)
    try:
        return EasyID3(path)
    except ID3NoHeaderError:
        tags = EasyID3()
        tags.save(path)
        return EasyID3(path)


def write_tags(path: Path, **tags: str) -> None:
    """Set these tags and leave every other one alone."""
    file = _easy(path)
    for name, value in tags.items():
        file[name] = value
    if _kind(path) == ".mp3":
        file.save(path)
    else:
        file.save()


def read_tags(path: Path) -> tuple[str | None, str | None]:
    """(title, artist). Never writes, unlike write_tags on an MP3 without a header."""
    kind = _kind(path)
    file = EasyMP4(path) if kind == ".m4a" else OggOpus(path) if kind == ".opus" else EasyID3(path)
    return (file.get(TITLE) or [None])[0], (file.get(ARTIST) or [None])[0]


def write_marks(path: Path, marks: dict[str, str]) -> None:
    """Private fields that media servers don't show."""
    kind = _kind(path)
    if kind == ".m4a":
        file = MP4(path)
        for name, value in marks.items():
            file[_ATOM + name] = [MP4FreeForm(value.encode())]
        file.save()
    elif kind == ".opus":
        file = OggOpus(path)
        for name, value in marks.items():
            file[name] = value
        file.save()
    else:
        id3 = ID3(path)
        for name, value in marks.items():
            id3.setall(f"TXXX:{name}", [TXXX(encoding=3, desc=name, text=value)])
        id3.save(path)


def read_mark(path: Path, name: str) -> str | None:
    kind = _kind(path)
    if kind == ".m4a":
        values = MP4(path).get(_ATOM + name)
        return bytes(values[0]).decode() if values else None
    if kind == ".opus":
        values = OggOpus(path).get(name)
        return values[0] if values else None
    for frame in ID3(path).getall("TXXX"):
        if frame.desc == name and frame.text:
            return frame.text[0]
    return None


def info(path: Path) -> tuple[float, int]:
    """(seconds, bits per second). The bitrate is 0 when the file doesn't say."""
    kind = _kind(path)
    if kind == ".mp3":
        found = MP3(path).info
        return found.length, int(found.bitrate or 0)
    found = (MP4 if kind == ".m4a" else OggOpus)(path).info
    rate = int(getattr(found, "bitrate", 0) or 0)
    if not rate and found.length:
        rate = int(path.stat().st_size * 8 / found.length)
    return found.length, rate


def cover(path: Path) -> tuple[bytes, str] | None:
    """(image, media type) of the embedded cover, if there is one."""
    kind = _kind(path)
    if kind == ".m4a":
        covers = MP4(path).get("covr")
        if not covers:
            return None
        png = getattr(covers[0], "imageformat", None) == MP4Cover.FORMAT_PNG
        return bytes(covers[0]), "image/png" if png else "image/jpeg"
    if kind == ".opus":
        blocks = OggOpus(path).get("metadata_block_picture")
        if not blocks:
            return None
        picture = Picture(base64.b64decode(blocks[0]))
        return picture.data, picture.mime or "image/jpeg"
    pictures = ID3(path).getall("APIC")
    return (pictures[0].data, pictures[0].mime or "image/jpeg") if pictures else None
