#!/usr/bin/env python3
"""Find the narration on this Mac instead of on the phone, to save the phone's battery.

    python3 -I tools/process_on_mac.py list             titles on the phone, and which are waiting
    python3 -I tools/process_on_mac.py run              every title waiting for a Mac
    python3 -I tools/process_on_mac.py run "Elf"        titles with this in their name
    python3 -I tools/process_on_mac.py run "Elf" --again    even if the phone already has its narration

Copies the title's audio and subtitles from the phone, runs the app's own narration detection here
(`adlab season`), and copies the results back. It also makes the
fingerprints and cleans up the narration. AD Sync picks everything up by itself while it's open. Set "After a download" to "Wait for my Mac to
find it" in the app's Settings so the phone doesn't start on it first.

Needs Xcode, Apple Intelligence on this Mac, the phone paired with Xcode (cable or same Wi-Fi) and unlocked,
and apps/ios/local.mk with DEVICE (and BUNDLE_ID, if you changed it). Copies are kept in work/phone/.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ADLAB = ROOT / "work/bin/adlab"
AUDIO = {".mp3", ".m4a", ".aac", ".wav", ".flac", ".m4b"}      # as audioExtensions in Zip.swift
MARKER = "from_mac.json"                                        # as Library.macMarker


def settings():
    s = {"BUNDLE_ID": "com.andadapt.adlab"}
    f = ROOT / "apps/ios/local.mk"
    if f.exists():
        for line in f.read_text().splitlines():
            m = re.match(r"\s*(\w+)\s*[:?]?=\s*(.*?)\s*(#.*)?$", line)
            if m:
                s[m[1]] = m[2]
    if not s.get("DEVICE"):
        sys.exit("Set DEVICE = <your iPhone's UDID> in apps/ios/local.mk (find it with: xcrun devicectl list devices).")
    return s


class Phone:
    def __init__(self, s):
        self.device, self.bundle = s["DEVICE"], s["BUNDLE_ID"]

    def _run(self, *args):
        with tempfile.TemporaryDirectory() as d:
            out = Path(d) / "out.json"
            r = subprocess.run(["xcrun", "devicectl", *args[:3], "--device", self.device, "--domain-type", "appDataContainer",
                                "--domain-identifier", self.bundle, *args[3:], "--json-output", str(out)],
                               capture_output=True, text=True)
            data = json.loads(out.read_text()) if out.exists() and out.stat().st_size else {}
            return r.returncode, data, (r.stderr or r.stdout).strip()

    def files(self, folder):
        """Paths of the files under `folder`, relative to it."""
        code, data, err = self._run("device", "info", "files", "--subdirectory", folder)
        if code:
            sys.exit(f"The phone couldn't be read. Is it unlocked and on the same network, and is AD Sync installed?\n{err}")
        names = [f.get("relativePath") or f.get("name") or "" for f in data.get("result", {}).get("files", [])]
        return [n.removeprefix(folder).lstrip("/") for n in names]

    def get(self, src, dest):
        dest.parent.mkdir(parents=True, exist_ok=True)
        code, _, err = self._run("device", "copy", "from", "--source", src, "--destination", str(dest))
        if code:
            raise RuntimeError(f"Couldn't copy {src} from the phone: {err}")

    def put(self, src, dest):
        code, _, err = self._run("device", "copy", "to", "--source", str(src), "--destination", dest)
        if code:
            raise RuntimeError(f"Couldn't copy {src.name} to the phone: {err}")


def titles(phone):
    names = phone.files("Documents/Library")
    out = []
    with tempfile.TemporaryDirectory() as d:
        for n in names:
            m = re.fullmatch(r"([\w-]+)/title\.json", n)
            if not m:
                continue
            f = Path(d) / f"{m[1]}.json"
            phone.get(f"Documents/Library/{n}", f)
            t = json.loads(f.read_text())
            t["files"] = [x[len(m[1]) + 1:] for x in names if x.startswith(m[1] + "/")]
            out.append(t)
    return sorted(out, key=lambda t: t["name"].lower())


def has_narration(t):
    return bool(t["episodes"]) and all(f"results/{e}_voice.json" in t["files"] for e in t["episodes"])


def waiting(t):
    return bool(t["episodes"]) and t["stage"] in ("needsProcessing", "failed") and not has_narration(t)


def build():
    src = sorted((ROOT / "apps/ios/Shared").glob("*.swift")) + [ROOT / "apps/ios/MacCLI/main.swift"]
    if ADLAB.exists() and all(f.stat().st_mtime <= ADLAB.stat().st_mtime for f in src):
        return
    print("Building the Mac engine…", flush=True)
    ADLAB.parent.mkdir(parents=True, exist_ok=True)
    if subprocess.run(["xcrun", "swiftc", "-O", *map(str, src), "-o", str(ADLAB)], stderr=subprocess.DEVNULL).returncode:
        sys.exit("The Mac engine didn't build. Is Xcode selected? (sudo xcode-select -s /Applications/Xcode.app)")


def process(phone, t, again=False):
    base, here = f"Documents/Library/{t['id']}", ROOT / "work/phone" / t["id"]
    start = time.time()
    print(f"{t['name']}: copying from the phone…", flush=True)
    for sub, local, ok in (("audio", "ad", AUDIO), ("subs", "subs", {".srt"})):
        (here / local).mkdir(parents=True, exist_ok=True)
        wanted = {Path(f).name for f in t["files"] if f.startswith(sub + "/") and Path(f).suffix.lower() in ok}
        for old in (here / local).iterdir():       # subtitles may have been changed or removed on the phone
            if local == "subs" or old.name not in wanted:
                old.unlink()
        for name in sorted(wanted):
            if not (here / local / name).exists():
                part = here / f"{name}.part"       # so a copy that stops part-way isn't taken for a whole one
                phone.get(f"{base}/{sub}/{name}", part)
                part.rename(here / local / name)
    out = here / "out"
    out.mkdir(exist_ok=True)
    results = [out / f"{e}_{kind}.json" for kind in ("pipeline", "voice") for e in t["episodes"]]
    # Finished here before, but not copied (say, the phone was locked): use those, unless the sound or subtitles changed.
    inputs = [f.stat().st_mtime for sub in ("ad", "subs") for f in (here / sub).iterdir()]
    made = [out / "prepared" / f"{e}{x}" for e in t["episodes"] for x in (".fp", ".caf", ".key")]
    if again or not all(r.exists() and r.stat().st_mtime >= max(inputs) for r in results):
        for old in out.glob("*.json"):
            old.unlink()
        print(f"{t['name']}: finding the narration…", flush=True)
        with open(here / "engine_errors.txt", "w") as errors:      # mostly Apple's own notes
            if subprocess.run([str(ADLAB), "season", str(here), str(out), *t["episodes"]], stderr=errors).returncode:
                raise RuntimeError(f"Finding the narration failed. See {errors.name}.")
    if not all(m.exists() and m.stat().st_mtime >= max(r.stat().st_mtime for r in results if r.exists()) for m in made):
        for old in made:
            old.unlink(missing_ok=True)
        print(f"{t['name']}: making the fingerprints and cleaning up the narration…", flush=True)
        with open(here / "engine_errors.txt", "a") as errors:
            if subprocess.run([str(ADLAB), "prepare", str(here), str(out), str(out / "prepared"), *t["episodes"]], stderr=errors).returncode:
                raise RuntimeError(f"Getting it ready to watch failed. See {errors.name}.")
    missing = [r.name for r in results + made if not r.exists()]
    if missing:
        raise RuntimeError("Missing results: " + ", ".join(missing))
    print(f"{t['name']}: copying the results to the phone…", flush=True)
    for r in results:
        phone.put(r, f"{base}/results/{r.name}")
    for m in made:
        phone.put(m, f"{base}/mac/{m.name}")
    marker = out / MARKER                          # last, so the app only uses a complete set
    marker.write_text(json.dumps({"audio": {f.stem: f.stat().st_size for f in (here / "ad").iterdir()}}))
    phone.put(marker, f"{base}/results/{MARKER}")
    print(f"{t['name']}: done in {(time.time() - start) / 60:.1f} minutes. Open AD Sync on the phone to finish.", flush=True)


def main():
    p = argparse.ArgumentParser(description="Find the narration on this Mac instead of on the phone.")
    p.add_argument("command", choices=["list", "run"])
    p.add_argument("name", nargs="?", help="only titles with this in their name")
    p.add_argument("--again", action="store_true", help="also titles whose narration has been found")
    a = p.parse_args()
    if "DEVELOPER_DIR" not in os.environ and Path("/Applications/Xcode.app").exists():
        os.environ["DEVELOPER_DIR"] = "/Applications/Xcode.app/Contents/Developer"
    phone = Phone(settings())
    found = [t for t in titles(phone) if not a.name or a.name.lower() in t["name"].lower()]
    if a.command == "list":
        for t in found:
            state = "waiting" if waiting(t) else "full soundtrack only" if t.get("soundtrackOnly") else t["stage"]
            print(f"{t['name']}: {state}, {len(t['episodes'])} file{'' if len(t['episodes']) == 1 else 's'}")
        if not found:
            print("No titles.")
        return
    todo = [t for t in found if t["episodes"] and (waiting(t) or (a.name and (a.again or not has_narration(t))))]
    if not todo:
        print("Nothing is waiting. To redo a title, give its name and --again.")
        return
    build()
    failed = 0
    for t in todo:
        try:
            process(phone, t, a.again)
        except RuntimeError as e:
            failed += 1
            print(f"{t['name']}: {e}", file=sys.stderr)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
