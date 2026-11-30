"""Explicit stop and restart steps for an independent backup."""
from __future__ import annotations

import argparse
import json
import hashlib
import sys

from cluster import Cluster, ClusterError
from quiesce import Quiesce, TRAFFIC


def capture(cluster, claims):
    q = Quiesce(cluster)
    q.preflight_permissions()
    deployments, services = q.list_resources('deployments'), q.list_resources('services')
    expected = {cluster.release + '-' + part for part in ('runtime', 'auth', 'frontend', 'ortools-solver')}
    if any(d['metadata']['name'] not in expected for d in deployments):
        raise ClusterError('unexpected workload prevents maintenance')
    for resource in deployments + services:
        annotations = resource['metadata'].get('annotations', {})
        if (annotations.get('meta.helm.sh/release-name') != cluster.release or
                annotations.get('meta.helm.sh/release-namespace') != cluster.namespace):
            raise ClusterError('maintenance resource ownership is unconfirmed')
    q.assert_exclusive_controllers(claims, deployments)
    images = {}
    for deployment in deployments:
        containers = deployment['spec']['template']['spec']['containers']
        images[deployment['metadata']['name']] = {container['name']: container['image'] for container in containers}
    return {'claims': claims, 'helmRevision': q.revision(),
            'deployments': [{'name': d['metadata']['name'], 'uid': d['metadata']['uid'],
                             'replicas': d['spec'].get('replicas', 1)} for d in deployments],
            'services': [{'name': s['metadata']['name'], 'uid': s['metadata']['uid'],
                          'selector': s['spec']['selector']} for s in services],
            'images': images}


def stop(op, original):
    q = Quiesce(op.cluster)
    q.close(original)
    roles = {d['name'].removeprefix(op.args.release + '-'): d for d in original['deployments']}
    for role in ('frontend', 'runtime', 'ortools-solver', 'auth'):
        item = roles.get(role)
        if not item:
            continue
        current = op.cluster.get('deployment', item['name'])
        if current['metadata']['uid'] != item['uid']:
            raise ClusterError('workload identity changed during maintenance')
        replicas = current['spec'].get('replicas', 1)
        if role in ('auth', 'ortools-solver'):
            for service in original['services']:
                if service['selector'].get('app.kubernetes.io/component') == role:
                    q.patch_selector(service, {**service['selector'], TRAFFIC: 'closed'})
        if replicas:
            if role == 'runtime':
                q.drain()
                q.stop_runtime(item, original, lambda: op.persist('maintenance-stopping'))
            else:
                if role == 'auth':
                    q.drain_auth()
                elif role == 'ortools-solver':
                    q.drain_solver()
                original[role + 'Drained'] = True
                op.persist('maintenance-stopping')
                q.scale(item, 0)
        elif item['replicas']:
            evidence = (original.get('runtimeShutdown', {}).get('complete') if role == 'runtime'
                        else original.get(role + 'Drained'))
            if not evidence:
                raise ClusterError('workload stopped without recorded shutdown evidence')
        op.cluster.wait_pods_gone(q.selector + ',app.kubernetes.io/component=' + role,
                                 op.args.namespace, op.cluster.timeout)
    q.assert_closed(original, allow_partial=True)
    q.assert_exclusive_controllers(original['claims'], q.list_resources('deployments'))
    op.cluster.assert_claims_idle(original['claims'])


def restart(op, original, *, check_revision=True, open_access=True):
    q = Quiesce(op.cluster)
    if check_revision and q.revision() != original['helmRevision']:
        raise ClusterError('application revision changed during manual backup')
    roles = {d['name'].removeprefix(op.args.release + '-'): d for d in original['deployments']}
    for role in ('auth', 'ortools-solver', 'runtime', 'frontend'):
        item = roles.get(role)
        if not item:
            continue
        q.scale(item, item['replicas'])
        if item['replicas']:
            op.cluster.kubectl('rollout', 'status', 'deployment/' + item['name'], f'--timeout={op.cluster.timeout}s')
            if role in ('auth', 'ortools-solver'):
                for service in original['services']:
                    if service['selector'].get('app.kubernetes.io/component') == role:
                        q.patch_selector(service, service['selector'])
    running = {role for role, item in roles.items() if item['replicas']}
    if running:
        op.cluster.assert_data_mounts(original['claims'], components=running)
        op.cluster.verify(op.values, components=running)
    if not {'runtime', 'auth', 'frontend'} <= running:
        op.result.setdefault('warnings', []).append('originally stopped or missing workloads retained')
    if open_access:
        for service in original['services']:
            q.patch_selector(service, service['selector'])


def run_manual(op, step):
    from cce_cli import get_state
    from recovery import claims, installed_values
    op.prepare()
    a = op.args
    op.cluster = Cluster(a.context, a.namespace, a.release, a.operation_id, a.timeout_seconds)
    with op.cluster.lease(a.lock_holder):
        op.state = get_state(op.cluster, a.release) or {}
        marker = op.state.get('maintenance')
        if marker:
            if marker['operationId'] != a.operation_id or marker['fingerprint'] != op.fingerprint:
                raise ClusterError('manual maintenance belongs to another operation/configuration', 'LOCK_CONFLICT')
        elif step == 'stop':
            if op.state.get('phase') != 'ready':
                raise ClusterError('finish the recorded operation before maintenance', 'LOCK_CONFLICT')
            current = installed_values(op)
            image_map = current.get('global', {}).pop('resolvedImages', {})
            current.pop('maintenanceGate', None)
            if current != op.values or image_map != op.images['global']['resolvedImages']:
                raise ClusterError('manual backup must use installed values and images')
            data = list(claims(op.values).values())
            ids = {name: op.cluster.get('pvc', name)['metadata']['uid'] for name in data}
            if ids != op.state.get('claimUids'):
                raise ClusterError('installed PVC identities differ')
            marker = {'operationId': a.operation_id, 'fingerprint': op.fingerprint, 'phase': 'stopping',
                      'claims': data, 'claimUids': ids, 'original': capture(op.cluster, data)}
            op.state['maintenance'] = marker
            op.persist('maintenance-stopping')
        else:
            raise ClusterError('manual maintenance record is missing')
        if step == 'stop':
            if marker['phase'] == 'restoring':
                raise ClusterError('finish the recorded restart before stopping again')
            stop(op, marker['original'])
            marker['phase'] = 'stopped'
            op.persist('maintenance-stopped')
            return
        for name, uid in marker['claimUids'].items():
            if op.cluster.get('pvc', name)['metadata']['uid'] != uid:
                raise ClusterError('PVC identity changed during backup')
        q = Quiesce(op.cluster)
        for job in q.list_resources('jobs'):
            if not any(c.get('type') in ('Complete', 'Failed') and c.get('status') == 'True'
                       for c in job.get('status', {}).get('conditions', [])):
                raise ClusterError('maintenance task has not ended')
        group = a.release[:27].rstrip('-') + '-backup-' + hashlib.sha256(a.operation_id.encode()).hexdigest()[:20]
        index = op.cluster.get('configmap', group, optional=True)
        if index:
            record = json.loads(index['data']['backup.json'])
            if record.get('operationId') != a.operation_id or record.get('release') != a.release:
                raise ClusterError('backup index identity changed')
            record['writesResumed'] = True
            if record.get('status') != 'succeeded':
                record['status'] = 'aborted'
            index['data']['backup.json'] = json.dumps(record)
            op.cluster.assert_lock()
            op.cluster.kubectl('replace', '-f', '-', input_text=json.dumps(index))
        marker['phase'] = 'restoring'
        op.persist('maintenance-restoring')
        try:
            restart(op, marker['original'])
        except (Exception, KeyboardInterrupt):
            q.close_all(marker['original'])
            raise
        op.state.pop('maintenance')
        op.persist('ready')


def main():
    from cce_cli import Operation, parse
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('step', choices=('stop', 'restart'))
    step, remaining = parser.parse_known_args()
    result = {'schemaVersion': 'cce-operation/v1', 'artifacts': []}
    try:
        args = parse(['backup', *remaining])
        result.update(operationId=args.operation_id, action='maintenance-' + step.step,
                      namespace=args.namespace, releaseName=args.release)
        run_manual(Operation(args, result), step.step)
        result['status'] = 'succeeded'
        code = 0
    except (Exception, KeyboardInterrupt) as exc:
        message = str(exc) if isinstance(exc, ClusterError) else 'manual maintenance failed; inspect recorded phase'
        result.update(status='failed', errorCode=getattr(exc, 'code', 'CONFIG_INVALID'), message=message)
        code = 1
    sys.stdout.write(json.dumps(result) + '\n')
    return code


if __name__ == '__main__':
    raise SystemExit(main())
