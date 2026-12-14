"""Starts real Forge dedicated servers with the built mod and reports Raytrace's start-up self-checks for each.

    python tools/servertest.py <workDir> <modJar> <version> [<version> ...] [--parallel N] [--keep] [--timeout S]

A version is a Forge one: 1.20.6-50.2.15. For every version it prepares <workDir>/<version>/ (the Forge installer run with
--installServer, the mod, eula.txt and a small server.properties in offline mode), starts the server with the Java that Minecraft
version needs, waits for the line that ends Raytrace's self-checks and stops the server. The result per version is the self-check
summary plus every warning or error Raytrace logged.

Needs JDK 17, 21 and 25; set JAVA17 / JAVA21 / JAVA25 to their java executables if they are not on PATH.
"""
import os
import re
import shutil
import subprocess
import sys
import threading
import urllib.request

USER_AGENT = "raytrace-servertest/1.0"
FORGE = "https://maven.minecraftforge.net/net/minecraftforge/forge"
JAVA = {
    17: os.environ.get("JAVA17", "java"),
    21: os.environ.get("JAVA21", "java"),
    25: os.environ.get("JAVA25", "java"),
}
PRINT_LOCK = threading.Lock()
# A server that has not reached the self-check summary after this long is killed, so one hung server cannot hang the run.
START_LIMIT_SECONDS = 900
# Downloads (the game, its libraries) trust what Windows trusts, as a proxy or antivirus may sign HTTPS itself.
TRUST = ["-Djavax.net.ssl.trustStoreType=Windows-ROOT"] if os.name == "nt" else []


def java_major(version):
    """The Java a Forge line needs: 26.x runs on 25, 1.20.5 and newer on 21, 1.18.2 - 1.20.4 on 17."""
    minecraft = version.split("-")[0]
    parts = [int(p) for p in re.findall(r"\d+", minecraft)]
    if parts[0] >= 26:
        return 25
    if parts[0] == 1 and (parts[1] > 20 or (parts[1] == 20 and len(parts) > 2 and parts[2] >= 5)):
        return 21
    return 17


def fetch(url, target):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=300) as response, open(target, "wb") as out:
        shutil.copyfileobj(response, out)


def prepare(work, mod_jar, version, port):
    """Installs the server and drops the mod in. Returns the directory, or raises."""
    directory = os.path.join(work, version)
    if os.path.isdir(directory):
        shutil.rmtree(directory)
    os.makedirs(os.path.join(directory, "mods"))
    installer = os.path.join(directory, "installer.jar")
    fetch(FORGE + "/" + version + "/forge-" + version + "-installer.jar", installer)
    install = subprocess.run([JAVA[21]] + TRUST + ["-jar", installer, "--installServer"], cwd=directory,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace", timeout=900)
    if install.returncode != 0:
        raise RuntimeError("installer failed:\n" + install.stdout[-2000:])
    os.remove(installer)
    with open(os.path.join(directory, "eula.txt"), "w") as eula:
        eula.write("eula=true\n")
    with open(os.path.join(directory, "server.properties"), "w") as properties:
        # A port of its own: servers run in parallel.
        properties.write("online-mode=false\nserver-port=%d\nview-distance=4\nsimulation-distance=4\nmax-players=5\nspawn-protection=0\n" % port)
    with open(os.path.join(directory, "user_jvm_args.txt"), "w") as args:
        args.write("-Xmx2G\n")
    shutil.copy(mod_jar, os.path.join(directory, "mods"))
    return directory


def run(directory, version, timeout):
    """Starts the server, waits for the self-check summary, stops it. Returns the Raytrace lines and any problem."""
    java = JAVA[java_major(version)]
    # The installer writes both; the unix one separates its module path with ':', which Java on Windows does not read.
    arguments = os.path.join("libraries", "net", "minecraftforge", "forge", version, "win_args.txt" if os.name == "nt" else "unix_args.txt")
    process = subprocess.Popen([java] + TRUST + ["@user_jvm_args.txt", "@" + arguments, "nogui"], cwd=directory,
                               stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    lines, summary, problems = [], None, []
    watchdog = threading.Timer(START_LIMIT_SECONDS, process.kill)
    watchdog.start()
    try:
        # Read to the end: a server that cannot write its shutdown log to a full pipe never exits.
        for line in process.stdout:
            plain = line.rstrip()
            if "[Raytrace/]" in plain or "Raytrace self-check" in plain:
                lines.append(plain)
                if "self-checks passed" in plain or "self-checks:" in plain:
                    summary = plain
                    process.stdin.write("stop\n")
                    process.stdin.flush()
    finally:
        watchdog.cancel()
        try:
            process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            process.kill()
            problems.append("the server did not stop in time")
    if summary is None:
        problems.append("no self-check summary (the server did not reach it)")
    for line in lines:
        if "self-check failed" in line:
            problems.append(line)
    return lines, summary, problems


def report(version, lines, summary, problems):
    with PRINT_LOCK:
        print("=== " + version + " (Java " + str(java_major(version)) + ")")
        for line in lines:
            print("  " + line)
        if summary is None:
            print("  FAILED")
        for problem in problems:
            print("  ! " + problem)
        print()


def main(argv):
    if len(argv) < 4:
        print(__doc__)
        return 2
    work, mod_jar = argv[1], argv[2]
    versions, parallel, keep, timeout = [], 1, False, 120
    index = 3
    while index < len(argv):
        argument = argv[index]
        if argument == "--parallel":
            index += 1
            parallel = int(argv[index])
        elif argument == "--keep":
            keep = True
        elif argument == "--timeout":
            index += 1
            timeout = int(argv[index])
        else:
            versions.append(argument)
        index += 1
    if not os.path.isfile(mod_jar):
        print("no such jar: " + mod_jar)
        return 2
    os.makedirs(work, exist_ok=True)
    failures = []

    def one(version, port):
        try:
            directory = prepare(work, mod_jar, version, port)
            lines, summary, problems = run(directory, version, timeout)
            report(version, lines, summary, problems)
            if summary is None or problems:
                failures.append(version)
            if not keep:
                shutil.rmtree(directory, ignore_errors=True)
        except Exception as error:  # one broken version must not stop the rest
            with PRINT_LOCK:
                print("=== " + version + "\n  ERROR: " + str(error) + "\n")
            failures.append(version)

    if parallel <= 1:
        for index, version in enumerate(versions):
            one(version, 25600 + index)
    else:
        threads = []
        for index, version in enumerate(versions):
            thread = threading.Thread(target=one, args=(version, 25600 + index))
            thread.start()
            threads.append(thread)
            while len([t for t in threads if t.is_alive()]) >= parallel:
                for running in threads:
                    running.join(timeout=1)
        for thread in threads:
            thread.join()
    print("failed: " + ", ".join(failures) if failures else "all versions passed")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
