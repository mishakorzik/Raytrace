"""Runs the hidden-mob check (mobs.js) or the join check (join.js) against a prepared server.

    python tools/e2e/mobs.py [--join | --light | --view | --end] [--rounds N] <serverDir> <version> <port> <java> [<launch argument> ...]

<serverDir> is a server with Raytrace installed, eula.txt accepted, online-mode=false and server-port=<port> (servertest.py
--keep leaves such directories). The server is started with <java> and the launch arguments (for example -Xmx2G -jar server.jar,
or @user_jvm_args.txt @libraries/.../win_args.txt for Forge and NeoForge), the blocks of the test place are built with console commands at
x 128 - 190, z 0 - 31, y -50 - -15 (force-loaded), the bot connects as RtMover (made an operator) and summons the mobs itself (see
place.js), and the server is stopped when the bot is done.
The bot needs mineflayer (and vec3) in <RAYTRACE_BOT_DIR>/node_modules, by default the current directory's.

Prints the bot's result; exits with 1 when it found a problem.
"""
import hashlib
import json
import os
import queue
import subprocess
import sys
import threading
import time
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
BOT_DIR = os.environ.get("RAYTRACE_BOT_DIR", os.getcwd())
# Downloads the server may make trust what Windows trusts, as a proxy or antivirus may sign HTTPS itself.
TRUST = ["-Djavax.net.ssl.trustStoreType=Windows-ROOT"] if os.name == "nt" else []

BUILD = [
    "difficulty peaceful",
    "gamerule doMobSpawning false",
    "forceload add 128 0 191 31",
    # A room, a pen behind where the wall goes (x 139), a platform in it, and a glass ring that keeps the walking cow in view.
    "fill 128 -45 0 159 -15 31 minecraft:stone",
    "fill 129 -30 1 158 -20 30 minecraft:air",
    "fill 144 -30 5 157 -29 26 minecraft:glass",
    "fill 145 -30 6 156 -29 25 minecraft:air",
    "fill 147 -30 20 149 -28 22 minecraft:stone",
    "fill 150 -30 5 157 -29 12 minecraft:glass",
    "fill 151 -30 6 156 -29 11 minecraft:air",
    "fill 129 -30 2 134 -29 8 minecraft:glass",
    "fill 130 -30 3 133 -29 7 minecraft:air",
    # A cave nobody has seen: a tunnel south, a bend east, and a chamber with a polished andesite floor.
    "fill 160 -50 0 190 -26 31 minecraft:stone",
    "fill 164 -40 3 165 -39 14 minecraft:air",
    "fill 166 -40 13 169 -39 14 minecraft:air",
    "fill 170 -40 10 178 -38 17 minecraft:air",
    "fill 170 -41 10 178 -41 17 minecraft:polished_andesite",
]
# --light: a glowstone in the sealed cave, and a whole chunk dug out from the sky down to the bedrock inside stone walls (so no
# water runs in).
SHAFT = [
    "setblock 174 -38 13 minecraft:glowstone",
    "forceload add 192 0 207 15",
    "fill 192 -63 0 207 64 15 minecraft:stone",
    "fill 192 65 0 207 192 15 minecraft:stone",
    "fill 193 -63 1 206 100 14 minecraft:air",
    "fill 193 101 1 206 192 14 minecraft:air",
]
# --view: a whole chunk of natural terrain dug out down to y -58 far from the rest (x 400 - 415, z 400 - 415), after the water
# around it and the lava above y -50 are taken away (so nothing runs for long); the lava deeper down stays as it is.
VIEW = ["forceload add 384 384 431 431"]
for low in range(-64, 160, 32):
    VIEW.append("fill 392 %d 392 423 %d 423 minecraft:air replace minecraft:water" % (low, low + 31))
for low in range(-50, 160, 32):
    VIEW.append("fill 392 %d 392 423 %d 423 minecraft:air replace minecraft:lava" % (low, low + 31))
VIEW += ["fill 400 -58 400 415 69 415 minecraft:air", "fill 400 70 400 415 197 415 minecraft:air"]
LIMIT_SECONDS = 1800

def forget_bot(directory):
    """Removes what the server saved of the bots, so every run starts from the world's spawn and not from where the last one ended
    (a cave the bot has seen would already be real when it joins)."""
    names = []
    for player in (b"OfflinePlayer:RtMover", b"OfflinePlayer:RtTruth"):
        digest = bytearray(hashlib.md5(player).digest())
        digest[6] = (digest[6] & 0x0F) | 0x30
        digest[8] = (digest[8] & 0x3F) | 0x80
        names.append(str(uuid.UUID(bytes=bytes(digest))))
    for root, folders, files in os.walk(directory):
        if os.path.basename(root) == "playerdata":
            for file in files:
                if file.split(".")[0] in names:
                    os.remove(os.path.join(root, file))
        if root.count(os.sep) - directory.count(os.sep) >= 2:
            folders[:] = []



def main(argv):
    join, light, view, end, rounds = False, False, False, False, "24"
    index = 1
    while index < len(argv) and argv[index].startswith("--"):
        if argv[index] == "--join":
            join = True
        elif argv[index] == "--light":
            light = True
        elif argv[index] == "--view":
            view = True
        elif argv[index] == "--end":
            end = True
        elif argv[index] == "--rounds":
            index += 1
            rounds = argv[index]
        else:
            print(__doc__)
            return 2
        index += 1
    if len(argv) - index < 4:
        print(__doc__)
        return 2
    directory, version, port, java = argv[index:index + 4]
    launch = argv[index + 4:]
    script = "join.js" if join else "light.js" if light else "view.js" if view else "end.js" if end else "mobs.js"
    place = BUILD + SHAFT if light else BUILD + VIEW if view else BUILD

    forget_bot(directory)
    process = subprocess.Popen([java] + TRUST + launch + ["nogui"], cwd=directory, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    lines = queue.Queue()

    def pump(stream, prefix):
        for line in stream:
            lines.put(prefix + line.rstrip("\n"))
        lines.put(prefix + "<EOF>")

    threading.Thread(target=pump, args=(process.stdout, ""), daemon=True).start()

    def command(text):
        try:
            process.stdin.write(text + "\n")
            process.stdin.flush()
        except (OSError, ValueError):
            pass

    bot = None
    result = None
    stop_at = None
    deadline = time.time() + LIMIT_SECONDS
    raytrace = []

    def note(line):
        if "Raytrace" in line and ("WARN" in line or "ERROR" in line or "self-checks" in line):
            raytrace.append(line)

    def build():
        """Builds the place; again while the server answers that the force-loaded chunks are not loaded yet (Paper loads them
        after it reports it is done). Returns False when it never could."""
        for _ in range(10):
            for text in place:
                if text == "WAIT":
                    time.sleep(3)
                else:
                    command(text)
            time.sleep(3)
            unloaded = False
            while True:
                try:
                    waiting = lines.get_nowait()
                except queue.Empty:
                    break
                note(waiting)
                unloaded = unloaded or "position is not loaded" in waiting
            if not unloaded:
                return True
        return False

    while True:
        try:
            line = lines.get(timeout=1)
        except queue.Empty:
            line = None
        if line is not None:
            if line == "<EOF>":
                break
            note(line)
            if line.startswith("[bot] "):
                text = line[6:]
                if text.startswith("CMD "):
                    command(text[4:])
                elif text.startswith("RESULT "):
                    result = json.loads(text[7:])
                    stop_at = time.time() + 3
            elif "Done (" in line and bot is None and stop_at is None:
                if not build():
                    result = {"error": "the test place could not be built: its chunks never loaded"}
                    stop_at = time.time()
                    continue
                bot = subprocess.Popen(["node", os.path.join(HERE, script), "127.0.0.1", port, version, rounds], cwd=BOT_DIR,
                                       env=dict(os.environ, NODE_PATH=os.path.join(BOT_DIR, "node_modules")), stdout=subprocess.PIPE,
                                       stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
                threading.Thread(target=pump, args=(bot.stdout, "[bot] "), daemon=True).start()
            elif "RtTruth joined the game" in line:
                command("op RtTruth")
            elif "RtMover joined the game" in line:
                command("op RtMover")
                command("gamemode survival RtMover")
                command("tp RtMover 134.5 -30 15.5 -90 0")
        now = time.time()
        if bot is not None and bot.poll() is not None and result is None and stop_at is None:
            # The bot ended without a result: give its last lines a moment, then stop.
            stop_at = now + 5
        if (stop_at is not None and now >= stop_at) or now > deadline:
            command("stop")
            stop_at = float("inf")
            deadline = now + 120
    try:
        process.wait(timeout=120)
    except subprocess.TimeoutExpired:
        process.kill()
    if bot is not None and bot.poll() is None:
        bot.kill()
    print(json.dumps({"version": version, "script": script, "result": result, "raytrace": raytrace}, indent=1))
    return 0 if result is not None and "error" not in result and not result.get("failures") else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
