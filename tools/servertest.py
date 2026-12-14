"""Starts real Paper and Folia servers with the built plugin and reports Raytrace's start-up self-checks for each.

    python tools/servertest.py <workDir> <pluginJar> paper/1.20.4 folia/1.20.4 [--parallel N] [--keep] [--timeout S]

A target is <project>/<minecraft version>, where the project is paper or folia. For every target it downloads the newest build of
that version from PaperMC's fill API into <workDir>/<project>-<version>/, puts the plugin in plugins/, writes eula.txt and a small
server.properties in offline mode, starts the server with the Java that Minecraft version needs, waits for the line that ends
Raytrace's self-checks and stops the server. The result per target is the self-check summary plus every warning or error Raytrace
logged.

Needs JDK 17, 21 and 25; set JAVA17 / JAVA21 / JAVA25 to their java executables if they are not on PATH.
"""
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import urllib.request

USER_AGENT = "raytrace-servertest/1.0"
FILL = "https://fill.papermc.io/v3/projects"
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
    """The Java a Minecraft version needs: 26.x runs on 25, 1.20.5 and newer on 21, the rest on 17."""
    parts = [int(p) for p in re.findall(r"\d+", version)]
    major, minor = parts[0], parts[1] if len(parts) > 1 else 0
    if major >= 26:
        return 25
    if major == 1 and (minor > 20 or (minor == 20 and len(parts) > 2 and parts[2] >= 5)):
        return 21
    return 17


def fetch(url, target):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=300) as response, open(target, "wb") as out:
        shutil.copyfileobj(response, out)


def server_url(project, version):
    request = urllib.request.Request(FILL + "/" + project + "/versions/" + version + "/builds", headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=60) as response:
        builds = json.load(response)
    if not builds:
        raise RuntimeError("no " + project + " build for " + version)
    return builds[0]["downloads"]["server:default"]["url"]


def prepare(work, plugin_jar, project, version, port):
    directory = os.path.join(work, project + "-" + version)
    if os.path.isdir(directory):
        shutil.rmtree(directory)
    os.makedirs(os.path.join(directory, "plugins"))
    fetch(server_url(project, version), os.path.join(directory, "server.jar"))
    with open(os.path.join(directory, "eula.txt"), "w") as eula:
        eula.write("eula=true\n")
    with open(os.path.join(directory, "server.properties"), "w") as properties:
        # A port of its own: servers run in parallel.
        properties.write("online-mode=false\nserver-port=%d\nview-distance=4\nsimulation-distance=4\nmax-players=5\nspawn-protection=0\n" % port)
    shutil.copy(plugin_jar, os.path.join(directory, "plugins"))
    return directory


def run(directory, version, timeout):
    java = JAVA[java_major(version)]
    process = subprocess.Popen([java, "-Xmx2G"] + TRUST + ["-jar", "server.jar", "nogui"], cwd=directory,
                               stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace")
    lines, summary, problems = [], None, []
    watchdog = threading.Timer(START_LIMIT_SECONDS, process.kill)
    watchdog.start()
    try:
        # Read to the end: a server that cannot write its shutdown log to a full pipe never exits.
        for line in process.stdout:
            plain = line.rstrip()
            if "[Raytrace]" in plain:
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


def report(target, lines, summary, problems):
    with PRINT_LOCK:
        print("=== " + target + " (Java " + str(java_major(target.split("/")[1])) + ")")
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
    work, plugin_jar = argv[1], argv[2]
    targets, parallel, keep, timeout = [], 1, False, 120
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
            targets.append(argument)
        index += 1
    if not os.path.isfile(plugin_jar):
        print("no such jar: " + plugin_jar)
        return 2
    os.makedirs(work, exist_ok=True)
    failures = []

    def one(target, port):
        project, version = target.split("/", 1)
        try:
            directory = prepare(work, plugin_jar, project, version, port)
            lines, summary, problems = run(directory, version, timeout)
            report(target, lines, summary, problems)
            if summary is None or problems:
                failures.append(target)
            if not keep:
                shutil.rmtree(directory, ignore_errors=True)
        except Exception as error:  # one broken target must not stop the rest
            with PRINT_LOCK:
                print("=== " + target + "\n  ERROR: " + str(error) + "\n")
            failures.append(target)

    if parallel <= 1:
        for index, target in enumerate(targets):
            one(target, 25600 + index)
    else:
        threads = []
        for index, target in enumerate(targets):
            thread = threading.Thread(target=one, args=(target, 25600 + index))
            thread.start()
            threads.append(thread)
            while len([t for t in threads if t.is_alive()]) >= parallel:
                for running in threads:
                    running.join(timeout=1)
        for thread in threads:
            thread.join()
    print("failed: " + ", ".join(failures) if failures else "all targets passed")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
