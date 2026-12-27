#!/usr/bin/env python3
"""Boots a real Fabric server with one Intercooler jar on every version in gradle/minecraft-versions.txt.

Usage: check-minecraft-versions.py <intercooler.jar> <work dir> [--c2me] [version ...]
Each server generates chunks, packs them cold, restarts, and reads them back. Needs Java 25 (JAVA_HOME) and internet.
Running a server means accepting the Minecraft EULA (https://aka.ms/MinecraftEULA).
"""
import concurrent.futures, json, os, pathlib, re, shutil, subprocess, sys, time, urllib.parse, urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
BAD = re.compile(r"/ERROR\]|/FATAL\]|Exception|NoSuchMethod|Mixin apply .* failed")
IGNORE = re.compile(r"exceptionally|Error loading class: ca/spottedleaf|Failed to retrieve profile")


def fetch(url, target=None):
    request = urllib.request.Request(url, headers={"User-Agent": "minecraft-server-check"})
    with urllib.request.urlopen(request, timeout=120) as response:
        data = response.read()
    return target.write_bytes(data) if target else json.loads(data)


def run(folder, commands, log_name):
    """Starts the server, feeds it (command, text to wait for) pairs, stops it, returns the log."""
    java = os.path.join(os.environ.get("JAVA_HOME", "/usr"), "bin", "java")
    log_path = folder / log_name
    with open(log_path, "w") as log:
        server = subprocess.Popen([java, "-Xmx1600m", "-jar", "server.jar", "nogui"], cwd=folder, text=True,
                                  stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT)

        def wait(text, seconds):
            end = time.time() + seconds
            while time.time() < end and server.poll() is None:
                if text in log_path.read_text(errors="replace"):
                    return
                time.sleep(0.5)
            raise RuntimeError(f"'{text}' did not appear in {log_path}")

        try:
            wait("Done (", 420)
            for command, answer in commands:
                server.stdin.write(command + "\n")
                server.stdin.flush()
                wait(answer, 180)
            server.stdin.write("stop\n")
            server.stdin.flush()
            server.wait(120)
        finally:
            if server.poll() is None:
                server.kill()
    return log_path.read_text(errors="replace")


def check(version, fabric_api, jar, work, c2me):
    folder = work / version
    if folder.exists():
        shutil.rmtree(folder)
    (folder / "mods").mkdir(parents=True)
    meta = "https://meta.fabricmc.net/v2/versions"
    loader, installer = fetch(f"{meta}/loader")[0]["version"], fetch(f"{meta}/installer")[0]["version"]
    fetch(f"{meta}/loader/{version}/{loader}/{installer}/server/jar", folder / "server.jar")
    api = urllib.parse.quote(fabric_api)
    fetch(f"https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/{api}/fabric-api-{api}.jar", folder / "mods/fabric-api.jar")
    shutil.copy(jar, folder / "mods")
    note = ""
    if c2me:
        query = urllib.parse.urlencode({"game_versions": f'["{version}"]', "loaders": '["fabric"]'})
        builds = fetch(f"https://api.modrinth.com/v2/project/c2me-fabric/version?{query}")
        if builds:
            fetch(builds[0]["files"][0]["url"], folder / "mods/c2me.jar")
            note = f", C2ME {builds[0]['version_number']}"
        else:
            note = ", no C2ME build"
    (folder / "eula.txt").write_text("eula=true\n")
    port = 25600 + int(version.replace(".", "").ljust(4, "0")[1:])
    (folder / "server.properties").write_text(f"server-port={port}\nonline-mode=false\nlevel-seed=12345\npause-when-empty-seconds=-1\n")
    try:
        log = run(folder, [("execute in minecraft:overworld run forceload add 0 0 160 160", "force loaded"),
                           ("setblock 20 200 20 minecraft:diamond_block", "Changed the block"),
                           ("save-all flush", "Saved the game"),
                           ("intercooler health", "ntercooler"),
                           ("intercooler cold 0 minecraft:overworld", "Cold pass done")], "first.log")
        regions = folder / "world/dimensions/minecraft/overworld/region"
        linear, mca = list(regions.glob("*.linear")), list(regions.glob("*.mca"))
        log2 = run(folder, [("execute if block 20 200 20 minecraft:diamond_block run say block-survived", "block-survived")], "second.log")
    except RuntimeError as e:
        return version, False, str(e)
    errors = [l for l in (log + log2).splitlines() if BAD.search(l) and not IGNORE.search(l)]
    done = re.search(r"Cold pass done: (.*)", log).group(1)
    ok = bool(linear) and not mca and not errors
    return version, ok, f"{len(linear)} .linear, {len(mca)} .mca{note}; cold pass: {done}" + "".join("\n    " + e[:300] for e in errors[:8])


def main():
    args = sys.argv[1:]
    c2me = "--c2me" in args
    args = [a for a in args if a != "--c2me"]
    if len(args) < 2:
        sys.exit(__doc__)
    jar, work, wanted = pathlib.Path(args[0]).resolve(), pathlib.Path(args[1]).resolve(), args[2:]
    rows = [l.split() for l in (ROOT / "gradle/minecraft-versions.txt").read_text().splitlines() if l.strip() and not l.startswith("#")]
    rows = [r for r in rows if not wanted or r[0] in wanted]
    failed = False
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        for version, ok, text in pool.map(lambda r: check(r[0], r[1], jar, work, c2me), rows):
            print(f"{'OK  ' if ok else 'FAIL'} {version}: {text}", flush=True)
            failed |= not ok
    sys.exit(failed)


if __name__ == "__main__":
    main()
