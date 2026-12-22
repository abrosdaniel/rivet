"""Real native-container exchange with two identities, offline replies and a restart.

Requires a prepared isolated work directory (map_network.prepare) and compiled
uiHarness classes. Never points at an installed client or a production world.
"""
import argparse
from ci_runtime import build_or_restore
import os
import json
import hashlib
import uuid
import re
from pathlib import Path
import subprocess
import time
from map_network import command, prepare, stop, verify

STAGES = [('seed', 'RivetTradeB'), ('offer', 'RivetTradeA'),
          ('counter', 'RivetTradeB'), ('draftLeave', 'RivetTradeA'), ('draftObserver', 'RivetTradeB'), ('draftReturn', 'RivetTradeA'), ('edit', 'RivetTradeA'),
          ('complete', 'RivetTradeB'), ('claimA', 'RivetTradeA'),
          ('claimB', 'RivetTradeB'), ('resume', 'RivetTradeB'), ('cancel', 'RivetTradeA'), ('components', 'RivetTradeA'), ('gift', 'RivetTradeA'), ('giftAccept', 'RivetTradeB'), ('fullResult', 'RivetTradeB'), ('rapid', 'RivetTradeA'), ('pages', 'RivetTradeA'), ('pageControls', 'RivetTradeA'), ('counts', 'RivetTradeA'), ('cursorResult', 'RivetTradeA'), ('drops', 'RivetTradeA'), ('cursorDisconnect', 'RivetTradeA'), ('cursorReconnect', 'RivetTradeA'), ('notices', 'RivetTradeA'), ('cards', 'RivetTradeA'), ('admin', 'RivetTradeStaff'), ('frozenOwner', 'RivetTradeA'), ('adminResume', 'RivetTradeStaff'), ('adminCancel', 'RivetTradeStaff'), ('adminReturn', 'RivetTradeA'), ('adminReturnB', 'RivetTradeB'), ('adminDenied', 'RivetTradeGuest'), ('adminQueuedRevoke', 'RivetTradeStaff'), ('navigation', 'RivetTradeA')]

PRIVILEGES = [('latency', 'RivetTradeA')]

APPEARANCE = [(name, 'RivetTradeA') for name in ('hdReview', 'hdReload', 'officialCape', 'officialCapeReload')]
# Each shard starts from an empty world/database. Repeat only the prerequisites
# that register B and create the initial deal needed by cards/moderation.
SUITES = {
    'recovery': tuple(name for name, _ in STAGES[:16]) + ('notices',),
    'inventory': ('seed', 'rapid', 'pages', 'pageControls', 'counts', 'cursorResult',
                  'drops', 'cursorDisconnect', 'cursorReconnect'),
    'moderation': ('seed', 'offer', 'cards', 'admin', 'frozenOwner', 'adminResume',
                   'adminCancel', 'adminReturn', 'adminReturnB', 'adminDenied', 'adminQueuedRevoke', 'navigation'),
    'appearance': tuple(name for name, _ in APPEARANCE),
}


def suite_stages(suite):
    identities = dict(STAGES + APPEARANCE + PRIVILEGES)
    return [(name, identities[name]) for name in SUITES[suite]]


def prepare_fixture(root, work, database_port, database, port):
    if (work / 'server/server.properties').exists():
        raise ValueError('Preparation requires a new work directory')
    work.mkdir(parents=True, exist_ok=True)
    init = prepare(root, work, database_port, database, port)
    config = work / 'server/config/rivet-server.toml'
    text = config.read_text()
    for name, value in [('maxOutgoing', 100), ('maxPerPlayer', 8), ('maxCapesPerPlayer', 8), ('maxResolution', 1024), ('maxCapeResolution', 1024)]:
        text = re.sub(r'^' + name + r' = \d+$', name + ' = ' + str(value), text, flags=re.M)
    config.write_text(text)
    operators = []
    for name in ('RivetTradeA', 'RivetTradeStaff'):
        player_id = uuid.UUID(bytes=hashlib.md5(('OfflinePlayer:' + name).encode()).digest(), version=3)
        operators.append(dict(uuid=str(player_id), name=name, level=4, bypassesPlayerLimit=True))
    (work / 'server/ops.json').write_text(json.dumps(operators))
    build_or_restore(root, work, init)

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('work', type=Path)
    parser.add_argument('--port', type=int, default=25589)
    parser.add_argument('--stage', choices=[s[0] for s in STAGES + PRIVILEGES], action='append')
    parser.add_argument('--suite', choices=tuple(SUITES), help='Complete independent CI scenario chain')
    parser.add_argument('--review', action='store_true')
    parser.add_argument('--review-admin', action='store_true')
    parser.add_argument('--review-capes', action='store_true')
    parser.add_argument('--review-hd', action='store_true')
    parser.add_argument('--prepare', action='store_true', help='Create an isolated fixture and compile it')
    parser.add_argument('--database-port', type=int, default=5432)
    parser.add_argument('--database', default='rivet_test')
    parser.add_argument('--hd-check', action='store_true', help='Verify HD upload and rendering after trades')
    args = parser.parse_args()
    review = args.review or args.review_admin or args.review_capes or args.review_hd
    if args.suite and (args.stage or review or args.hd_check):
        parser.error('--suite cannot be combined with stage filters, review or --hd-check')
    work = args.work.resolve()
    if args.prepare:
        root = Path(__file__).resolve().parents[2]
        prepare_fixture(root, work, args.database_port, args.database, args.port)
        if args.suite == 'moderation':
            # Avoid NeoForge's async splash font race across repeated client boots.
            # Only the fresh test profile changes. Minecraft still renders the full UI.
            with (work / 'client/config/fml.toml').open('x') as config:
                config.write('earlyWindowControl = false\n')
    env = dict(os.environ, RIVET_TRADE_FIXTURE='true')
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    server = None
    server_log = None
    measurements = []
    started = time.monotonic()
    outcome = 'failed'
    def start_server(suffix):
        nonlocal server_log
        log = work / ('server-' + suffix + '.log')
        server_log = log
        with log.open('w') as stream:
            process = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server', env=env, stdout=stream, stderr=subprocess.STDOUT)
        deadline = time.monotonic() + 150
        while 'Done (' not in log.read_text(errors='replace'):
            if process.poll() is not None or time.monotonic() > deadline:
                stop(process)
                raise RuntimeError('Trade server failed: ' + str(log))
            time.sleep(1)
        return process
    try:
        server = start_server('first')
        stages = suite_stages(args.suite) if args.suite else [('hdReview', 'RivetTradeA')] if args.review_hd else [('capeReview', 'RivetTradeA')] if args.review_capes else [('adminReview', 'RivetTradeStaff')] if args.review_admin else [('review', 'RivetTradeA')] if args.review else [s for s in (STAGES + PRIVILEGES if args.stage else STAGES) if not args.stage or s[0] in args.stage]
        if args.hd_check and not review:
            stages = stages + APPEARANCE
        for stage, player in stages:
            measure = dict(stage=stage, status='failed')
            measurements.append(measure)
            stage_started = time.monotonic()
            if stage in ('claimA', 'resume', 'draftReturn', 'cursorReconnect', 'frozenOwner', 'hdReload', 'officialCapeReload'):
                if stage == 'resume':
                    server.kill()
                    server.wait(timeout=20)
                else:
                    stop(server)
                server = start_server('restart-' + stage)
            print('Trade scenario: ' + stage, flush=True)
            client_env = dict(env, RIVET_TRADE_ADDRESS='127.0.0.1:' + str(args.port), RIVET_TRADE_SCENARIO=stage)
            if stage in ('hdReview', 'hdReload') and not review:
                client_env['RIVET_HD_EXIT'] = '1'
                if stage == 'hdReload':
                    client_env['RIVET_TRADE_SCENARIO'] = 'hdReview'
                    client_env['RIVET_HD_RELOAD'] = '1'
                client_env['RIVET_HD_CAPTURES'] = str(work / 'hd-captures')
            if stage in ('officialCape', 'officialCapeReload'):
                client_env['RIVET_TRADE_SCENARIO'] = 'officialCape'
                client_env['RIVET_HD_CAPTURES'] = str(work / 'official-cape-captures')
                if stage == 'officialCapeReload':
                    client_env['RIVET_OFFICIAL_RELOAD'] = '1'
            log = work / (stage + '.log')
            with log.open('w') as stream:
                client = subprocess.Popen(command(work, java, 'client') + ['--username', player, '--width', '1280', '--height', '1024'], cwd=work / 'client', env=client_env, stdout=stream, stderr=subprocess.STDOUT)
                try:
                    client.wait(timeout=None if review else 360 if stage == 'latency' else 180)
                finally:
                    stop(client)
            if review:
                marker = {'review': 'RIVET_TRADE_REVIEW_READY', 'adminReview': 'RIVET_TRADE_ADMIN_REVIEW_READY', 'capeReview': 'RIVET_CAPE_REVIEW_READY', 'hdReview': 'RIVET_HD_APPEARANCE_OK'}[stage]
                verify(log, marker)
            else:
                verify(log, 'RIVET_OFFICIAL_CAPE_OK' if stage in ('officialCape', 'officialCapeReload') else 'RIVET_HD_RELOAD_OK width=1024' if stage == 'hdReload' else 'RIVET_HD_APPEARANCE_OK width=1024 capeWidth=1024' if stage == 'hdReview' else 'RIVET_TRADE_OK ' + stage)
                if stage == 'latency':
                    verify(server_log, 'RIVET_TRADE_NATIVE_TIMING_OK phase=inventory samples=200')
                    verify(server_log, 'RIVET_TRADE_NATIVE_TIMING_OK phase=drop samples=100')
                if stage == 'navigation':
                    verify(server_log, 'RIVET_TRADE_NAVIGATION_SERVER_OK round=6')
                    verify(log, 'RIVET_TRADE_NAVIGATION_CLIENT_OK round=6')
                if stage == 'adminQueuedRevoke':
                    verify(server_log, 'RIVET_TRADE_QUEUED_REVOKE_OK current rights checked after IO barrier')
                if stage == 'drops':
                    verify(server_log, 'RIVET_TRADE_DROPS_WORLD_OK world=129 escrow=127 inventory=0')
            measure.update(status='passed', seconds=round(time.monotonic() - stage_started, 3))
        outcome = 'passed'
        print('RIVET_TRADE_NETWORK_OK', flush=True)
    finally:
        if server is not None:
            stop(server)
        if measurements and measurements[-1]['status'] == 'failed':
            measurements[-1]['seconds'] = round(time.monotonic() - stage_started, 3)
        (work / 'scenario-metrics.json').write_text(json.dumps(dict(
            schema=1, suite=args.suite or 'full', status=outcome,
            seconds=round(time.monotonic() - started, 3), stages=measurements), indent=2) + '\n')

if __name__ == '__main__':
    main()
