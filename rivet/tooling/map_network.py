"""Isolated real-server map regressions; completion markers are mandatory, not exit code alone."""
import argparse
from ci_runtime import build_or_restore
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import urllib.request
import uuid
from module_smoke import configuration

LP_URL = "https://cdn.modrinth.com/data/Vebnzrzj/versions/dKAPoPGd/LuckPerms-NeoForge-5.4.150.jar"
LP_SHA = "26de0e74d87b91acf3b71050ed1880a50ffd1809b3a1309a2e24bee5413193f27a5056e13b69d8f39085e28711244c02bc5fc329be13174abb520008a0ca9682"
REALTIME_PLAYER = "RivetDataTest"
RETENTION_PLAYER = "RivetRetention"
NOTIFICATION_API_PLAYER = "RivetNoticeApi"
SCENARIOS = (
    ("updates", "RIVET_UPDATE_CATALOG_CHECK", "RivetUpdateTest", "RIVET_UPDATE_CATALOG_OK", 180),
    ("chat", "RIVET_CHAT_COMPAT_ADDRESS", "RivetMapTest", "RIVET_CHAT_COMPAT_OK", 180),
    ("realtime", "RIVET_REALTIME_ADDRESS", REALTIME_PLAYER, "RIVET_REALTIME_OK", 240),
    ("skins", "RIVET_OFFLINE_HEAD_ADDRESS", "RivetMapTest", "RIVET_OFFLINE_HEAD_OK", 180),
    ("skin-stall", "RIVET_SKIN_STALL_ADDRESS", "RivetMapTest", "RIVET_SKIN_STALL_OK", 120),
    ("skin-pipeline", "RIVET_SKIN_PIPELINE", "RivetSkinTest", "RIVET_SKIN_PIPELINE_OK", 120),
    ("wardrobe", "RIVET_SKIN_SMOKE_ADDRESS", "RivetSkinTest", "RIVET_SKINS_INTEGRATION_OK", 240),
    ("module", "RIVET_MAP_MODULE_ADDRESS", "RivetMapTest", "RIVET_MAP_MODULE_OK", 240),
    ("integrations", "RIVET_MAP_INTEGRATION_ADDRESS", "RivetMapTest", "RIVET_MAP_INTEGRATION_OK", 180),
    ("notifications", "RIVET_NOTIFICATION_ADDRESS", "RivetMapTest", "RIVET_NOTIFICATIONS_OK", 240),
    ("retention", "RIVET_NOTIFICATION_RETENTION_ADDRESS", RETENTION_PLAYER, "RIVET_RETENTION_OK", 180),
    ("notification-api", "RIVET_NOTIFICATION_API_ADDRESS", NOTIFICATION_API_PLAYER, "RIVET_NOTIFICATION_API_OK", 180),
    ("persistence", "RIVET_MAP_PERSISTENCE", "RivetMapTest", "RIVET_MAP_PERSISTENCE_OK", 180),
    ("terrain", "RIVET_MAP_TERRAIN_ADDRESS", "RivetMapTest", "RIVET_TERRAIN_OK", 300),
    ("cancel", "RIVET_MAP_CANCEL_ADDRESS", "RivetMapTest", "RIVET_MAP_CANCEL_OK", 120),
    ("icons", "RIVET_MOB_ICONS_ADDRESS", "RivetMapTest", "RIVET_MOB_ICONS_OK", 180),
    ("ingress", "RIVET_INGRESS_TEST_ADDRESS", "RivetMapGuest", "RIVET_INGRESS_OK", 180),
    ("publication", "RIVET_MAP_PUBLICATION_ADDRESS", "RivetMapTest", "RIVET_MAP_PUBLICATIONS_OK", 600),
    ("light", "RIVET_MAP_LIGHT_ADDRESS", "RivetMapTest", "RIVET_MAP_LIGHT_OK", 240),
    ("permissions", "RIVET_MAP_PERMISSION_TEST_ADDRESS", "RivetMapGuest", "RIVET_MAP_PERMISSION_OK", 240),
    ("teleport", "RIVET_MAP_TELEPORT_TEST_ADDRESS", "RivetMapTest", "RIVET_MAP_TELEPORT_OK", 240),
    # Deliberately closes this isolated server's pool: always last, including the full suite.
    ("diagnostics", "RIVET_DIAGNOSTICS_ADDRESS", "RivetMapTest", "RIVET_DIAGNOSTICS_OK", 180),
)

# Keep state-dependent sequences together and preserve SCENARIOS order.
SUITES = {
    'data': ('updates', 'chat', 'realtime', 'notifications', 'retention', 'notification-api', 'ingress', 'diagnostics'),
    'appearance': ('skins', 'skin-stall', 'skin-pipeline', 'wardrobe', 'module', 'integrations'),
    'terrain': ('persistence', 'terrain', 'cancel', 'icons', 'publication', 'light', 'permissions', 'teleport'),
}

def verify(path, marker):
    text = Path(path).read_text(errors="replace")
    if marker not in text or re.search(r"RIVET_[A-Z0-9_]*FAILED\b", text):
        lines = text.splitlines()
        failure = next((i for i, line in enumerate(lines) if re.search(r"RIVET_[A-Z0-9_]*FAILED\b", line)), None)
        details = "\n".join(lines[max(0, failure - 3):failure + 28] if failure is not None else lines[-40:])
        raise RuntimeError(f"Native scenario incomplete: {marker}; see {path}\n{details}")

def stop(process, terminate_timeout=20, kill_timeout=10):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=terminate_timeout)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=kill_timeout)

def shutdown_dump(process, log_path):
    """Best effort, only for the local JVM whose shutdown already failed."""
    pid = getattr(process, "pid", None)
    if not isinstance(pid, int) or pid <= 0 or process.poll() is not None:
        return
    home = os.environ.get("JAVA_HOME")
    command = str(Path(home) / "bin" / "jcmd") if home else "jcmd"
    try:
        with Path(log_path).with_suffix(".threads.log").open("wb") as output:
            subprocess.run([command, str(pid), "Thread.print"], stdout=output,
                           stderr=subprocess.STDOUT, timeout=3, check=False)
    except (OSError, subprocess.TimeoutExpired):
        pass  # Preserve the original timeout and always clean up the child.


def stop_after_logout(process, log_path):
    """Keep the main thread ticking for LuckPerms' buffered command-tree updates."""
    if process.poll() is None:
        time.sleep(1.5)
    stop_server(process, log_path)


def stop_server(process, log_path, timeout=35):
    """A killed fixture is a failed check, even after every client marker passed."""
    try:
        if process.poll() is None:
            process.stdin.write("stop\n")
            process.stdin.flush()
        code = process.wait(timeout=timeout)
        if code != 0:
            raise RuntimeError(f"Test server shutdown exited with {code}; see {log_path}")
        text = Path(log_path).read_text(errors="replace")
        if re.search(r"RIVET_[A-Z0-9_]*FAILED\b|Exception in thread|NoClassDefFoundError", text):
            raise RuntimeError(f"Test server failed during execution or shutdown; see {log_path}")
    except subprocess.TimeoutExpired as failure:
        shutdown_dump(process, log_path)
        raise RuntimeError(f"Test server did not stop within {timeout} seconds; see {log_path}") from failure
    except (BrokenPipeError, OSError) as failure:
        raise RuntimeError(f"Cannot request test server shutdown; see {log_path}") from failure
    finally:
        # Cleanup waits up to 10 seconds after shutdown and optional diagnostics.
        stop(process, terminate_timeout=5, kill_timeout=5)
        if process.stdin is not None:
            process.stdin.close()

def download_lp(path):
    if path.exists() and hashlib.sha512(path.read_bytes()).hexdigest() == LP_SHA:
        return
    for attempt in range(4):
        try:
            with urllib.request.urlopen(LP_URL, timeout=45) as response:
                data = response.read(4 * 1024 * 1024 + 1)
            if hashlib.sha512(data).hexdigest() != LP_SHA:
                raise ValueError("LuckPerms fixture checksum mismatch")
            path.write_bytes(data)
            return
        except (OSError, TimeoutError):
            if attempt == 3:
                raise
            time.sleep(2 ** attempt)

def notification_api_configuration(path, port):
    if not 1 <= port <= 65535:
        raise ValueError("Notification API fixture port must be between 1 and 65535")
    lines = path.read_text().splitlines()
    section, changed = "", set()
    values = {"enabled": "true", "bind": '"127.0.0.1"', "port": str(port)}
    for index, line in enumerate(lines):
        if line.startswith("["):
            section = line[1:-1]
        elif section == "api.http" and "=" in line and not line.lstrip().startswith("#"):
            key = line.split("=", 1)[0].strip()
            if key in values:
                lines[index] = key + " = " + values[key]
                changed.add(key)
    if changed != values.keys():
        raise ValueError("Notification API fixture configuration is incomplete")
    path.write_text("\n".join(lines) + "\n")

def prepare_client_window(client):
    # The NeoForge splash races the module loader when reading fonts/shaders.
    # Only new Actions fixtures skip this pre-game window. Retain the renderer.
    fml = client / "config/fml.toml"
    if os.getenv("GITHUB_ACTIONS") == "true" and not fml.exists():
        fml.parent.mkdir(exist_ok=True)
        with fml.open("x", encoding="utf-8") as config:
            config.write("earlyWindowControl = false\n")

def prepare(root, work, db_port, db_name, game_port):
    server, client = work / "server", work / "client"
    for game in (server, client):
        (game / "config").mkdir(parents=True, exist_ok=True)
    prepare_client_window(client)
    (server / "mods").mkdir(exist_ok=True)
    template = (root / "rivet/core/src/main/resources/rivet-server.toml").read_text()
    config = configuration(template, "default", db_port).replace('database = "rivet_test"', 'database = ' + json.dumps(db_name))
    (server / "config/rivet-server.toml").write_text(config)
    (server / "eula.txt").write_text("eula=true\n")
    (server / "server.properties").write_text(f"server-ip=127.0.0.1\nserver-port={game_port}\nonline-mode=false\ngamemode=creative\nlevel-seed=424242\nview-distance=3\nsimulation-distance=3\nspawn-protection=0\n")
    operators = []
    for player in ("RivetMapTest", REALTIME_PLAYER, RETENTION_PLAYER, NOTIFICATION_API_PLAYER):
        identity = uuid.UUID(bytes=hashlib.md5(("OfflinePlayer:" + player).encode()).digest(), version=3)
        operators.append(dict(uuid=str(identity), name=player, level=4, bypassesPlayerLimit=True))
    (server / "ops.json").write_text(json.dumps(operators))
    (client / "options.txt").write_text("onboardAccessibility:false\nlang:ru_ru\nguiScale:2\npauseOnLostFocus:false\n")
    base = str(work / "build").replace("\\", "\\\\").replace("'", "\\'")
    init = work / "runs.init.gradle"
    init.write_text("allprojects { layout.buildDirectory = file('" + base + "' + '/' + project.name) }\n" + """
gradle.projectsEvaluated {
 def mod = gradle.rootProject.project(':mod')
 mod.neoForge.runs.configureEach { run ->
  ['org.java-websocket:Java-WebSocket:1.6.0','org.apache.httpcomponents.client5:httpclient5:5.6.4','org.apache.httpcomponents.core5:httpcore5:5.4.3','org.apache.httpcomponents.core5:httpcore5-h2:5.4.3','com.zaxxer:HikariCP:6.3.3','org.postgresql:postgresql:42.7.14','org.bouncycastle:bcprov-jdk18on:1.85','org.bouncycastle:bcutil-jdk18on:1.85','org.bouncycastle:bcpkix-jdk18on:1.85'].each { dep -> mod.dependencies.add(run.additionalRuntimeClasspathConfiguration.name,dep) }
 }
}
""")
    return init

def command(work, java, side):
    dev = work / "build/mod/moddev"
    paths = (dev / (side + "LegacyClasspath.txt")).read_text().splitlines()
    paths += [str(dev / "artifacts/neoforge-21.1.250.jar")]
    cp = work / (side + "-classpath.args")
    cp.write_text('-cp\n"' + os.pathsep.join(paths).replace('\\', '\\\\').replace('"', '\\"') + '"\n')
    return [java, "@" + str(cp), "@" + str(dev / (side + "RunVmArgs.txt")), "@" + str(dev / (side + "RunProgramArgs.txt"))]

def main():
    if any(not re.fullmatch(r"[A-Za-z0-9_]{1,16}", scenario[2]) for scenario in SCENARIOS):
        raise ValueError("Scenario player name must be valid for Minecraft (1–16 characters)")
    parser = argparse.ArgumentParser()
    parser.add_argument("work", type=Path)
    parser.add_argument("--database-port", type=int, default=5432)
    parser.add_argument("--database", default="rivet_test")
    parser.add_argument("--game-port", type=int, default=25579)
    parser.add_argument("--notification-api-port", type=int, default=24466)
    parser.add_argument("--scenario", choices=[s[0] for s in SCENARIOS], action="append")
    parser.add_argument("--suite", choices=SUITES)
    parser.add_argument("--auth", action="store_true", help="Exercise scenarios with Rivet Auth base")
    parser.add_argument("--ingress-cycles", type=int, default=1)
    args = parser.parse_args()
    if args.suite:
        if args.scenario:
            parser.error("Choose --suite or --scenario, not both")
        args.scenario = list(SUITES[args.suite])
    if not 1 <= args.ingress_cycles <= 50:
        parser.error("--ingress-cycles must be between 1 and 50")
    root = Path(__file__).resolve().parents[2]
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=True)
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    if args.auth:
        config = work / "server/config/rivet-server.toml"
        config.write_text(re.sub(r'^mode = "false"$', 'mode = "base"', config.read_text(), flags=re.M))
    if not args.scenario or "notification-api" in args.scenario:
        if args.notification_api_port in (args.game_port, args.database_port):
            parser.error("Notification API fixture needs a separate port")
        notification_api_configuration(work / "server/config/rivet-server.toml", args.notification_api_port)
    build_or_restore(root, work, init)
    download_lp(work / "server/mods/LuckPerms-NeoForge-5.4.150.jar")
    env = os.environ.copy()
    env["RIVET_REALTIME_FIXTURE"] = "true" if not args.scenario or "realtime" in args.scenario else "false"
    env["RIVET_OFFLINE_HEAD_FIXTURE"] = "true" if not args.scenario or "skins" in args.scenario else "false"
    env["RIVET_SKIN_STALL_FIXTURE"] = "true" if not args.scenario or "skin-stall" in args.scenario else "false"
    env["RIVET_NOTIFICATION_FIXTURE"] = "true" if not args.scenario or "notifications" in args.scenario else "false"
    env["RIVET_NOTIFICATION_RETENTION_FIXTURE"] = "true" if not args.scenario or "retention" in args.scenario else "false"
    env["RIVET_NOTIFICATION_API_FIXTURE"] = "true" if not args.scenario or "notification-api" in args.scenario else "false"
    env["RIVET_DIAGNOSTICS_FIXTURE"] = "true" if not args.scenario or "diagnostics" in args.scenario else "false"
    env["MOD_CLASSES"] = os.pathsep.join("rivet%%" + str(work / "build" / part) for part in ("mod/classes/java/main", "mod/resources/main", "mod/classes/java/uiHarness", "core/classes/java/main", "core/resources/main", "api/classes/java/main"))
    java = str(Path(env["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in env else "java"
    address = "127.0.0.1:" + str(args.game_port)
    with (work / "server.log").open("w") as log:
        server = subprocess.Popen(command(work, java, "server"), cwd=work / "server", env=dict(env, RIVET_MAP_PERMISSION_FIXTURE="true", RIVET_MAP_INTEGRATION_FIXTURE="true" if not args.scenario or "integrations" in args.scenario else "false"), stdin=subprocess.PIPE, text=True, stdout=log, stderr=subprocess.STDOUT)
        try:
            deadline = time.monotonic() + 120
            while "Done (" not in (work / "server.log").read_text(errors="replace"):
                if server.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Test server did not start; see server.log")
                time.sleep(1)
            for name, variable, player, marker, limit in SCENARIOS:
                if args.scenario and name not in args.scenario:
                    continue
                print("Running " + name, flush=True)
                client_env = dict(env, RIVET_MAP_NETWORK_SMOKE="true", RIVET_UI_SCREENSHOTS="false")
                client_env[variable] = address
                if name == "wardrobe":
                    client_env["RIVET_SKIN_SMOKE"] = str(work / "skin-captures")
                if name == "cancel":
                    client_env["RIVET_MAP_CANCEL_OUTPUT"] = str(work / "map-memory.json")
                if name == "ingress":
                    client_env["RIVET_INGRESS_CYCLES"] = str(args.ingress_cycles)
                    limit += 15 * (args.ingress_cycles - 1)
                with (work / (name + ".log")).open("w") as output:
                    client = subprocess.Popen(command(work, java, "client") + ["--username", player, "--width", "1280", "--height", "1024"], cwd=work / "client", env=client_env, stdout=output, stderr=subprocess.STDOUT)
                    try:
                        if client.wait(timeout=limit) != 0:
                            verify(work / (name + ".log"), marker)
                            raise RuntimeError("Client failed: " + name)
                    finally:
                        stop(client)
                verify(work / (name + ".log"), marker)
            if not args.scenario or "permissions" in args.scenario:
                verify(work / "server.log", "RIVET_MAP_PERMISSION_SERVER_OK revoke")
            if not args.scenario or "retention" in args.scenario:
                verify(work / "server.log", "RIVET_RETENTION_SERVER_OK")
                verify(work / "server.log", "RIVET_RETENTION_GROUP_NOTICE_OK")
            if not args.scenario or "notification-api" in args.scenario:
                verify(work / "server.log", "RIVET_NOTIFICATION_API_SERVER_OK")
                verify(work / "server.log", "RIVET_NOTIFICATION_API_EXPIRY_OK")
        finally:
            original = sys.exception()
            try:
                stop_after_logout(server, work / "server.log")
            except Exception as failure:
                if original is None:
                    raise
                original.add_note(str(failure))
    print("RIVET_MAP_NETWORK_OK", flush=True)

if __name__ == "__main__":
    main()
