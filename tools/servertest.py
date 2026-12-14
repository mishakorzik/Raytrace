"""Starts real Fabric dedicated servers with the built mod and reports Raytrace's start-up self-checks for each.

    python tools/servertest.py <workDir> <modJar> <version> [<version> ...] [--parallel N] [--keep] [--e2e] [--walk]

For every Minecraft version it prepares <workDir>/<version>/ (the Fabric server launcher, Fabric API from Modrinth, the mod,
eula.txt and a small server.properties in offline mode), starts the server with the Java that version needs, waits for the
line that ends Raytrace's self-checks and stops the server. The result per version is the self-check summary plus every
warning or error Raytrace logged. Needs JDK 17, 21 and 25; set JAVA17 / JAVA21 / JAVA25 to their java executables if they
are not in D:\\Java.

--e2e and --walk connect real clients (mineflayer, see tools/e2e): --e2e checks the masked cave of bot.js, --walk the walking
pigs of walkers.js that are hidden and shown again and again. Both can run in the same server.
"""
import json
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request

LOADER = "0.20.1"
INSTALLER = "1.1.2"
USER_AGENT = "raytrace-servertest/1.0"
JAVA = {
    17: os.environ.get("JAVA17", r"D:\Java\jdk17.0.13\bin\java.exe"),
    21: os.environ.get("JAVA21", r"D:\Java\jdk21.0.8\bin\java.exe"),
    25: os.environ.get("JAVA25", r"D:\Java\jdk25.0.2\bin\java.exe"),
}


def java_for(version):
    parts = [int(p) for p in re.findall(r"\d+", version)]
    if parts[0] >= 26:
        return JAVA[25]
    if parts[0] == 1 and (parts[1] > 20 or (parts[1] == 20 and len(parts) > 2 and parts[2] >= 5)):
        return JAVA[21]
    return JAVA[17]


def fetch(url, target):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=120) as response, open(target, "wb") as out:
        shutil.copyfileobj(response, out)


def fabric_api_url(version):
    query = urllib.parse.urlencode({"loaders": '["fabric"]', "game_versions": json.dumps([version])})
    request = urllib.request.Request("https://api.modrinth.com/v2/project/P7dR8mSH/version?" + query, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        versions = json.load(response)
    for entry in versions:
        if version in entry["game_versions"]:
            primary = next((f for f in entry["files"] if f.get("primary")), entry["files"][0])
            return primary["url"], primary["filename"]
    raise RuntimeError("no Fabric API for " + version)


def prepare(work, mod, version, port):
    directory = os.path.join(work, version)
    mods = os.path.join(directory, "mods")
    os.makedirs(mods, exist_ok=True)
    # A vanilla server jar fetched earlier (RAYTRACE_SERVER_JARS/<version>/server.jar) saves the launcher its biggest download.
    # A broken-off earlier download is replaced as well.
    cached = os.environ.get("RAYTRACE_SERVER_JARS")
    source = os.path.join(cached, version, "server.jar") if cached else None
    target = os.path.join(directory, "server.jar")
    if source and os.path.exists(source) and (not os.path.exists(target) or os.path.getsize(target) != os.path.getsize(source)):
        shutil.copy(source, target)
    launcher = os.path.join(directory, "fabric-server-launch.jar")
    if not os.path.exists(launcher):
        fetch("https://meta.fabricmc.net/v2/versions/loader/%s/%s/%s/server/jar" % (version, LOADER, INSTALLER), launcher)
    if not any(name.startswith("fabric-api") for name in os.listdir(mods)):
        url, name = fabric_api_url(version)
        fetch(url, os.path.join(mods, name))
    for name in os.listdir(mods):
        if name.startswith("Raytrace"):
            os.remove(os.path.join(mods, name))
    shutil.copy(mod, os.path.join(mods, os.path.basename(mod)))
    with open(os.path.join(directory, "eula.txt"), "w") as out:
        out.write("eula=true\n")
    with open(os.path.join(directory, "server.properties"), "w") as out:
        out.write("online-mode=false\nserver-port=%d\nview-distance=6\nsimulation-distance=5\nspawn-protection=0\nlevel-seed=raytrace\nmotd=raytrace test\nsync-chunk-writes=false\n" % port)
    return directory


def run(work, mod, version, port, keep, results):
    # A download that breaks off (the launcher fetches the game and its libraries) is retried; anything else is the result.
    for attempt in range(3):
        run_once(work, mod, version, port, keep, results)
        if not results[version].get("setup_failed"):
            return
        time.sleep(5)


def run_once(work, mod, version, port, keep, results):
    started = time.time()
    try:
        directory = prepare(work, mod, version, port)
    except Exception as exception:
        results[version] = {"status": "SETUP FAILED", "lines": [repr(exception)], "seconds": 0, "setup_failed": True}
        return
    log_path = os.path.join(directory, "test-output.log")
    jvm = ["-Xms1G", "-Xmx2G", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"]
    if os.name == "nt":
        # Downloads (the vanilla server, libraries) trust what Windows trusts, as a proxy or antivirus may sign HTTPS itself.
        jvm.append("-Djavax.net.ssl.trustStoreType=Windows-ROOT")
    process = subprocess.Popen([java_for(version)] + jvm + ["-jar", "fabric-server-launch.jar", "nogui"], cwd=directory,
                               stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    lines = []
    raytrace = []
    status = "TIMEOUT"
    deadline = time.time() + 900
    stop_at = None
    output = queue.Queue()

    def pump():
        for line in process.stdout:
            output.put(line)
        output.put(None)

    threading.Thread(target=pump, daemon=True).start()

    def command(text):
        try:
            process.stdin.write(text + "\n")
            process.stdin.flush()
        except Exception:
            pass

    def start_bot(script, into):
        started = subprocess.Popen(["node", os.path.join(os.path.dirname(os.path.abspath(__file__)), "e2e", script), "127.0.0.1", str(port), version],
                                   cwd=BOT_DIR, env=dict(os.environ, NODE_PATH=os.path.join(BOT_DIR, "node_modules")),
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")

        def pump_bot():
            for bot_line in started.stdout:
                into.put(bot_line)

        threading.Thread(target=pump_bot, daemon=True).start()
        return started

    bot = None
    bot_result = None
    bot_output = queue.Queue()
    walker = None
    walk_result = None
    walk_output = queue.Queue()
    checks_done = False
    commands_sent = None
    why_lines = []
    reloaded = False
    exited = {}
    with open(log_path, "w", encoding="utf-8") as log:
        while True:
            try:
                line = output.get(timeout=1)
            except queue.Empty:
                line = ""
            if line is None:
                break
            if line:
                log.write(line)
                lines.append(line.rstrip())
                lower = line.lower()
                if "raytrace" in lower and ("warn" in lower or "error" in lower or "self-check" in lower or "enabled on" in lower):
                    raytrace.append(line.rstrip())
                if "raytrace self-checks passed" in lower:
                    status = "PASSED"
                    checks_done = True
                elif "raytrace self-checks:" in lower:
                    status = "FAILED"
                    checks_done = True
                elif "---- minecraft crash report ----" in lower or "this crash report has been saved" in lower:
                    status = "CRASHED"
                    stop_at = stop_at or time.time()
                if E2E and "Done (" in line and bot is None:
                    for text in E2E_BUILD:
                        command(text)
                    time.sleep(3)
                    bot = start_bot("bot.js", bot_output)
                if WALK and "Done (" in line and walker is None:
                    for text in WALK_BUILD:
                        if text == "WAIT":
                            # Entities of chunks just force-loaded come a moment later; the pigs of an earlier run must be gone first.
                            time.sleep(3)
                        else:
                            command(text)
                    time.sleep(3)
                    walker = start_bot("walkers.js", walk_output)
                if WALK and "RtWalker joined the game" in line:
                    # Operator for /data, which tells the bot where the server has each pig.
                    command("op RtWalker")
                    command("gamemode survival RtWalker")
                    command("tp RtWalker 70.5 -30 15.5 -90 0")
                if E2E and "RtBot joined the game" in line:
                    command("gamemode creative RtBot")
                    command("tp RtBot 11.5 -27 11.5 -90 0")
                if E2E and "cell " in line and " real=" in line:
                    why_lines.append(line[line.index("cell "):].rstrip())
                if E2E and "Raytrace configuration reloaded" in line:
                    reloaded = True
            while not bot_output.empty():
                bot_line = bot_output.get().rstrip()
                log.write("[bot] " + bot_line + "\n")
                if bot_line.startswith("PHASE1 "):
                    # The admin command, from the console, while the pocket is still sealed; then the tunnel into the pocket opens.
                    command("raytrace why RtBot 17 -25 12")
                    command("raytrace why RtBot 15 -25 12")
                    command("fill 15 -26 11 17 -25 11 minecraft:air")
                elif bot_line.startswith("PHASE2 "):
                    command("fill 15 -26 11 17 -25 11 minecraft:stone")
                elif bot_line.startswith("RESULT "):
                    bot_result = json.loads(bot_line[7:])
                    if "error" not in bot_result:
                        command("raytrace reload")
                        commands_sent = time.time()
            while not walk_output.empty():
                walk_line = walk_output.get().rstrip()
                log.write("[walk] " + walk_line + "\n")
                if walk_line.startswith("WALL_UP "):
                    command(WALK_WALL_UP)
                elif walk_line.startswith("WALL_DOWN "):
                    command(WALK_WALL_DOWN)
                elif walk_line.startswith("RESULT "):
                    walk_result = json.loads(walk_line[7:])
            # A client that ended without its RESULT (a version it cannot speak, a crash) is a result too: waiting for it would only
            # run into the deadline. Its last lines get a few seconds to arrive first.
            now = time.time()
            for name in ("bot", "walker"):
                client = bot if name == "bot" else walker
                if client is not None and client.poll() is not None:
                    exited.setdefault(name, now)
                    if now - exited[name] > 3:
                        if name == "bot" and bot_result is None:
                            bot_result = {"error": "the bot ended without a result (exit code %s)" % client.returncode}
                        elif name == "walker" and walk_result is None:
                            walk_result = {"error": "the walker ended without a result (exit code %s)" % client.returncode}
            commands_finished = commands_sent is None or (len(why_lines) >= 2 and reloaded) or time.time() - commands_sent > 10
            e2e_finished = not E2E or (bot_result is not None and commands_finished)
            if checks_done and e2e_finished and (not WALK or walk_result is not None) and stop_at is None:
                stop_at = time.time() + 3
            now = time.time()
            if (stop_at is not None and now >= stop_at) or now > deadline:
                if process.poll() is None and not keep:
                    try:
                        process.stdin.write("stop\n")
                        process.stdin.flush()
                    except Exception:
                        pass
                    stop_at = float("inf")
                    deadline = now + 120
                elif now > deadline:
                    process.kill()
                    break
    process.wait(timeout=180)
    for client in (bot, walker):
        if client is not None and client.poll() is None:
            client.kill()
    errors = [l for l in lines if ("ERROR]" in l or "Exception" in l or "/ERROR" in l) and "raytrace" in l.lower()]
    found = raytrace + [e for e in errors if e not in raytrace]
    if E2E:
        verdict = e2e_verdict(bot_result)
        if verdict is None and bot_result is not None:
            # /raytrace why: the hidden ore's cell is fake for the bot, the visible ore's cell is real; /raytrace reload answers.
            hidden_why = next((l for l in why_lines if l.startswith("cell 2,")), None)
            visible_why = next((l for l in why_lines if l.startswith("cell 1,")), None)
            if hidden_why is None or " real=false" not in hidden_why or visible_why is None or " real=true" not in visible_why:
                verdict = "/raytrace why answered " + json.dumps(why_lines)
            elif not reloaded:
                verdict = "/raytrace reload did not answer"
        found.append("e2e: " + json.dumps(bot_result) + " -> " + ("OK" if verdict is None else verdict))
        found.extend("why: " + l for l in why_lines)
        if verdict is not None and status == "PASSED":
            status = "E2E FAILED"
    if WALK:
        if walk_result is None:
            walk_verdict = "the walker reported nothing"
        elif "error" in walk_result:
            walk_verdict = walk_result["error"]
        elif walk_result.get("failures"):
            walk_verdict = "%d of %d rounds wrong" % (len(walk_result["failures"]), walk_result.get("rounds", 0))
        else:
            walk_verdict = None
        found.append("walk: " + json.dumps(walk_result) + " -> " + ("OK" if walk_verdict is None else walk_verdict))
        if walk_verdict is not None and status == "PASSED":
            status = "WALK FAILED"
    setup_failed = status == "TIMEOUT" and any("Failed to setup fabric server" in l or "Failed to download" in l for l in lines)
    results[version] = {"status": status, "lines": found, "seconds": round(time.time() - started), "setup_failed": setup_failed}


# The test cave of tools/e2e/bot.js, built with console commands once the server is up.
E2E = False
BOT_DIR = os.environ.get("RAYTRACE_BOT_DIR", os.getcwd())
E2E_BUILD = [
    "difficulty peaceful",
    "forceload add 0 0 31 31",
    "fill 0 -45 0 31 -15 31 minecraft:stone",
    "fill 9 -27 9 14 -23 14 minecraft:air",
    "setblock 15 -25 12 minecraft:diamond_ore",
    "setblock 17 -25 12 minecraft:diamond_ore",
    "setblock 11 -34 11 minecraft:chest",
    "fill 18 -26 10 20 -24 12 minecraft:air",
    "summon minecraft:pig 19.5 -26 11.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b}",
    "setblock 20 -24 10 minecraft:glowstone",
    "summon minecraft:pig 11.5 -27 13.5 {NoAI:1b,PersistenceRequired:1b,Silent:1b}",
]
E2E_EXPECTED = {"visibleOre": "diamond_ore", "hiddenOre": "deepslate", "hiddenChest": "deepslate", "deepStone": "deepslate", "roomWall": "stone", "roomFloor": "stone", "roomPig": True, "pocketPig": False, "pocketLight": 0,
                # The tunnel: the pig comes once the pocket is in view, and goes once the tunnel is closed again.
                "tunnelPig": True, "tunnelBlock": "air", "closedPig": False}



# The room of tools/e2e/walkers.js, beside the cave: a pen of four walking pigs and a wall the console raises and lowers.
WALK = False
WALK_BUILD = [
    "difficulty peaceful",
    "forceload add 64 0 95 31",
    "fill 64 -45 0 95 -15 31 minecraft:stone",
    "fill 65 -30 1 94 -20 30 minecraft:air",
    "fill 79 -30 9 89 -29 21 minecraft:glass",
    "fill 80 -30 10 88 -29 20 minecraft:air",
    "WAIT",
    "kill @e[type=pig,x=64,y=-45,z=0,dx=31,dy=30,dz=31]",
    "WAIT",
    "summon minecraft:pig 82.5 -30 12.5",
    "summon minecraft:pig 86.5 -30 18.5",
    "summon minecraft:pig 84.5 -30 15.5",
    "summon minecraft:pig 81.5 -30 19.5",
]
WALK_WALL_UP = "fill 75 -30 1 75 -20 30 minecraft:stone"
WALK_WALL_DOWN = "fill 75 -30 1 75 -20 30 minecraft:air"


def e2e_verdict(result):
    if result is None:
        return "the bot reported nothing"
    if "error" in result:
        return result["error"]
    wrong = ["%s=%s (expected %s)" % (key, result.get(key), value) for key, value in E2E_EXPECTED.items() if result.get(key) != value]
    return None if not wrong else ", ".join(wrong)


def main():
    args = sys.argv[1:]
    parallel = 4
    keep = False
    if "--parallel" in args:
        index = args.index("--parallel")
        parallel = int(args[index + 1])
        del args[index:index + 2]
    if "--keep" in args:
        args.remove("--keep")
        keep = True
    if "--e2e" in args:
        args.remove("--e2e")
        global E2E
        E2E = True
    if "--walk" in args:
        args.remove("--walk")
        global WALK
        WALK = True
    work, mod, versions = args[0], os.path.abspath(args[1]), args[2:]
    os.makedirs(work, exist_ok=True)
    results = {}
    pending = list(enumerate(versions))
    threads = []
    while pending or threads:
        while pending and len(threads) < parallel:
            index, version = pending.pop(0)
            thread = threading.Thread(target=run, args=(work, mod, version, 25600 + index, keep, results))
            thread.start()
            threads.append(thread)
        time.sleep(1)
        threads = [t for t in threads if t.is_alive()]
    for version in versions:
        result = results.get(version, {"status": "MISSING", "lines": [], "seconds": 0})
        print("=== %s: %s (%ss)" % (version, result["status"], result["seconds"]))
        for line in result["lines"]:
            print("    " + line)
    sys.exit(0 if all(results.get(v, {}).get("status") == "PASSED" for v in versions) else 1)


if __name__ == "__main__":
    main()
