#!/usr/bin/env python3
"""Start Navidrome and Jellyfin in Docker with a small generated library, for tests.

Usage: start.py WORKDIR. The account on both is tester / tester-password.
"Continuous" is one unbroken signal cut into three FLAC files, so a test can
compare what the player puts out with continuous.pcm, sample by sample.
"""
import array
import json
import math
import pathlib
import random
import subprocess
import sys
import time
import urllib.error
import urllib.request

RATE = 44100
LYRICS = "[00:00.00]A steady tone\n[00:02.50]with a little noise\n[00:05.00]and no words at all"
LONG_LYRICS = "\n".join(f"[00:{n * 0.15:05.2f}]Passing stop {n + 1}" for n in range(40))  # more than a screen
PARTS = (8 * RATE + 1234, 7 * RATE + 777, 8 * RATE)  # cuts that fall inside FLAC blocks
work = pathlib.Path(sys.argv[1]).resolve()
music = work / "music"


def sh(*args):
    subprocess.run(args, check=True, stdout=subprocess.DEVNULL)


def make_music():
    rng = random.Random(7)
    signal = array.array("h")
    for i in range(sum(PARTS)):
        base = 6000 * math.sin(2 * math.pi * 220 * i / RATE) + rng.randint(-1500, 1500)
        signal.extend((int(base), int(base * 0.6)))
    work.mkdir(parents=True, exist_ok=True)
    (work / "continuous.pcm").write_bytes(signal.tobytes())
    at = 0
    for n, frames in enumerate(PARTS, 1):
        chunk = signal[at * 2:(at + frames) * 2].tobytes()
        at += frames
        encode(chunk, "Test Signal", "Continuous", n, f"Part {n}", "0x2B6A78", LYRICS if n == 1 else None)
    names = [("Low Tide", "Harbour Lights", "0x8A3B2A"), ("Paper Moons", "Ada Finch", "0x4A3566"),
             ("Night Bus Home", "The Commuters", "0x1F3D2B"), ("Field Notes", "Ada Finch", "0xB98A3C")]
    songs = {n: shaped(signal[:RATE * 6], n) for n in range(1, 4)}
    for album, artist, colour in names:
        for n in range(1, 4):
            encode(songs[n], artist, album, n, f"Song {n}", colour, LONG_LYRICS if (album, n) == ("Night Bus Home", 2) else None)


def shaped(sound, n):
    """A quiet start, a loud middle with a beat, a break and a fade out, so its waveform is worth looking at."""
    louder = array.array("h")
    for at in range(0, len(sound), 441):
        t = at / len(sound)
        level = 0.15 + t * 1.5 if t < 0.25 else 0.25 if 0.55 < t < 0.68 else 1.0 if t < 0.9 else (1 - t) * 9 + 0.05
        beat = 0.45 + 0.55 * abs(math.sin(t * math.pi * (14 + 5 * n)))
        gain = min(level * beat * 4, 4)
        louder.extend(int(max(-32000, min(32000, value * gain))) for value in sound[at:at + 441])
    return louder.tobytes()


def encode(pcm, artist, album, n, title, colour, lyrics=None):
    folder = music / artist / album
    folder.mkdir(parents=True, exist_ok=True)
    cover = folder / "cover.jpg"
    if not cover.exists():
        sh("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"color={colour}:s=600x600,noise=alls=30", "-frames:v", "1", str(cover))
    subprocess.run(
        ["ffmpeg", "-v", "error", "-y", "-f", "s16le", "-ar", str(RATE), "-ac", "2", "-i", "-",
         "-metadata", f"title={title}", "-metadata", f"artist={artist}", "-metadata", f"album_artist={artist}",
         "-metadata", f"album={album}", "-metadata", f"track={n}", "-metadata", "date=2024",
         *(["-metadata", f"LYRICS={lyrics}"] if lyrics else []), str(folder / f"{n:02}.flac")],
        input=pcm, check=True)


def call(url, body=None, headers=None, method=None):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(url, data, {"Content-Type": "application/json", **(headers or {})}, method=method)
    with urllib.request.urlopen(request, timeout=20) as response:
        text = response.read()
    return json.loads(text) if text else None


def until(what, check, seconds=150):
    end = time.time() + seconds
    while time.time() < end:
        try:
            if check():
                return
        except (urllib.error.URLError, OSError, KeyError, ValueError):
            pass
        time.sleep(1)
    sys.exit(f"Gave up waiting for {what}")


def start_navidrome():
    sh("docker", "run", "-d", "--rm", "--name", "crate-navidrome", "-p", "4533:4533", "-v", f"{music}:/music:ro",
       "-e", "ND_DEVAUTOCREATEADMINPASSWORD=tester-password", "-e", "ND_ENABLEINSIGHTSCOLLECTOR=false",
       # Similar songs would otherwise be asked of outside services, which can take longer than a test waits.
       "-e", "ND_ENABLEEXTERNALSERVICES=false",
       "deluan/navidrome:latest")
    base = "http://localhost:4533"
    until("Navidrome", lambda: urllib.request.urlopen(f"{base}/ping", timeout=5))
    admin = {"value": None}

    def login():
        admin["value"] = call(f"{base}/auth/login", {"username": "admin", "password": "tester-password"})
        return True

    until("the Navidrome admin", login)
    headers = {"X-ND-Authorization": f"Bearer {admin['value']['token']}"}
    call(f"{base}/api/user", {"userName": "tester", "name": "tester", "password": "tester-password", "isAdmin": True}, headers)
    login_query = "u=tester&p=tester-password&v=1.16.1&c=start&f=json"

    def scanned():
        albums = call(f"{base}/rest/getAlbumList2.view?type=newest&size=50&{login_query}")
        return len(albums["subsonic-response"]["albumList2"].get("album", [])) == 5

    call(f"{base}/rest/startScan.view?{login_query}")
    until("the Navidrome scan", scanned)


def start_jellyfin():
    sh("docker", "run", "-d", "--rm", "--name", "crate-jellyfin", "-p", "8096:8096", "-v", f"{music}:/music:ro",
       "jellyfin/jellyfin:latest")
    base = "http://localhost:8096"
    until("Jellyfin", lambda: call(f"{base}/System/Info/Public")["ProductName"])
    until("the Jellyfin wizard", lambda: call(f"{base}/Startup/User")["Name"])
    call(f"{base}/Startup/Configuration", {"UICulture": "en-US", "MetadataCountryCode": "US", "PreferredMetadataLanguage": "en"})
    call(f"{base}/Startup/User", {"Name": "tester", "Password": "tester-password"})
    call(f"{base}/Startup/Complete", method="POST")
    client = 'MediaBrowser Client="start", Device="test", DeviceId="start", Version="1"'
    user = call(f"{base}/Users/AuthenticateByName", {"Username": "tester", "Pw": "tester-password"}, {"Authorization": client})
    headers = {"Authorization": f'{client}, Token="{user["AccessToken"]}"'}
    call(f"{base}/Library/VirtualFolders?name=Music&collectionType=music&refreshLibrary=true",
         {"LibraryOptions": {"EnableInternetProviders": False, "PathInfos": [{"Path": "/music"}]}}, headers)

    asked = {"at": time.time()}

    def scanned():
        # A scan asked for while Jellyfin is still settling in can be dropped.
        if time.time() - asked["at"] > 20:
            asked["at"] = time.time()
            call(f"{base}/Library/Refresh", headers=headers, method="POST")
        items = call(f"{base}/Items?userId={user['User']['Id']}&recursive=true&includeItemTypes=Audio", headers=headers)
        albums = call(f"{base}/Items?userId={user['User']['Id']}&recursive=true&includeItemTypes=MusicAlbum", headers=headers)
        # Albums show up before their artists and covers have been read.
        ready = [a for a in albums["Items"] if a.get("AlbumArtist") and a.get("ImageTags", {}).get("Primary")]
        return items["TotalRecordCount"] == 15 and len(ready) == 5

    until("the Jellyfin scan", scanned)


wanted = sys.argv[2:] or ["navidrome", "jellyfin"]
make_music()
if "navidrome" in wanted:
    start_navidrome()
if "jellyfin" in wanted:
    start_jellyfin()
print("ready")
