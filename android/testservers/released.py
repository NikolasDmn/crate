#!/usr/bin/env python3
"""Uses the release build as a person would: released.py APK OUTDIR

The other tests need the debug build, which still holds all library code. This one installs APK fresh and taps
through what depends on that code: signing in to both kinds of server, crate, YouTube, guests and casting.
Needs the servers of start.py and crate_server.py on this machine, and an emulator.
"""
import json
import pathlib
import re
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

APP = "io.github.nikolasdmn.crate"
CRATE = "http://localhost:8124"
apk, out = sys.argv[1], pathlib.Path(sys.argv[2])
said = lambda text: print(text, flush=True)


def adb(*args):
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=120).stdout


def shell(command):
    return adb("shell", command)


def shot(name):
    (out / f"{name}.png").write_bytes(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout)


def nodes():
    """What is on the screen: words and the place to tap. Empty while it moves too much to be read."""
    shell("rm -f /data/local/tmp/window.xml; uiautomator dump /data/local/tmp/window.xml")
    try:
        tree = ET.fromstring(shell("cat /data/local/tmp/window.xml"))
    except ET.ParseError:
        return []
    found = []
    for node in tree.iter("node"):
        left, top, right, bottom = map(int, re.findall(r"-?\d+", node.get("bounds")))
        for words in {node.get("text"), node.get("content-desc")} - {"", None}:
            found.append((words, (left + right) // 2, (top + bottom) // 2))
    # A slow emulator's own launcher can hang, and its dialog then covers the app. The app itself must not.
    if any(words.startswith("Pixel Launcher isn") for words, _, _ in found):
        for _, x, y in [n for n in found if n[0] == "Close app"]:
            shell(f"input tap {x} {y}")
        return []
    return found


def until(what, check, seconds=30):
    end = time.monotonic() + seconds
    while True:
        result = check()
        if result:
            return result
        if time.monotonic() > end:
            shot("failed")
            raise AssertionError(f"{what}. On the screen: {[words for words, _, _ in nodes()]}. Playing: {playing()}")
        time.sleep(0.5)


def find(words, part=False):
    return [n for n in nodes() if (words in n[0] if part else n[0] == words)]


def see(words, seconds=30, part=False):
    return until(f"'{words}' never came", lambda: find(words, part), seconds)


def tap(words, seconds=30, last=False):
    _, x, y = see(words, seconds)[-1 if last else 0]
    shell(f"input tap {x} {y}")
    time.sleep(1)


def write(field, text):
    tap(field, last=True)  # its name stands above it as well
    shell(f"input text '{text}'")
    time.sleep(0.5)
    if "mInputShown=true" in shell("dumpsys input_method"):
        shell("input keyevent KEYCODE_ESCAPE")
        time.sleep(1)


def reach(words):
    """Scrolls down to a row."""
    for _ in range(12):
        if find(words):
            return
        shell("input swipe 500 1500 500 900 400")
        time.sleep(1)
    raise AssertionError(f"no row '{words}'. On the screen: {[w for w, _, _ in nodes()]}")


def playing():
    """(is playing, title) of the app's media session."""
    text = shell("dumpsys media_session")
    at = text.find(f"package={APP}")
    mine = text[at:at + 3000] if at >= 0 else ""
    title = re.search(r"description=(.*?), ", mine)
    return "state=PLAYING" in mine, title and title.group(1)


def plays(title, seconds=40):
    until(f"'{title}' never played", lambda: playing() == (True, title), seconds)


def key(name):
    shell(f"input keyevent KEYCODE_{name}")
    time.sleep(1)


def http(path, data=None, kind="application/x-www-form-urlencoded"):
    request = urllib.request.Request(CRATE + path, data, {"Content-Type": kind} if data else {})
    try:
        with urllib.request.urlopen(request, timeout=40) as answer:
            return answer.read().decode()
    except urllib.error.HTTPError as e:
        return f"{e.code} {e.read().decode()}"


def sign_in(port):
    write("Server address", f"http://10.0.2.2:{port}")
    write("Name", "tester")
    write("Password", "tester-password")
    tap("Sign in", last=True)
    see("Recently added", 60)


def steps():
    sign_in(4533)
    said("signed in to Navidrome")

    code = http("/test/code").strip()
    link = "crate://connect?" + urllib.parse.urlencode({"server": "http://10.0.2.2:8124", "code": code})
    shell(f"am start -a android.intent.action.VIEW -d '{link}' {APP}")
    tap("Connect", last=True)
    see("YouTube is on", part=True)
    said("connected to crate")

    tap("Search", last=True)
    write("Search your music", "willow")
    tap("willow three", 40)
    plays("willow three", 60)
    key("MEDIA_PAUSE")
    shot("youtube")
    said("played a song from YouTube")

    tap("willow three", last=True)  # the small player at the bottom
    tap("Queue")
    tap("Let guests add songs")
    tap("Start")
    see("Scan to add songs")
    shot("guests")
    page = "/guest/" + json.loads(http("/test/guests"))[-1]
    listed = http(page + "?q=Part+2")
    song = re.search(r'name="id" value="([^"]+)"', listed)
    assert song and "Part 2" in listed, listed
    answer = http(page, urllib.parse.urlencode({"id": song.group(1), "q": ""}).encode())
    assert "Added to the queue" in answer, answer
    see("1 song added")
    key("MEDIA_PLAY")
    plays("Part 2")
    key("MEDIA_PAUSE")
    # Android can end the app at any time. The page goes on, as its code is on a wall.
    shell(f"am force-stop {APP}")
    shell(f"am start -W -n {APP}/crate.app.MainActivity")
    until("the page did not come back", lambda: "Part 2" in http(page + "?q=Part+2"), 60)
    said("the guest page outlived the app")
    found = http(page + "?q=willow")
    assert "willow one" in found, found
    said("a guest searched, and the song they added played")
    see("Continue listening")
    tap("Part 2", last=True)
    tap("Queue")
    tap("Let guests add songs")
    tap("Stop")
    see("Start")
    assert "Part 2" not in http(page + "?q=Part+2"), "the page must be closed"

    answer = http("/listen/api/queue", json.dumps({"item_id": song.group(1)}).encode(), "application/json")
    assert "added" in answer, answer
    said("a song came from crate's own page")

    shell(f"am force-stop {APP}")
    shell(f"am start -W -n {APP}/crate.app.MainActivity")
    tap("Settings")
    tap("Playing and sound")
    tap("Sound")
    reach("Chromecast")
    tap("Chromecast")
    time.sleep(5)
    key("MEDIA_PLAY")
    until("no music with casting on", lambda: playing()[0])
    key("MEDIA_PAUSE")
    routes = shell("dumpsys media_router")
    assert APP in routes, "the app never looked for speakers"
    shot("casting")
    said("looks for speakers, and plays on the phone without one")

    shell(f"am force-stop {APP}")
    shell(f"am start -W -n {APP}/crate.app.MainActivity")
    tap("Settings")
    tap("Account and backup")
    reach("Add a server")
    tap("Add a server")
    sign_in(8096)
    said("signed in to Jellyfin as well")


adb("logcat", "-c")
shell("settings put secure show_ime_with_hard_keyboard 0")
shell("settings put secure autofill_service null")
adb("uninstall", APP)
installed = adb("install", apk)
assert "Success" in installed, installed
shell(f"pm grant {APP} android.permission.POST_NOTIFICATIONS")
shell(f"am start -W -n {APP}/crate.app.MainActivity")
try:
    steps()
finally:
    log = adb("logcat", "-d")
    (out / "release-log.txt").write_text(log)
    mine = set(re.findall(rf"Start proc (\d+):{re.escape(APP)}/", log))
    bad = [line for line in log.splitlines() if line.split()[2:3] and line.split()[2] in mine and re.search(
        r"FATAL EXCEPTION|ClassNotFoundException|NoClassDefFoundError|NoSuchMethod|NoSuchField|SerializationException|AbstractMethodError", line)]
    print("\n".join(bad[:40]), flush=True)
assert not any("FATAL EXCEPTION" in line for line in bad), "the app crashed"
print("OK (release)")
