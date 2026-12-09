"""Starts real NeoForge dedicated servers with the built mod and reports Raytrace's start-up self-checks for each.

    python tools/servertest.py <workDir> <modJar> <neoforgeVersion> [<neoforgeVersion> ...] [--parallel N] [--keep] [--timeout S]

For every NeoForge version it prepares <workDir>/<version>/ (the NeoForge installer run with --installServer, the mod, eula.txt
and a small server.properties in offline mode), starts the server with the Java that Minecraft version needs, waits for the line
that ends Raytrace's self-checks and stops the server. The result per version is the self-check summary plus every warning or
error Raytrace logged.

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
MAVEN = "https://maven.neoforged.net/releases/net/neoforged/neoforge"
JAVA = {
    17: os.environ.get("JAVA17", "java"),
    21: os.environ.get("JAVA21", "java"),
    25: os.environ.get("JAVA25", "java"),
}
PRINT_LOCK = threading.Lock()


def java_major(neoforge):
    """The Java a NeoForge line needs: 26.x runs on 25, 21.x and 20.5+ on 21, the rest on 17."""
    parts = [int(p) for p in re.findall(r"\d+", neoforge)]
    major, minor = parts[0], parts[1] if len(parts) > 1 else 0
    if major >= 26:
        return 25
    if major == 21 or (major == 20 and minor >= 5):
        return 21
    return 17


def java_for(neoforge):
    return JAVA[java_major(neoforge)]


def fetch(url, target):
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(request, timeout=300) as response, open(target, "wb") as out:
        shutil.copyfileobj(response, out)


def prepare(work, mod_jar, version):
    """Installs the server and drops the mod in. Returns the directory, or raises."""
    directory = os.path.join(work, version)
    if os.path.isdir(directory):
        shutil.rmtree(directory)
    os.makedirs(os.path.join(directory, "mods"))
    installer = os.path.join(directory, "installer.jar")
    fetch(MAVEN + "/" + version + "/neoforge-" + version + "-installer.jar", installer)
    install = subprocess.run([JAVA[21], "-jar", installer, "--installServer"], cwd=directory,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=900)
    if install.returncode != 0:
        raise RuntimeError("installer failed:\n" + install.stdout[-2000:])
    os.remove(installer)
    with open(os.path.join(directory, "eula.txt"), "w") as eula:
        eula.write("eula=true\n")
    with open(os.path.join(directory, "server.properties"), "w") as properties:
        properties.write("online-mode=false\nview-distance=4\nsimulation-distance=4\nmax-players=5\nspawn-protection=0\n")
    with open(os.path.join(directory, "user_jvm_args.txt"), "w") as args:
        args.write("-Xmx2G\n")
    shutil.copy(mod_jar, os.path.join(directory, "mods"))
    return directory


def run(directory, version, timeout):
    """Starts the server, waits for the self-check summary, stops it. Returns the Raytrace lines and any problem."""
    java = java_for(version)
    arguments = os.path.join("libraries", "net", "neoforged", "neoforge", version, "unix_args.txt")
    process = subprocess.Popen([java, "@user_jvm_args.txt", "@" + arguments, "nogui"], cwd=directory,
                               stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    lines, summary, problems = [], None, []
    try:
        for line in process.stdout:
            plain = line.rstrip()
            if "[Raytrace/]" in plain or "Raytrace self-check" in plain:
                lines.append(plain)
                if "self-checks passed" in plain or "self-checks:" in plain:
                    summary = plain
                    process.stdin.write("stop\n")
                    process.stdin.flush()
            if summary is not None and "Stopping server" in plain:
                break
    finally:
        try:
            process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            process.kill()
            problems.append("the server did not stop in time")
    if summary is None:
        problems.append("no self-check summary (the server did not reach it)")
    for line in lines:
        if "self-check failed" in line or "WARN" in line and "Raytrace" in line:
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

    def one(version):
        try:
            directory = prepare(work, mod_jar, version)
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
        for version in versions:
            one(version)
    else:
        threads = []
        for version in versions:
            thread = threading.Thread(target=one, args=(version,))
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
