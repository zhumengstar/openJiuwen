"""Read deployment diagnostics and reuse the packaged synthetic chat tool."""
from __future__ import annotations

from contextlib import nullcontext
import importlib.util
import json
import logging
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

from cluster import ClusterError
from quiesce import Quiesce


LOGGER = logging.getLogger(__name__)


def run_logs(cluster, args, result):
    if not re.fullmatch(r'(?:\d+(?:\.\d+)?(?:s|m|h))+', args.since):
        raise ClusterError('since must be a duration such as 2h', 'CONFIG_INVALID')
    q = Quiesce(cluster)
    deployments = q.list_resources('deployments')
    replicas = q.list_resources('replicasets')
    for deployment in deployments:
        annotations = deployment['metadata'].get('annotations', {})
        if (annotations.get('meta.helm.sh/release-name') != cluster.release or
                annotations.get('meta.helm.sh/release-namespace') != cluster.namespace):
            raise ClusterError('log source ownership is unconfirmed')
    owners = {d['metadata']['uid'] for d in deployments}
    replica_ids = set()
    for replica in replicas:
        references = replica['metadata'].get('ownerReferences', [])
        if any(owner.get('uid') in owners for owner in references):
            replica_ids.add(replica['metadata']['uid'])
    pods = []
    for pod in q.list_resources('pods'):
        references = pod['metadata'].get('ownerReferences', [])
        if any(owner.get('uid') in replica_ids for owner in references):
            pods.append(pod)
    expected = {'backend', 'mcp', 'jiuwenbox', 'auth-server', 'frontend'}
    if any(d['metadata']['name'].endswith('-ortools-solver') for d in deployments):
        expected.add('ortools-solver')
    seen, entries, warnings, collected = set(), [], [], 0
    destination = Path(args.state_dir).resolve() / 'log-bundles'
    destination.mkdir(parents=True, exist_ok=True, mode=0o700)
    output = destination / ('consumer-logs-' + args.operation_id + '.zip')
    if output.exists():
        raise ClusterError('log bundle already exists; use a new operation-id')
    with tempfile.TemporaryDirectory(prefix='.collect-', dir=destination) as temporary:
        archive_path = Path(temporary) / 'logs.zip'
        with zipfile.ZipFile(archive_path, 'w', zipfile.ZIP_DEFLATED) as archive:
            for pod in pods:
                name = pod['metadata']['name']
                statuses = {s['name']: s for s in pod.get('status', {}).get('containerStatuses', [])}
                for container in pod['spec'].get('containers', []):
                    part = container['name']
                    if part not in expected:
                        continue
                    seen.add(part)
                    for previous in (False, True):
                        if previous and not statuses.get(part, {}).get('restartCount'):
                            continue
                        source = f'{name}/{part}/' + ('previous.log' if previous else 'current.log')
                        command = ['logs', name, '-c', part, '--timestamps=true', '--since=' + args.since]
                        if previous:
                            command.append('--previous=true')
                        try:
                            data = cluster.kubectl(*command).stdout
                            archive.writestr(source, data)
                            collected += 1
                            entries.append({'source': source, 'status': 'collected', 'since': args.since})
                        except ClusterError:
                            entries.append({'source': source, 'status': 'unavailable'})
                            warnings.append(source + ' unavailable')
                    if part not in {'backend', 'mcp'}:
                        continue
                    source = f'{name}/{part}/files'
                    try:
                        listing = cluster.kubectl('exec', name, '-c', part, '--', 'python', '-c',
                            "import json,pathlib; p=pathlib.Path('/app/logs'); "
                            "print(json.dumps([str(x) for x in p.rglob('*') "
                            "if x.is_file() and not x.is_symlink()] if p.is_dir() else None))").stdout
                        files = json.loads(listing)
                        if files is None:
                            entries.append({'source': source, 'status': 'directory absent'})
                            continue
                        for file in files:
                            path = Path(file)
                            if not path.is_relative_to('/app/logs') or '..' in path.parts:
                                raise ClusterError('invalid file log path')
                            data = cluster.kubectl('exec', name, '-c', part, '--', 'cat', file).stdout
                            archive.writestr(source + '/' + path.relative_to('/app/logs').as_posix(), data)
                            collected += 1
                        entries.append({'source': source, 'status': 'collected', 'timeWindow': 'whole files'})
                    except (ClusterError, ValueError):
                        warnings.append(source + ' unavailable')
                        entries.append({'source': source, 'status': 'unavailable'})
            warnings.extend('container logs missing: ' + part for part in sorted(expected - seen))
            archive.writestr('manifest.json', json.dumps({'collectedAt': time.time(), 'since': args.since,
                                                         'entries': entries, 'warnings': warnings}, indent=2))
        if not collected:
            raise ClusterError('all log sources are unavailable')
        archive_path.chmod(0o600)
        os.replace(archive_path, output)
    result.update(phase='logs-exported', artifacts=[str(output)], warnings=warnings)


def run_chat(cluster, args, result, locked=False):
    from cce_cli import get_state
    with nullcontext() if locked else cluster.lease(args.lock_holder):
        state = get_state(cluster, args.release) or {}
        if state.get('maintenance') or state.get('phase') != 'ready':
            raise ClusterError('synthetic chat requires a ready installation', 'LOCK_CONFLICT')
        cluster.assert_lock()
        tool = Path(__file__).with_name('synthetic_chat.py')
        if not tool.is_file():
            tool = Path(__file__).resolve().parents[2] / 'opsctl-lib/synthetic_chat.py'
        spec = importlib.util.spec_from_file_location('cce_synthetic_chat_tool', tool)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        records = []
        original_request = module.request_json

        def request(*positional, **keywords):
            cluster.assert_lock()
            return original_request(*positional, **keywords)
        module.request_json = request
        module.emit_json = records.append
        module.emit_message = LOGGER.warning
        kubectl = shutil.which('kubectl')
        if not kubectl:
            raise ClusterError('kubectl executable is unavailable', 'CONFIG_INVALID')
        with tempfile.TemporaryFile(mode='w+') as log:
            process = subprocess.Popen([kubectl, '--context', args.context, '-n', args.namespace,
                                        'port-forward', 'service/' + args.release + '-backend', ':5055',
                                        '--address=127.0.0.1'], stdout=log, stderr=log, text=True)
            try:
                deadline = time.monotonic() + min(30, args.timeout_seconds)
                port = None
                while time.monotonic() < deadline and process.poll() is None:
                    cluster.assert_lock()
                    log.seek(0)
                    match = re.search(r'Forwarding from 127\.0\.0\.1:(\d+)', log.read())
                    if match:
                        port = match.group(1)
                        break
                    time.sleep(0.1)
                if not port:
                    raise ClusterError('backend port forwarding did not become ready')
                original = sys.argv
                sys.argv = [str(tool), '--base-url', 'http://127.0.0.1:' + port,
                            '--env-file', '/dev/null', '--timeout', '60']
                if args.interactive or args.chat_interactive:
                    sys.argv.append('--interactive')
                try:
                    code = module.main()
                finally:
                    sys.argv = original
                cluster.assert_lock()
                if code:
                    detail = next((r.get('error_code') or r.get('error') for r in reversed(records)
                                   if r.get('error_code') or r.get('error')), 'request failed')
                    raise ClusterError('synthetic chat failed: ' + str(detail), 'VERIFY_FAILED')
                result['phase'] = 'chat-verified'
                if any(r.get('step') == 'cleanup' and not r.get('ok') for r in records):
                    result.setdefault('warnings', []).append('temporary chat session cleanup failed')
            finally:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
