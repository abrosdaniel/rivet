"""Fresh Studio fixture on loopback. Supply a separate empty rivet_studio_* database."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import time
import uuid
import struct
import zlib
import math
import wave

from ci_runtime import build_or_restore
from map_network import command, download_lp, prepare, prepare_client_window, stop, stop_after_logout, stop_server, verify


def wait(process, log, marker):
    until = time.monotonic() + 150
    while time.monotonic() < until:
        data = log.read_text(errors="replace")
        if marker in data:
            return
        if process.poll() is not None or "RIVET_STUDIO_FAILED" in data or "Failed to start the minecraft server" in data:
            break
        time.sleep(.5)
    raise RuntimeError(f"Missing {marker} in {log}")


def test_signal():
    """Deterministic RGB test chart, deliberately larger than one transfer part."""
    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    width, height = 480, 1080
    colors = ((225, 228, 223), (255, 202, 71), (56, 206, 214), (64, 158, 105),
              (200, 80, 146), (213, 70, 68), (48, 71, 135), (24, 28, 38))
    rows = bytearray()
    import random
    noise = random.Random(42)
    for y in range(height):
        rows.append(0)
        if y >= 270:
            rows.extend(noise.randbytes(width * 3))
            continue
        for x in range(width):
            if y < 180:
                rows.extend(colors[x // 60])
            elif y < 220:
                rows.extend((30, 34, 41))
            else:
                rows.extend((x // 2, y - 100, 255 - x // 2))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(rows))) + chunk(b"IEND", b""))


def stage(work, env, mode):
    path = work / (mode + "-server.log")
    java = str(Path(env["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in env else "java"
    clients = []

    def launch(role):
        guest = role in ("filmviewer", "flyactor", "flyviewer", "guest", "spectator", "operator", "viewer", "performer", "observer", "watcher", "listener")
        profile = work / (role if guest else "client")
        if role == "listener" and mode in ("packages", "late"):
            profile = work / (mode + "-listener")
        if guest:
            profile.mkdir()
            prepare_client_window(profile)
            shutil.copy(work / "client/options.txt", profile / "options.txt")
        log = work / (role + ".log")
        args = command(work, java, "client") + [
            "--username", "StudioActor" if role == "flyactor" else "StudioGuest" if guest else "StudioAuthor", "--width", "960" if role == "palette" and env.get("RIVET_TEST_NARROW") else "1280",
            "--height", "720" if role == "palette" and env.get("RIVET_TEST_NARROW") else "1024"]
        if role == "showroom":
            env["RIVET_STUDIO_PILOT"] = str(Path(__file__).resolve().parents[2] / "ai/studio/night-sky-v2.rivetstudio")
        if role == "montage":
            env["RIVET_TEST_PROJECTS"] = str(Path(__file__).resolve().parents[2] / "ai/studio")
        if role in ("pilot", "arena"):
            name = "last-sunset" if role == "pilot" else "arena"
            env["RIVET_STUDIO_PILOT"] = str(Path(__file__).resolve().parents[2] / f"ai/studio/{name}.rivetstudio")
        with log.open("w") as output:
            client = subprocess.Popen(args, cwd=profile, env=dict(env, RIVET_STUDIO_TEST=role),
                                      stdout=output, stderr=subprocess.STDOUT)
        clients.append((client, log, role))
        if guest:
            wait(client, log, "STUDIO_GUEST_READY")

    with path.open("w") as output:
        server = subprocess.Popen(command(work, java, "server"), cwd=work / "server", env=dict(env, RIVET_STUDIO_STAGE=mode),
                                  stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT, text=True)
    try:
        wait(server, path, "Done (")
        if mode == "audienceLoad":
            wait(server, path, "STUDIO_LOAD_OK")
            for line in path.read_text(errors="replace").splitlines():
                if "STUDIO_LOAD" in line:
                    print(line)
            return
        actor = uuid.UUID(bytes=hashlib.md5(b"OfflinePlayer:StudioAuthor").digest(), version=3)
        for node in ("access", "create", "edit", "preview", "direct", "cameras", "assets"):
            server.stdin.write(f"lp user {actor} permission set rivet.studio.{node} true\n")
            server.stdin.flush()
            time.sleep(.4)
        if mode == "film":
            launch("filmviewer")
            server.stdin.write("time set 13450\nweather clear\nforceload add -4 -2 5 3\ngamemode creative StudioGuest\ntp StudioGuest 2.5 180 0.5 5 -16\n")
            server.stdin.flush()
        if mode == "flyby":
            launch("flyactor")
            server.stdin.write("gamemode creative StudioActor\ntp StudioActor 397 120 8\n")
            server.stdin.flush()
            launch("flyviewer")
            server.stdin.write("fill 394 119 6 409 119 10 stone\ntp StudioActor 397 120 8\n"
                               "summon pig 398 120 8 {Tags:[StudioPig],NoAI:1b,PersistenceRequired:1b}\n")
            server.stdin.flush()
        if mode == "library":
            media = work / "server/rivet/studio/media"
            media.mkdir(exist_ok=True, parents=True)
            (media / "OverlayCheck.png").write_bytes(test_signal())
            materials = work / "server/rivet/studio/materials"
            materials.mkdir(exist_ok=True, parents=True)
            (materials / "OverlayPulse.json").write_text(
                '{"name":"OverlayPulse","layers":[{"kind":"EFFECT","duration":4000,"effect":{"type":"PULSE","size":50}}]}')
        if mode == "space":
            settings = work / "client/rivet/accessibility.json"
            settings.parent.mkdir(exist_ok=True, parents=True)
            settings.write_text('{"contrast":true}')
            media = work / "server/rivet/studio/media"
            media.mkdir(exist_ok=True, parents=True)
            shutil.copy(Path(__file__).resolve().parents[1] / "core/src/test/resources/Crystal.glb", media)
        if mode == "sequence":
            env["RIVET_TEST_MONTAGE"] = "Edit-" + uuid.uuid4().hex[:8]
            directory = work / "server/rivet/studio/materials"
            directory.mkdir(exist_ok=True, parents=True)
            shutil.copy(Path(__file__).resolve().parent / "tests/fixtures/Prism.json", directory)
            upload = work / ("Test" + uuid.uuid4().hex[:8] + ".json")
            shutil.copy(directory / "Prism.json", upload)
            env["RIVET_TEST_MATERIAL"] = str(upload)
            server.stdin.write(f"lp user {actor} permission set rivet.studio.execute true\nlp user {actor} permission set rivet.studio.console true\n")
            server.stdin.flush()
            launch("watcher")
        env.pop("RIVET_TEST_PACKAGE", None)
        if mode == "late":
            env["RIVET_TEST_FX_NAME"] = "Eclipse-" + uuid.uuid4().hex[:8]
        if mode in ("packages", "late"):
            env["RIVET_TEST_PACKAGE"] = "late" if mode == "late" else "eclipse"
            directory = work / "server/rivet/studio/materials/eclipse"
            shutil.copytree(Path(__file__).resolve().parents[2] / "docs/server/examples/eclipse", directory, dirs_exist_ok=True)
            if mode == "packages":
                import json
                cue = {"kind": "COMMAND", "start": 4600, "duration": 200, "command": {"line": "scoreboard players add @a studio_auto 1"}}
                missing = dict(cue, start=4300, command={"line": "give @a[tag=missing_fixture] minecraft:apple"})
                weather = dict(cue, start=4450, command={"line": "weather rain"})
                fixture = dict(cue, start=4770, command={"line": "fixture:check"})
                server.stdin.write("weather clear\n")
                (directory.parent / "StudioClock.json").write_text(json.dumps({"name": "Clock", "layers": [missing, weather, cue, fixture]}))
                server.stdin.write(f"lp user {actor} permission set rivet.studio.execute true\nlp user {actor} permission set rivet.studio.console true\n")
                server.stdin.flush()
                launch("listener")
                server.stdin.write("scoreboard objectives add studio_auto dummy\nscoreboard players set StudioGuest studio_auto 0\nscoreboard players set StudioAuthor studio_auto 0\n")
                server.stdin.flush()
        if mode == "starters":
            launch("listener")
        if mode == "play":
            launch("guest")
        if mode == "actor":
            server.stdin.write(f"lp user {actor} permission set rivet.studio.execute true\nlp user {actor} permission set rivet.studio.console true\n")
            server.stdin.flush()
            launch("performer")
        if mode == "worldfx":
            launch("observer")
        if mode == "cast":
            launch("spectator")
        if mode == "handoff":
            operator = uuid.UUID(bytes=hashlib.md5(b"OfflinePlayer:StudioGuest").digest(), version=3)
            for node in ("access", "direct", "cameras"):
                server.stdin.write(f"lp user {operator} permission set rivet.studio.{node} true\n")
                server.stdin.flush()
                time.sleep(.4)
            launch("operator")
        if mode in ("media", "soundedit"):
            signal = work / "server/rivet/studio/media/signal.png"
            signal.parent.mkdir(parents=True, exist_ok=True)
            if mode == "media":
                with signal.open("xb") as output:
                    output.write(test_signal())
            sound = "pulse.wav" if mode == "media" else "Mix" + uuid.uuid4().hex[:8] + ".wav"
            env["RIVET_TEST_SOUND"] = sound
            with wave.open(str(signal.with_name(sound)), "wb") as audio:
                audio.setparams((1, 2, 16000, 0, "NONE", "not compressed"))
                audio.writeframes(b"".join(struct.pack("<h", round(480 * math.sin(i * 2 * math.pi * 330 / 16000)
                                       * (1 - i / 8000) ** 2)) for i in range(8000)))
            if mode == "media":
                launch("viewer")
        if mode == "desk":
            server.stdin.write("time set 12500\nweather clear\n")
            server.stdin.flush()
        templates = work / "client/rivet/studio/templates"
        previous = set(templates.glob("*.rivetstudio"))
        launch(mode)
        if mode == "film":
            wait(clients[-1][0], clients[-1][1], "STUDIO_STEP film 1")
            server.stdin.write("fill -4 179 -2 5 179 3 stone\ngamemode creative StudioAuthor\ntp StudioAuthor 0.5 180 0.5 0 -16\ntp StudioGuest 2.5 180 0.5 5 -16\nforceload remove -4 -2 5 3\n")
            server.stdin.flush()
        if mode == "flyby":
            for client, log, role in clients:
                if role != "flyactor":
                    wait(client, log, "STUDIO_ACTORS_PAIRED")
            server.stdin.write("setblock 398 119 8 gold_block\ntp StudioActor 405 120 8 90 0\ntp @e[tag=StudioPig] 406 120 8\n"
                               "item replace entity StudioActor weapon.mainhand with golden_axe\n")
            server.stdin.flush()
        if mode in ("packages", "late"):
            wait(clients[-1][0], clients[-1][1], "STUDIO_SHOW")
            server.stdin.write("time set 13450\nweather clear\ngamemode creative StudioAuthor\ngamemode creative StudioGuest\nfill -4 179 -2 5 179 3 stone\ntp StudioAuthor 0.5 180 0.5 0 -16\ntp StudioGuest 2.5 180 0.5 5 -16\n")
            server.stdin.flush()
            if mode == "late":
                wait(clients[-1][0], clients[-1][1], "STUDIO_IN_PROGRESS")
                launch("listener")
        if mode == "showroom":
            wait(clients[-1][0], clients[-1][1], "STUDIO_SHOW")
            server.stdin.write("time set 13450\nweather clear\ngamemode creative StudioAuthor\ntp StudioAuthor 0.5 180 0.5 0 -16\n")
            server.stdin.flush()
        if mode == "sequence":
            wait(clients[-1][0], clients[-1][1], "STUDIO_SHOW")
            server.stdin.write("scoreboard objectives add studio_test dummy\nscoreboard players set StudioGuest studio_test 0\n")
            server.stdin.write("time set 12950\nweather clear\ngamemode creative StudioAuthor\ngamemode creative StudioGuest\n"
                               "tp StudioAuthor 0.5 180 0.5 0 -16\ntp StudioGuest 2.5 180 0.5 5 -16\n")
            server.stdin.flush()
        if mode == "arena":
            wait(clients[-1][0], clients[-1][1], "STUDIO_ARENA")
            server.stdin.write("tp StudioAuthor 0.5 180 0.5 6 -14\n")
            server.stdin.flush()
        if mode == "worldfx":
            wait(clients[-1][0], clients[-1][1], "STUDIO_WORLD")
            server.stdin.write("time set 12400\nweather clear\nfill -10 179 -3 10 179 3 stone\n")
            server.stdin.write("tp StudioGuest 5.5 180 0.5 0 -12\ntp StudioAuthor 0.5 180 0.5 0 -14\n")
            server.stdin.flush()
            observer, log, _ = clients[0]
            wait(observer, log, "STUDIO_WALL")
            server.stdin.write("fill 0 180 7 5 188 7 bricks keep\n")
            server.stdin.flush()
            wait(observer, log, "STUDIO_CLEAR_WALL")
            server.stdin.write("fill 0 180 7 5 188 7 air replace bricks\n")
            server.stdin.flush()
        if mode == "actor":
            wait(clients[-1][0], clients[-1][1], "STUDIO_PADS")
            server.stdin.write("fill -10 179 -2 10 179 2 stone\ngamemode adventure StudioAuthor\ngamemode adventure StudioGuest\n")
            server.stdin.flush()
            time.sleep(.8)
            server.stdin.write("tp StudioGuest 8.5 180 0.5\ntp StudioAuthor 0.5 180 0.5\n")
            server.stdin.flush()
            wait(clients[-1][0], clients[-1][1], "STUDIO_LEAVE_PAD")
            server.stdin.write("tp StudioAuthor -7.5 180 0.5\n")
            server.stdin.flush()
        if mode == "media":
            wait(clients[-1][0], clients[-1][1], "STUDIO_REMOVE_MEDIA")
            signal.rename(work / "signal-held.png")
        if mode == "play":
            wait(clients[-1][0], clients[-1][1], "STUDIO_REVOKE_NOW")
            server.stdin.write(f"lp user {actor} permission unset rivet.studio.preview\n")
            server.stdin.flush()
        if mode == "packages":
            listener, guest_log, _ = clients[0]
            wait(listener, guest_log, "STUDIO_CACHE_HIT")
            server.stdin.write("fill -4 179 32 5 179 37 stone\ntp StudioGuest 0.5 180 35.5 180 -16\n")
            server.stdin.flush()
            wait(listener, guest_log, "RIVET_STUDIO_FACING_OK")
        for client, log, role in reversed(clients):
            marker = "RIVET_STUDIO_OK " + role
            wait(client, log, marker)
            if client.wait(timeout=20):
                raise RuntimeError(f"Client exited abnormally, see {log}")
            verify(log, marker)
        if mode == "film":
            pauses = [next(line for line in log.read_text().splitlines() if line.startswith("STUDIO_MOVIE_PAUSE ")) for _, log, _ in clients]
            if pauses[0] != pauses[1] or pauses[0].endswith(" -1"):
                raise RuntimeError(f"Different paused movie frames {pauses}")
        if mode == "packages":
            server.stdin.write("execute if score StudioGuest studio_auto matches 1 if score StudioAuthor studio_auto matches 0 run say STUDIO_OFFLINE_OK\n")
            server.stdin.flush()
            wait(server, path, "[Server] STUDIO_OFFLINE_OK")
            if path.read_text().count("RIVET_OFFLINE_CONSOLE_OK") != 1:
                raise AssertionError("Expected one server command after director disconnected and rain started")
        if mode == "sequence":
            server.stdin.write("execute if score StudioGuest studio_test matches 1 run say STUDIO_ACTION_OK\n")
            server.stdin.flush()
            wait(server, path, "[Server] STUDIO_ACTION_OK")
        if mode == "library":
            if "RIVET_PRIVATE_RECOVERY_OK" not in (work / "library.log").read_text(errors="replace"):
                raise RuntimeError("Private recovery draft was not verified")
            if set(templates.glob("*.rivetstudio")) != previous:
                raise RuntimeError("Recovery draft leaked into public templates")
            if any((work / "client/rivet/studio/drafts").rglob("*.json")):
                raise RuntimeError("Discarded draft still present")
        if mode == "montage":
            import json
            new = set(templates.glob("*.rivetstudio")) - previous
            source = Path(env["RIVET_TEST_PROJECTS"]) / "last-sunset-v2.rivetstudio"
            if len(new) != 1 or json.loads(new.pop().read_text()) != json.loads(source.read_text()):
                raise RuntimeError("Timeline export changed the template")
        if mode == "arena":
            import json
            new = set(templates.glob("*.rivetstudio")) - previous
            source = Path(env["RIVET_STUDIO_PILOT"])
            if len(new) != 1 or json.loads(new.pop().read_text()) != json.loads(source.read_text()):
                raise RuntimeError("Arena export changed the template")
    finally:
        for client, _, _ in clients:
            stop(client)
        if clients:
            stop_after_logout(server, path)
        else:
            stop_server(server, path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("work", type=Path)
    parser.add_argument("--database-port", required=True, type=int)
    parser.add_argument("--database", required=True)
    parser.add_argument("--game-port", required=True, type=int)
    suites = parser.add_mutually_exclusive_group()
    suites.add_argument("--audience-load", action="store_true", help="Server-side camera load with 100 simulated viewers")
    suites.add_argument("--world-edit", action="store_true", help="Private Studio editing in the world and timeline handoff")
    suites.add_argument("--camera-only", action="store_true", help="Remote camera clips with director and viewer")
    suites.add_argument("--sequence-only", action="store_true", help="Two players, timeline actions and server restart")
    suites.add_argument("--portable", action="store_true", help="Drop the example pack and edit a camera move")
    suites.add_argument("--film", type=Path, help="Two players, pause and reconnect using an original video with sound (12 s or longer)")
    suites.add_argument("--facing-only", action="store_true", help="World placement and opposite cameras on one paused frame")
    suites.add_argument("--packages-only", action="store_true", help="Run package, offline director, late join and restart scenarios")
    parser.add_argument("--screen-video", action="store_true", help="Place the film on the HUD")
    args = parser.parse_args()
    if not args.database.startswith("rivet_studio_") or not args.database.replace("_", "").isalnum():
        parser.error("Use a separate rivet_studio_* fixture database")
    if not os.environ.get("RIVET_TEST_DB_PASSWORD"):
        parser.error("Set RIVET_TEST_DB_PASSWORD for the isolated database")
    work = args.work.resolve()
    work.mkdir(parents=True, exist_ok=False)
    root = Path(__file__).resolve().parents[2]
    init = prepare(root, work, args.database_port, args.database, args.game_port)
    (work / "server/ops.json").write_text("[]")
    with (work / "client/options.txt").open("a") as options:
        options.write("tutorialStep:none\n")
    config = work / "server/config/rivet-server.toml"
    before, section = config.read_text().split("[studio]", 1)
    config.write_text(before + "[studio]" + section.replace("enabled = false", "enabled = true", 1))
    download_lp(work / "server/mods/LuckPerms.jar")
    build_or_restore(root, work, init)
    env = dict(os.environ, RIVET_STUDIO_ADDRESS=f"127.0.0.1:{args.game_port}")
    env["MOD_CLASSES"] = os.pathsep.join("rivet%%" + str(work / "build" / part) for part in (
        "mod/classes/java/main", "mod/resources/main", "mod/classes/java/uiHarness",
        "core/classes/java/main", "core/resources/main", "api/classes/java/main"))
    if args.portable:
        env["RIVET_TEST_MATERIAL"] = str(root / "docs/server/examples/Atmosphere.rivetpack")
        env["RIVET_TEST_ITEM"] = "Embers"
        stage(work, env, "portable")
        return
    if args.film:
        media = work / "server/rivet/studio/media"
        media.mkdir(exist_ok=True, parents=True)
        name = "Movie" + args.film.suffix.lower()
        shutil.copy(args.film, media / name)
        env["RIVET_TEST_ITEM"] = name
        if args.screen_video:
            env["RIVET_TEST_VIDEO_PLACEMENT"] = "screen"
        stage(work, env, "film")
        return
    if args.audience_load:
        stage(work, env, "audienceLoad")
        return
    if args.world_edit:
        stage(work, env, "space")
        return
    if args.camera_only:
        stage(work, env, "flyby")
        return
    if args.sequence_only:
        for mode in ("sequence", "reopen", "library", "layers"):
            stage(work, env, mode)
        return
    if args.facing_only:
        stage(work, env, "packages")
        return
    if args.packages_only:
        for mode in ("packages", "late", "fxrestore"):
            stage(work, env, mode)
        return
    for mode in ("seed", "play", "timeline", "camera", "cast", "media", "handoff", "flight", "desk", "benchmark", "actor", "pilot", "worldfx", "arena", "sequence", "reopen", "library", "soundedit", "montage", "starters", "disabled"):
        if mode == "disabled":
            config.write_text(before + "[studio]" + section)
        stage(work, env, mode)


if __name__ == "__main__":
    main()
