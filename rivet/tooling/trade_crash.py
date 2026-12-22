"""Kill a new isolated Minecraft process after a native Trade transfer acknowledgment.

Uses a new world and a dedicated rivet_trade_crash_* PostgreSQL database. The
supervisor sends SIGKILL, not a graceful restart or a simulated I/O exception.
Never points at an installed client. Every recovery must conserve item components.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import socket
import subprocess
import time
import uuid

from ci_runtime import build_or_restore
from map_network import command, prepare, stop, verify


def await_marker(process, log, marker, seconds=150):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        content = log.read_text(errors='replace') if log.exists() else ''
        if 'RIVET_TRADE_CRASH_FAILED' in content or 'RIVET_TRADE_CANDIDATE_FIXTURE_FAILED' in content:
            raise RuntimeError('Trade crash fixture failed; see ' + str(log))
        if marker in content:
            return
        if process.poll() is not None:
            break
        time.sleep(0.05)
    raise RuntimeError('Missing ' + marker + '; see ' + str(log))


def confirm_escrow_commit(world, operation):
    journal = world / 'rivet/trades'
    if (journal / 'pending.json').exists():
        raise RuntimeError('Client acknowledged before the journal commit completed')
    book = json.loads((journal / 'book.json').read_text())
    escrow = sum(item['count'] for deal in book['deals'].values()
                 for side in ('left', 'right') for item in deal[side])
    cursor = sum(item['count'] for item in book.get('cursors', {}).values())
    if escrow != 0 or cursor != (64 if operation == 'cursor' else 0):
        raise RuntimeError('Unexpected durable escrow/cursor before SIGKILL')
    players = list((world / 'playerdata').glob('*.dat'))
    if len(players) != 1:
        raise RuntimeError('Crash fixture requires exactly one saved player')
    return dict(operation=operation, escrow=escrow, cursor=cursor,
                bookSha256=hashlib.sha256((journal / 'book.json').read_bytes()).hexdigest(),
                playerSha256=hashlib.sha256(players[0].read_bytes()).hexdigest())


def _metadata(path):
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 4096:
        raise RuntimeError('Invalid bounded Trade v2 metadata: ' + path.name)
    raw = path.read_bytes()
    if len(raw) > 4096:
        raise RuntimeError('Oversized Trade v2 metadata')
    value = json.loads(raw)
    if not isinstance(value, dict) or type(value.get('format')) is not int or value['format'] != 2:
        raise RuntimeError('Unsupported Trade v2 metadata')
    return value, hashlib.sha256(raw).hexdigest()


def _integer(value):
    return type(value) is int and value >= 0


def _digest(value):
    return isinstance(value, str) and re.fullmatch(r'[0-9a-f]{64}', value) is not None


def _identity(value):
    try:
        return isinstance(value, str) and str(uuid.UUID(value)) == value
    except (ValueError, AttributeError):
        return False


def v2_anchors(world):
    journal = world / 'rivet/trades'
    pointer, _ = _metadata(journal / 'CURRENT')
    target = pointer.get('target', '')
    if not isinstance(target, str) or not target.startswith('v2-') or not _identity(target[3:]):
        raise RuntimeError('Invalid Trade v2 target identity')
    directory = journal / target
    if directory.is_symlink() or not directory.is_dir():
        raise RuntimeError('Invalid Trade v2 target directory')
    head, head_digest = _metadata(directory / 'HEAD')
    prepared, prepared_digest = _metadata(directory / 'PREPARED')
    for anchor in (head, prepared):
        if not _integer(anchor.get('sequence')) or not _digest(anchor.get('hash')):
            raise RuntimeError('Invalid Trade v2 durable anchor')
    transaction = prepared.get('transaction')
    if prepared['sequence'] == 0:
        if transaction != '' or prepared['hash'] != '0' * 64:
            raise RuntimeError('Invalid empty Trade v2 preparation')
    elif not _identity(transaction) or prepared['sequence'] != head['sequence'] + 1:
        raise RuntimeError('Invalid unresolved Trade v2 preparation')
    return dict(target=target, head=head, prepared=prepared,
                headSha256=head_digest, preparedSha256=prepared_digest)


def read_v2_proof(log, nonce):
    proofs = []
    for line in Path(log).read_text(errors='replace').splitlines():
        marker = 'RIVET_TRADE_CRASH_PROOF '
        if marker not in line:
            continue
        proof = json.loads(line.split(marker, 1)[1])
        if proof.get('nonce') == nonce:
            proofs.append(proof)
    if len(proofs) != 1:
        raise RuntimeError('Missing unique live Trade v2 repository proof for ' + nonce)
    proof = proofs[0]
    if (proof.get('storage') != 'v2' or not _identity(proof.get('deal'))
            or not isinstance(proof.get('target'), str) or not proof['target'].startswith('v2-') or not _identity(proof['target'][3:])
            or any(not _integer(proof.get(key)) for key in ('sequence', 'escrow', 'cursor'))
            or any(not _digest(proof.get(key)) for key in ('headHash', 'headSha256', 'preparedSha256'))):
        raise RuntimeError('Invalid live Trade v2 repository proof')
    return proof


def _saved_player(world):
    players = list((world / 'playerdata').glob('*.dat'))
    if len(players) != 1 or players[0].is_symlink():
        raise RuntimeError('Crash fixture requires exactly one saved player')
    return hashlib.sha256(players[0].read_bytes()).hexdigest()


def confirm_v2_commit(world, operation, proof):
    anchors = v2_anchors(world)
    if anchors['prepared']['sequence'] != 0:
        raise RuntimeError('Client acknowledged before the v2 journal commit completed')
    if (proof['target'] != anchors['target'] or proof['sequence'] != anchors['head']['sequence']
            or proof['headHash'] != anchors['head']['hash']
            or proof['headSha256'] != anchors['headSha256']
            or proof['preparedSha256'] != anchors['preparedSha256']):
        raise RuntimeError('Live repository proof differs from durable Trade v2 anchors')
    if proof['escrow'] != 0 or proof['cursor'] != (64 if operation == 'cursor' else 0):
        raise RuntimeError('Unexpected durable v2 escrow/cursor before SIGKILL')
    return dict(proof, operation=operation, pending=False, playerSha256=_saved_player(world))


def confirm_v2_pending(world, operation, fault, baseline):
    anchors = v2_anchors(world)
    if (anchors['prepared']['sequence'] == 0 or baseline['target'] != anchors['target']
            or baseline['sequence'] > anchors['head']['sequence']
            or baseline['escrow'] != 64 or baseline['cursor'] != 0):
        raise RuntimeError('Failure discarded the unresolved v2 handoff or its acknowledged baseline')
    return dict(storage='v2', operation=operation, fault=fault, pending=True, acknowledged=False,
                baseline=baseline, **anchors)


def verify_v2_tombstones(log, fault):
    found = re.findall(r'RIVET_TRADE_CRASH_TOMBSTONES (\d+)', Path(log).read_text(errors='replace'))
    expected = 1 if fault and fault != 'autosave' else 0
    if len(found) != 1 or int(found[0]) != expected:
        raise RuntimeError('Recovery did not prove the expected durable v2 tombstones')


def verify_recovery(log, operation, fault, pickup=None):
    content = Path(log).read_text(errors='replace')
    found = re.search(r'RIVET_TRADE_CRASH_RECOVERY expected=\d+ actual=(\d+) escrow=(\d+) cursor=(\d+) inventory=(\d+) world=(\d+)', content)
    if not found:
        raise RuntimeError('Missing exact recovery ownership proof')
    rejected = fault and fault != 'autosave'
    expected = (64, 64, 0, 0, 0) if rejected and operation == 'drop' else (
        (64, 0, 64, 0, 0) if operation == 'cursor' or rejected else (64, 0, 0, 0, 64))
    if pickup == 'player-save':
        expected = (128, 0, 0, 64, 64)  # Native control exposes the same non-atomic world/player boundary.
    if tuple(map(int, found.groups())) != expected:
        raise RuntimeError('Recovery moved item ownership to an unexpected location')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path, help='NEW isolated work directory')
    parser.add_argument('--prepare-only', action='store_true')
    parser.add_argument('--prepared', action='store_true', help='Run an already prepared immutable fixture in this directory')
    parser.add_argument('--storage-v2', action='store_true', help='Compatibility alias: the production writer is always v2')
    parser.add_argument('--operation', choices=('drop', 'drag', 'cursor'), default='drop')
    parser.add_argument('--fault', choices=('serialize', 'write', 'sync', 'after-write', 'after-sync', 'autosave', 'uuid', 'marker', 'chunk', 'join-uuid', 'join-marker', 'join-items'))
    parser.add_argument('--far', action='store_true', help='Place the fixture outside spawn chunks; recovery must not load it')
    parser.add_argument('--pickup', choices=('before', 'after', 'player-save'))
    parser.add_argument('--vanilla', action='store_true', help='Use ordinary native loot as the pickup control')
    parser.add_argument('--database-port', type=int, required=True)
    parser.add_argument('--database', required=True, help='NEW rivet_trade_crash_* database')
    args = parser.parse_args()
    if not re.fullmatch(r'rivet_trade_crash_[a-z0-9_]+', args.database):
        parser.error('Use a dedicated rivet_trade_crash_* test database')
    if not os.environ.get('RIVET_TEST_DB_PASSWORD'):
        parser.error('RIVET_TEST_DB_PASSWORD must be set for the isolated database')
    if args.pickup and (args.fault or args.operation != 'drop') or args.vanilla and not args.pickup:
        parser.error('Pickup controls require operation drop, no fault, and an explicit pickup boundary')
    if args.prepare_only and args.prepared:
        parser.error('--prepare-only and --prepared are mutually exclusive')
    work = args.work.resolve()
    fixture = dict(database=args.database, databasePort=args.database_port, operation=args.operation, fault=args.fault, storageV2=True)
    if args.far: fixture['far'] = True
    if args.pickup: fixture['pickup'] = args.pickup
    if args.vanilla: fixture['vanilla'] = True
    if args.prepared:
        prepared = json.loads((work / 'crash-fixture.json').read_text())
        if prepared['fixture'] != fixture or (work / 'server/world').exists():
            raise RuntimeError('Prepared fixture identity differs or the test world already exists')
        port = prepared['port']
    else:
        work.mkdir(parents=True, exist_ok=False)
        root = Path(__file__).resolve().parents[2]
        with socket.socket() as listener:
            listener.bind(('127.0.0.1', 0))
            port = listener.getsockname()[1]
        init = prepare(root, work, args.database_port, args.database, port)
        # Avoid NeoForge's async splash font race across repeated client boots.
        # Only the fresh test profile changes. Minecraft still renders the full UI.
        with (work / 'client/config/fml.toml').open('x') as config:
            config.write('earlyWindowControl = false\n')
        config = work / 'server/config/rivet-server.toml'
        content = config.read_text()
        content = re.sub(r'(\[pack\][^\[]*?\nenabled = )true', r'\g<1>false', content)
        content = re.sub(r'(\[updates\][^\[]*?\nconsole = )true', r'\g<1>false', content)
        config.write_text(content)
        build_or_restore(root, work, init)
        (work / 'crash-fixture.json').write_text(json.dumps(dict(fixture=fixture, port=port)))
        if args.prepare_only:
            print('RIVET_TRADE_CRASH_PREPARED ' + str(work), flush=True)
            return
    env = dict(os.environ, RIVET_TRADE_CRASH_FIXTURE='true')
    if args.far: env['RIVET_TRADE_CRASH_FAR'] = 'true'
    if args.pickup: env['RIVET_TRADE_CRASH_PICKUP'] = args.pickup
    if args.vanilla: env['RIVET_TRADE_CRASH_VANILLA'] = 'true'
    if args.fault:
        env['RIVET_TRADE_CRASH_FAULT'] = args.fault
    env['MOD_CLASSES'] = os.pathsep.join('rivet%%' + str(work / 'build' / part) for part in (
        'mod/classes/java/main', 'mod/resources/main', 'mod/classes/java/uiHarness',
        'core/classes/java/main', 'core/resources/main', 'api/classes/java/main'))
    java = str(Path(env['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in env else 'java'
    server = client = None

    def start_server(suffix):
        log = work / ('server-' + suffix + '.log')
        with log.open('w') as stream:
            process = subprocess.Popen(command(work, java, 'server'), cwd=work / 'server',
                                       env=env, stdin=subprocess.PIPE, text=True, stdout=stream, stderr=subprocess.STDOUT)
        try:
            await_marker(process, log, 'Done (')
            await_marker(process, log, 'RIVET_TRADE_STORAGE_V2_ACTIVE')
            await_marker(process, log, 'RIVET_TRADE_CRASH_TOMBSTONES ')
        except BaseException:
            stop(process)
            raise
        return process, log

    def start_client(operation):
        log = work / ('client-' + operation + '.log')
        client_env = dict(env, RIVET_TRADE_CRASH_ADDRESS='127.0.0.1:' + str(port),
                          RIVET_TRADE_CRASH_OPERATION=operation)
        with log.open('w') as stream:
            process = subprocess.Popen(command(work, java, 'client')
                                       + ['--username', 'RivetCrashA', '--width', '1280', '--height', '1024'],
                                       cwd=work / 'client', env=client_env,
                                       stdout=stream, stderr=subprocess.STDOUT)
        return process, log

    try:
        server, baseline_log = start_server('baseline')
        client, log = start_client('seed')
        await_marker(client, log, 'RIVET_TRADE_CRASH_CLIENT_SEEDED')
        client.wait(timeout=30)
        verify(baseline_log, 'RIVET_TRADE_CRASH_BASELINE expected=64')
        client, log = start_client('hold' if args.vanilla else args.operation)
        if args.fault and args.fault != 'autosave':
            marker = ('RIVET_TRADE_CRASH_CHECKPOINT ' + args.fault if args.fault.startswith('after-')
                      else 'Rivet trade storage failed; transfers suspended until recovery')
            await_marker(server, baseline_log, marker)
            if not args.fault.startswith('after-'):
                await_marker(server, baseline_log, 'RIVET_TRADE_CRASH_DISCONNECT_COMPLETE')
                _saved_player(work / 'server/world')
            if 'RIVET_TRADE_CRASH_ACK' in log.read_text(errors='replace'):
                raise RuntimeError('Client acknowledged failed or incomplete handoff')
            proof = confirm_v2_pending(work / 'server/world', args.operation, args.fault, read_v2_proof(baseline_log, 'baseline'))
        else:
            await_marker(client, log, 'RIVET_TRADE_CRASH_ACK ' + ('hold' if args.vanilla else args.operation))
            if args.pickup:
                server.stdin.write('tradePickup RivetCrashA ' + args.pickup + '\n')
                server.stdin.flush()
                await_marker(server, baseline_log, 'RIVET_TRADE_PICKUP_CHECKPOINT ' + args.pickup)
            if args.pickup:
                nonce = 'pickup-' + args.pickup  # Emitted before the intentionally blocking boundary.
            else:
                nonce = str(uuid.uuid4())
                server.stdin.write('tradeCrashProof RivetCrashA ' + nonce + '\n')
                server.stdin.flush()
                await_marker(server, baseline_log, '"nonce":"' + nonce + '"')
            proof = confirm_v2_commit(work / 'server/world', args.operation, read_v2_proof(baseline_log, nonce))
            if args.pickup: proof.update(pickup=args.pickup, vanilla=args.vanilla)
        server.kill()
        server.wait(timeout=20)
        proof['exitCode'] = server.returncode
        (work / 'kill-proof.json').write_text(json.dumps(proof, indent=2) + '\n')
        stop(client)
        print('Killed Trade ' + args.operation + ' with SIGKILL; fault=' + str(args.fault), flush=True)
        server, recovery_log = start_server('recovery')
        client, log = start_client('verify')
        await_marker(client, log, 'RIVET_TRADE_CRASH_CLIENT_VERIFIED')
        client.wait(timeout=30)
        await_marker(server, recovery_log, 'RIVET_TRADE_CRASH_RECOVERY_OK')
        verify_recovery(recovery_log, args.operation, args.fault, args.pickup)
        if args.far and args.fault and args.fault != 'autosave':
            verify(recovery_log, 'RIVET_TRADE_CRASH_UNLOADED_RECOVERY 1')
        verify_v2_tombstones(recovery_log, args.fault)
        print('RIVET_TRADE_CRASH_OK ' + args.operation + ' fault=' + str(args.fault) + ' storage=v2', flush=True)
    finally:
        if client is not None:
            stop(client)
        if server is not None:
            stop(server)


if __name__ == '__main__':
    main()
