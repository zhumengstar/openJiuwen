"""Snapshot backup, recorded-image rollback and prepared-volume restoration."""
from __future__ import annotations

import copy
import json
import re
from decimal import Decimal
import shutil
import subprocess
import time

import yaml

from cluster import ClusterError
from quiesce import Quiesce, TRAFFIC
from snapshots import SnapshotBackup, SNAPSHOTS, CONTENTS
from validation import load_yaml, sha256, SAFE_NAME


SECTIONS = {'runtime': 'consumer', 'auth': 'sharedAuth', 'solver': 'solver'}


def claims(values):
    return {role: values[section]['persistence']['existingClaim'] for role, section in SECTIONS.items()
            if role != 'solver' or values.get('solver', {}).get('enabled')}


def installed_values(op):
    value = json.loads(op.cluster.helm('get', 'values', op.args.release, '-n', op.args.namespace, '-o', 'json').stdout)
    if not isinstance(value, dict):
        raise ClusterError('installed values unavailable')
    return value


def _secret_references(values):
    found = []

    def visit(node, prefix=''):
        if not isinstance(node, dict):
            return
        for key, value in node.items():
            path = prefix + '.' + key if prefix else key
            if 'secret' in key.lower():
                if value:
                    found.append({'field': path, 'reference': value})
            else:
                visit(value, path)
    visit(values)
    return found


def save_upgrade_materials(op, backup):
    flow = op.state['upgrade']
    saved = flow['materials']
    version = {key: flow['metadata'][key] for key in ('releaseVersion', 'chartVersion')}
    _save_deployment_materials(op, backup, saved['values'], saved['images'], version, flow['original'])


def _save_deployment_materials(op, backup, values, images, version, original):
    from cce_cli import write_private
    values, images = copy.deepcopy(values), copy.deepcopy(images)
    references = images['global']['resolvedImages']
    if not references or any(not isinstance(reference, str) or
                             not re.fullmatch(r'.+@sha256:[0-9a-f]{64}', reference)
                             for reference in references.values()):
        raise ClusterError('recorded image digests are incomplete')
    values.get('global', {}).pop('resolvedImages', None)
    values.pop('maintenanceGate', None)
    if not all(version.values()):
        raise ClusterError('recorded version is incomplete')
    service_fields = ('claims', 'helmRevision', 'deployments', 'services', 'images')
    services = {key: original[key] for key in service_fields}
    if not all(services.values()):
        raise ClusterError('recorded service baseline is incomplete')
    files = {'values.yaml': yaml.safe_dump(values), 'images.yaml': yaml.safe_dump(images),
             'release.yaml': yaml.safe_dump(version), 'services.json': json.dumps(services, sort_keys=True)}
    directory = op.state_dir / 'deployment'
    inventory_path = directory / 'materials.json'
    if inventory_path.is_symlink() or any((directory / name).is_symlink() for name in files):
        raise ClusterError('deployment materials must not be symlinks')
    if inventory_path.exists():
        inventory = json.loads(inventory_path.read_text())
        if (not isinstance(inventory, dict) or
                inventory.get('schemaVersion') not in (None, 'consumer-cce-upgrade-materials/v1',
                                                       'consumer-cce-deployment-materials/v1') or
                not isinstance(inventory.get('files'), dict)):
            raise ClusterError('deployment material inventory is invalid')
        if set(inventory['files']) != set(files):
            raise ClusterError('deployment material inventory is invalid')
        if any(not (directory / name).is_file() or
               sha256(directory / name) != inventory['files'][name] for name in files):
            raise ClusterError('retained deployment materials changed')
        if any((directory / name).read_text() != text for name, text in files.items()):
            raise ClusterError('backup deployment materials differ from the recorded operation')
    for name, text in files.items():
        write_private(directory / name, text)
    inventory = {
        'schemaVersion': 'consumer-cce-deployment-materials/v1',
        'applicationVersion': version,
        'files': {name: sha256(directory / name) for name in files},
        'imageRetention': {'method': 'registry', 'images': references,
                           'requirement': 'retain these digest references while this backup is retained'},
        'secretReferences': _secret_references(values),
        'secretRecovery': 'retain referenced Secrets using the environment backup procedure',
    }
    write_private(inventory_path, json.dumps(inventory, indent=2))
    if backup.record is not None:
        backup.record['deploymentMaterials'] = str(inventory_path)
        backup.save_record('backup-materials-saved')
    if str(inventory_path) not in op.result['artifacts']:
        op.result['artifacts'].append(str(inventory_path))


def save_materials(op, backup):
    flow = op.state.get('recovery', {}) if op.args.action == 'rollback' else {}
    values = flow.get('values', op.values)
    images = flow.get('images', op.images)
    version = {'releaseVersion': flow.get('version', op.state['releaseVersion']),
               'chartVersion': flow.get('chartVersion', op.state['chartVersion'])}
    original = flow.get('original') or op.state.get('maintenance', {}).get('original')
    _save_deployment_materials(op, backup, values, images, version, original)


def _assert_stopped(op, data, original):
    q = Quiesce(op.cluster)
    deployments = q.list_resources('deployments')
    expected = {d['name']: d['uid'] for d in original['deployments']}
    if {d['metadata']['name']: d['metadata']['uid'] for d in deployments} != expected:
        raise ClusterError('workload identities changed while stopped')
    if any(d['spec'].get('replicas', 1) for d in deployments):
        raise ClusterError('workloads must remain stopped for backup')
    q.assert_closed(original, allow_partial=True)
    q.assert_exclusive_controllers(list(data.values()), deployments)
    op.cluster.assert_claims_idle(list(data.values()))


def _retry_failed_snapshots(backup):
    if not backup.record:
        return
    for role, saved in list(backup.record['snapshots'].items()):
        name = saved['name']
        retry = backup.record.get('retryDeletes', {}).get(role)
        snapshot = backup.cluster.get(SNAPSHOTS, name, optional=True)
        if snapshot:
            backup.validate_snapshot(role, snapshot)
            content_name = snapshot.get('status', {}).get('boundVolumeSnapshotContentName')
            content = backup.cluster.get(CONTENTS, content_name, namespace='') if content_name else None
            failed = snapshot.get('status', {}).get('error') or (content or {}).get('status', {}).get('error')
            if not failed and not retry:
                continue
            if content:
                ref = content['spec'].get('volumeSnapshotRef', {})
                if (ref.get('uid') != snapshot['metadata']['uid'] or content['spec'].get('deletionPolicy') != 'Delete'
                        or content['spec'].get('driver') != backup.sources[role]['driver']):
                    raise ClusterError('failed snapshot content identity differs')
            retry = {'contentName': content_name, 'contentUID': (content or {}).get('metadata', {}).get('uid')}
            backup.record.setdefault('retryDeletes', {})[role] = retry
            backup.save_record('failed-snapshot-removing')
            backup.cluster.assert_lock()
            path = f'/apis/snapshot.storage.k8s.io/v1/namespaces/{backup.cluster.namespace}/volumesnapshots/{name}'
            backup.cluster.kubectl('delete', '--raw', path, '-f', '-', input_text=json.dumps({
                'apiVersion': 'v1', 'kind': 'DeleteOptions', 'preconditions': {'uid': saved['uid']}}))
        elif not retry:
            raise ClusterError('indexed snapshot disappeared')
        if retry.get('contentName'):
            deadline = time.monotonic() + backup.cluster.timeout
            while True:
                backup.cluster.assert_lock()
                content = backup.cluster.get(CONTENTS, retry['contentName'], namespace='', optional=True)
                if not content:
                    break
                if content['metadata']['uid'] != retry['contentUID']:
                    raise ClusterError('snapshot content changed during retry')
                if time.monotonic() >= deadline:
                    raise ClusterError('snapshot cleanup timed out', 'TIMEOUT')
                time.sleep(0.5)
        backup.record['snapshots'].pop(role)
        backup.record['retryDeletes'].pop(role, None)
        backup.save_record('failed-snapshot-removed')


def _snapshot(op, values, action):
    metadata = {'operationAction': action}
    if action == 'rollback':
        flow = op.state['recovery']
        metadata.update(releaseVersion=flow['version'], chartVersion=flow['chartVersion'],
                        previousImages=flow['original']['images'])
    backup = SnapshotBackup(op.cluster, values, op.state, op.persist, op.state_dir, op.args.operation_id,
                            metadata, resume=bool(op.args.resume))
    backup.preflight()
    return backup


def _create_backup(op, backup):
    save_materials(op, backup)
    if op.args.resume:
        _retry_failed_snapshots(backup)
    if not backup.record or backup.record.get('status') != 'succeeded':
        backup.ensure_pair()
    save_materials(op, backup)
    path = backup.write_record()
    if path not in op.result['artifacts']:
        op.result['artifacts'].append(path)


def _backup(op):
    marker = op.state.get('maintenance')
    if not op.args.confirm_writes_stopped or not marker:
        raise ClusterError('matching manual stop record and confirm-writes-stopped are required')
    if (marker.get('phase') != 'stopped' or marker.get('operationId') != op.args.operation_id
            or marker.get('fingerprint') != op.fingerprint):
        raise ClusterError('matching manual stop record and confirm-writes-stopped are required')
    data = claims(op.values)
    _assert_stopped(op, data, marker['original'])
    for name, uid in marker['claimUids'].items():
        if op.cluster.get('pvc', name)['metadata']['uid'] != uid:
            raise ClusterError('PVC identity changed during backup')
    backup = _snapshot(op, op.values, 'backup')
    _create_backup(op, backup)
    _assert_stopped(op, data, marker['original'])
    backup.mark_success(action='backup')
    op.persist('backup-complete')


def _start(op, current, action, backup_group=None):
    from manual_maintenance import capture
    flow = op.state.get('recovery')
    if op.args.resume:
        if not flow or flow.get('action') != action or op.state.get('operationId') != op.args.operation_id:
            raise ClusterError('recovery operation/configuration does not match resume')
        if flow.get('fingerprint') != op.fingerprint or flow.get('step') in ('completed', 'aborted'):
            raise ClusterError('recovery operation/configuration does not match resume')
        return flow
    if op.state.get('phase') != 'ready' or op.state.get('maintenance'):
        raise ClusterError('finish the recorded operation before recovery', 'LOCK_CONFLICT')
    original = capture(op.cluster, list(claims(current).values()))
    expected = {op.args.release + '-' + role for role in ('runtime', 'auth', 'frontend')}
    if current.get('solver', {}).get('enabled'):
        expected.add(op.args.release + '-ortools-solver')
    if {item['name'] for item in original['deployments']} != expected:
        raise ClusterError('restore or rollback requires all managed workloads; repair missing resources first')
    flow = {'action': action, 'fingerprint': op.fingerprint, 'step': 'prepared', 'original': original,
            'values': copy.deepcopy(current), 'images': copy.deepcopy(op.images),
            'version': op.state['releaseVersion'], 'chartVersion': op.state['chartVersion'],
            'identity': copy.deepcopy(op.state['identity']), 'claimUids': copy.deepcopy(op.state['claimUids'])}
    if backup_group is not None:
        flow['backupGroup'] = backup_group
    op.state['recovery'] = flow
    op.persist(action + '-prepared')
    return flow


def _advance(op, flow, step, phase):
    flow['step'] = step
    op.persist(phase + '-' + step)


def _stop(op, flow):
    from manual_maintenance import stop
    if flow['step'] in ('prepared', 'stopping'):
        _advance(op, flow, 'stopping', 'recovery')
        stop(op, flow['original'])
        _advance(op, flow, 'stopped', 'recovery')


def _helm(op, values, images, version, original):
    from cce_cli import write_private
    target = op.state_dir / 'application-chart'
    shutil.copytree(op.root / 'deploy/chart', target, dirs_exist_ok=True)
    metadata = load_yaml(target / 'Chart.yaml')
    metadata['appVersion'] = version
    write_private(target / 'Chart.yaml', yaml.safe_dump(metadata))
    # Apply recorded replica counts to rendered objects without rewriting templates.
    renderer = op.state_dir / 'replica-renderer'
    counts = {d['name']: d['replicas'] for d in original['deployments']}
    import sys
    script = ('#!' + sys.executable + '\nimport sys,yaml\n'
              + 'counts = ' + repr(counts) + '\n'
              + 'objects = list(yaml.safe_load_all(sys.stdin))\n'
              + 'for obj in objects:\n'
              + '    if obj and obj.get("kind") == "Deployment":\n'
              + '        name = obj["metadata"]["name"]\n'
              + '        if name not in counts: raise ValueError("unrecorded workload")\n'
              + '        obj["spec"]["replicas"] = counts[name]\n'
              + 'yaml.safe_dump_all(objects, sys.stdout)\n')
    write_private(renderer, script)
    renderer.chmod(0o700)
    merged = copy.deepcopy(values)
    merged['maintenanceGate'] = 'closed'
    config, mapping = op.state_dir / 'recovery-values.yaml', op.state_dir / 'recovery-images.yaml'
    write_private(config, yaml.safe_dump(merged))
    write_private(mapping, yaml.safe_dump(images))
    op.cluster.helm_apply(target, [str(config), str(mapping)], 'upgrade',
                          {'namespace': op.args.namespace, 'context': op.args.context, 'postRenderer': str(renderer)})


def _verify_open(op, flow, values, *, open_access=True):
    from manual_maintenance import restart
    original = copy.deepcopy(flow['original'])
    original['claims'] = list(claims(values).values())
    # Helm retains resource UIDs; replacement must never silently reopen access.
    Quiesce(op.cluster).close_all(original)
    Quiesce(op.cluster).assert_closed(original, allow_partial=True)
    previous = op.values
    op.values = values
    try:
        restart(op, original, check_revision=False, open_access=open_access)
    except (Exception, KeyboardInterrupt):
        Quiesce(op.cluster).close_all(original)
        raise
    finally:
        op.values = previous


def _rollback_images(op, previous, current):
    before, after = set(previous['servicesBefore']), set(previous['servicesAfter'])
    actual = {d['metadata']['name'] for d in Quiesce(op.cluster).list_resources('deployments')}
    if actual != after or not before <= after:
        raise ClusterError('managed service set differs from the upgrade record')
    containers = {'backend': 'backend', 'mcp': 'backend', 'jiuwenbox': 'jiuwenbox',
                  'auth-server': 'auth-server', 'frontend': 'frontend', 'ortools-solver': 'ortools-solver'}
    images = copy.deepcopy(op.images)
    selected = {}
    for deployment in before:
        old = previous['images'].get(deployment)
        live = op.cluster.get('deployment', deployment)
        if not old or set(old) != {c['name'] for c in live['spec']['template']['spec']['containers']}:
            raise ClusterError('previous image record is incomplete')
        for name, reference in old.items():
            image_id = containers.get(name)
            if not image_id or '@sha256:' not in reference:
                raise ClusterError('previous image references are inconsistent')
            if image_id in selected and selected[image_id] != reference:
                raise ClusterError('previous image references are inconsistent')
            selected[image_id] = reference
    images['global']['resolvedImages'].update(selected)
    return images


def _validate_previous_backup(op, previous):
    obj = op.cluster.get('configmap', previous['backupGroup'], optional=True)
    if not obj:
        raise ClusterError('previous backup record is unavailable')
    labels = obj.get('metadata', {}).get('labels', {})
    if (labels.get('app.kubernetes.io/instance') != op.args.release or
            labels.get('consumer.cce/backup-group') != 'true'):
        raise ClusterError('previous backup record ownership differs')
    try:
        record = json.loads(obj['data']['backup.json'])
    except (KeyError, ValueError, TypeError) as exc:
        raise ClusterError('previous backup record is unreadable') from exc
    expected = {'groupName': previous['backupGroup'], 'release': op.args.release,
                'namespace': op.args.namespace,
                'clusterUID': op.cluster.get('namespace', 'kube-system', namespace='')['metadata']['uid'],
                'namespaceUID': op.cluster.get('namespace', op.args.namespace, namespace='')['metadata']['uid']}
    if not isinstance(record, dict) or any(record.get(k) != v for k, v in expected.items()):
        raise ClusterError('previous backup record belongs to another installation')
    metadata = record.get('metadata', {})
    version, chart, images = (metadata.get('releaseVersion'), metadata.get('chartVersion'),
                              metadata.get('previousImages'))
    if (version != previous['releaseVersion'] or chart != previous['chartVersion'] or
            images != previous['images']):
        raise ClusterError('previous backup record does not match the recorded application')


def _rollback(op, current):
    from cce_cli import write_private
    previous = op.state.get('previousApplication')
    if not previous or not previous.get('backupGroup'):
        raise ClusterError('previous application and backup record are required')
    _validate_previous_backup(op, previous)
    flow = op.state.get('recovery') if op.args.resume else None
    target = flow['targetImages'] if flow else _rollback_images(op, previous, current)
    if not op.args.resume:
        nodes = op.cluster.preflight(op.values, op.release)
        original_path, original_images = op.images_path, op.images
        op.images_path = op.state_dir / 'rollback-images.yaml'
        write_private(op.images_path, yaml.safe_dump(target))
        op.images = target
        try:
            for node in nodes['nodes']:
                for image_id in target['global']['resolvedImages']:
                    op.task('checks', {'action': 'pull', 'imageId': image_id, 'nodeName': node,
                                       'command': ['/bin/sh', '-c', 'exit 0']})
        finally:
            op.images_path, op.images = original_path, original_images
    flow = _start(op, current, 'rollback')
    flow.setdefault('targetImages', target)
    flow.setdefault('targetVersion', previous['releaseVersion'])
    op.persist('rollback-' + flow['step'])
    backup = _snapshot(op, flow['values'], 'rollback')
    save_materials(op, backup)
    _stop(op, flow)
    if flow['step'] == 'stopped':
        _assert_stopped(op, claims(flow['values']), flow['original'])
        _create_backup(op, backup)
        _advance(op, flow, 'backed-up', 'rollback')
    if flow['step'] == 'backed-up':
        _assert_stopped(op, claims(flow['values']), flow['original'])
        backup.assert_sources()
        _advance(op, flow, 'applying', 'rollback')
    if flow['step'] == 'applying':
        if op.args.resume:
            live = installed_values(op)
            if live.get('global', {}).get('resolvedImages') == flow['targetImages']['global']['resolvedImages']:
                _advance(op, flow, 'applied', 'rollback')
        if flow['step'] == 'applying':
            _assert_stopped(op, claims(flow['values']), flow['original'])
            Quiesce(op.cluster).close_all(flow['original'])
            _helm(op, flow['values'], flow['targetImages'], flow['targetVersion'], flow['original'])
            _advance(op, flow, 'applied', 'rollback')
    _advance(op, flow, 'opening', 'rollback')
    try:
        _verify_open(op, flow, flow['values'])
        backup.mark_success(action='rollback')
    except (Exception, KeyboardInterrupt):
        Quiesce(op.cluster).close_all(flow['original'])
        raise
    op.state['previousApplication'] = {'releaseVersion': flow['version'], 'chartVersion': flow['chartVersion'],
        'images': flow['original']['images'], 'servicesBefore': sorted(flow['original']['images']),
        'servicesAfter': sorted(flow['original']['images']), 'backupGroup': backup.group_name,
        'backupRecord': str(backup.path)}
    output = op.state_dir / 'recovery-images.yaml'
    if str(output) not in op.result['artifacts']:
        op.result['artifacts'].append(str(output))
    flow['step'] = 'completed'
    try:
        op.persist('ready', releaseVersion=flow['targetVersion'], images=flow['targetImages'])
    except (Exception, KeyboardInterrupt):
        Quiesce(op.cluster).close_all(flow['original'])
        raise
    op.result['releaseVersion'] = flow['targetVersion']
    op.result.setdefault('warnings', []).extend(backup.cleanup())


def _record(op):
    if op.args.resume:
        flow = op.state.get('recovery', {})
        if (op.state.get('operationId') != op.args.operation_id or flow.get('action') != 'restore'
                or flow.get('fingerprint') != op.fingerprint):
            raise ClusterError('recovery operation/configuration does not match resume')
        group = flow.get('backupGroup')
    else:
        group = op.args.backup_group
    if not isinstance(group, str) or len(group) > 63 or not SAFE_NAME.fullmatch(group):
        raise ClusterError('valid backup group is required for restore', 'CONFIG_INVALID')
    index = op.cluster.get('configmap', group)
    labels = index.get('metadata', {}).get('labels', {})
    if (labels.get('app.kubernetes.io/instance') != op.args.release or
            labels.get('consumer.cce/backup-group') != 'true'):
        raise ClusterError('backup index ownership differs')
    stored = json.loads(index['data']['backup.json'])
    identity = {'release': op.args.release, 'namespace': op.args.namespace,
                'groupName': group,
                'clusterUID': op.cluster.get('namespace', 'kube-system', namespace='')['metadata']['uid'],
                'namespaceUID': op.cluster.get('namespace', op.args.namespace, namespace='')['metadata']['uid']}
    if not isinstance(stored, dict) or any(stored.get(key) != value for key, value in identity.items()):
        raise ClusterError('backup record belongs to another installation')
    if stored.get('status') not in ('ready', 'succeeded') or stored.get('cleanup', {}).get('startedAt'):
        raise ClusterError('backup group is incomplete or being cleaned')
    if stored.get('restoring') not in (None, False, op.args.operation_id):
        raise ClusterError('backup group is used by another restore')
    return stored


def _protect(op, record, enabled):
    obj = op.cluster.get('configmap', record['groupName'])
    stored = json.loads(obj['data']['backup.json'])
    if stored.get('restoring') not in (None, False, op.args.operation_id):
        raise ClusterError('snapshot group protection changed')
    if stored.get('cleanup', {}).get('startedAt'):
        raise ClusterError('snapshot group cleanup has started')
    stored['restoring'] = op.args.operation_id if enabled else False
    obj['data']['backup.json'] = json.dumps(stored)
    op.cluster.assert_lock()
    op.cluster.kubectl('replace', '-f', '-', input_text=json.dumps(obj))


def _quantity_bytes(value):
    match = re.fullmatch(r'([0-9]+(?:\.[0-9]+)?)([KMGTPE]i|[kKMGTPE]|[eE][+-]?[0-9]+)?', str(value))
    if not match:
        raise ClusterError('storage quantity is invalid')
    number, suffix = Decimal(match[1]), match[2] or ''
    if suffix.endswith('i'):
        return number * (1024 ** ('KMGTPE'.index(suffix[0]) + 1))
    if suffix.startswith(('e', 'E')) and len(suffix) > 1:
        return number * Decimal(10) ** int(suffix[1:])
    return number * (1000 ** ('KMGTPE'.index(suffix.upper()) + 1) if suffix else 1)


def _restore_claims(op, record, current, expected=None):
    data = claims(op.values)
    if set(data) != set(record['sources']) or set(data) != set(record['snapshots']):
        raise ClusterError('restore requires every member of one snapshot group')
    identities = {}
    for role, name in data.items():
        source, saved = record['sources'][role], record['snapshots'][role]
        if name in claims(current).values() or name == source['pvcName']:
            raise ClusterError('restore requires new PVCs')
        old_pvc = op.cluster.get('pvc', source['pvcName'])
        old_pv = op.cluster.get('pv', source['pvName'], namespace='')
        if old_pvc['metadata']['uid'] != source['pvcUID'] or old_pv['metadata']['uid'] != source['pvUID']:
            raise ClusterError('backup source volume identity changed')
        if (old_pvc['spec'].get('volumeName') != source['pvName'] or
                old_pv['spec'].get('csi', {}).get('volumeHandle') != source['volumeHandle']):
            raise ClusterError('backup source volume identity changed')
        pvc = op.cluster.get('pvc', name)
        spec = pvc['spec']
        if pvc.get('status', {}).get('phase') != 'Bound' or spec.get('volumeMode', 'Filesystem') != 'Filesystem':
            raise ClusterError('restore PVC must be Bound with Filesystem mode')
        ref = spec.get('dataSource') or spec.get('dataSourceRef', {})
        if ref.get('name') != saved['name'] or ref.get('kind') != 'VolumeSnapshot':
            raise ClusterError('restore PVC snapshot source differs')
        if (ref.get('apiGroup') != 'snapshot.storage.k8s.io'
                or ref.get('namespace', op.args.namespace) != op.args.namespace):
            raise ClusterError('restore PVC snapshot source differs')
        snap = op.cluster.get(SNAPSHOTS, saved['name'])
        status = snap.get('status', {})
        content = op.cluster.get(CONTENTS, saved['contentName'], namespace='')
        cstatus, cspec = content.get('status', {}), content['spec']
        cref = cspec.get('volumeSnapshotRef', {})
        if snap['metadata']['uid'] != saved['uid'] or content['metadata']['uid'] != saved['contentUID']:
            raise ClusterError('restore snapshot identity or readiness differs')
        if status.get('readyToUse') is not True or cstatus.get('readyToUse') is not True:
            raise ClusterError('restore snapshot identity or readiness differs')
        if status.get('error') or cstatus.get('error') or saved.get('readyToUse') is not True:
            raise ClusterError('restore snapshot identity or readiness differs')
        if (snap['metadata'].get('labels', {}).get('app.kubernetes.io/instance') != op.args.release or
                snap['metadata'].get('annotations', {}).get('consumer.cce/operation-id') != record['operationId']):
            raise ClusterError('restore snapshot identity or readiness differs')
        if (status.get('boundVolumeSnapshotContentName') != saved['contentName'] or
                cstatus.get('snapshotHandle') != saved['snapshotHandle'] or cref.get('uid') != saved['uid']):
            raise ClusterError('restore snapshot identity or readiness differs')
        if cref.get('name') != saved['name'] or cref.get('namespace') != op.args.namespace:
            raise ClusterError('restore snapshot identity or readiness differs')
        if (cspec.get('driver') != source['driver'] or
                cspec.get('source', {}).get('volumeHandle') != source['volumeHandle'] or
                snap['spec'].get('source', {}).get('persistentVolumeClaimName') != source['pvcName']):
            raise ClusterError('restore snapshot identity or readiness differs')
        if snap['metadata'].get('deletionTimestamp') or content['metadata'].get('deletionTimestamp'):
            raise ClusterError('restore snapshot identity or readiness differs')
        pv = op.cluster.get('pv', spec['volumeName'], namespace='')
        claim_ref, csi = pv['spec'].get('claimRef', {}), pv['spec'].get('csi', {})
        if (claim_ref.get('uid') != pvc['metadata']['uid'] or claim_ref.get('name') != name or
                claim_ref.get('namespace') != op.args.namespace):
            raise ClusterError('restore PV identity or driver differs')
        if (csi.get('driver') != source['driver'] or not csi.get('volumeHandle')
                or csi.get('volumeHandle') == source['volumeHandle']):
            raise ClusterError('restore PV identity or driver differs')
        # Compare storage quantities through the existing Kubernetes resource parser.
        size = status.get('restoreSize') or cstatus.get('restoreSize')
        if size is None or min(_quantity_bytes(pvc['status']['capacity']['storage']),
                               _quantity_bytes(pv['spec']['capacity']['storage'])) < _quantity_bytes(size):
            raise ClusterError('restore PVC capacity is below snapshot restore size')
        identities[name] = pvc['metadata']['uid']
    if len(set(data.values())) != len(data) or len(set(identities.values())) != len(data):
        raise ClusterError('restore requires independent PVCs for all components')
    if expected is not None and expected != identities:
        raise ClusterError('restore PVC UID changed during resume')
    return identities


def _failback(op, flow, record):
    """Persist each compensation step so a second interruption is recoverable."""
    from manual_maintenance import stop
    q = Quiesce(op.cluster)
    q.close_all(flow['original'])
    if flow['step'] == 'reverting-stop':
        if 'failbackOriginal' not in flow:
            original = copy.deepcopy(flow['original'])
            original.pop('runtimeShutdown', None)
            for item in original['deployments']:
                current = op.cluster.get('deployment', item['name'])
                if current['metadata']['uid'] != item['uid']:
                    raise ClusterError('workload changed before data failback')
                item['replicas'] = current['spec'].get('replicas', 1)
            original['claims'] = list(claims(op.values).values())
            flow['failbackOriginal'] = original
            op.persist('restore-reverting-stop')
        stop(op, flow['failbackOriginal'])
        op.cluster.assert_claims_idle(list(claims(op.values).values()))
        _advance(op, flow, 'reverting-apply', 'restore')
    if flow['step'] == 'reverting-apply':
        _helm(op, flow['values'], flow['images'], flow['version'], flow['original'])
        _advance(op, flow, 'reverting-verify', 'restore')
    if flow['step'] == 'reverting-verify':
        _verify_open(op, flow, flow['values'], open_access=False)
        op.state['identity'] = copy.deepcopy(flow['identity'])
        op.state['claimUids'] = copy.deepcopy(flow['claimUids'])
        _advance(op, flow, 'reverting-open', 'restore')
    if flow['step'] == 'reverting-open':
        _verify_open(op, flow, flow['values'], open_access=False)
        for service in flow['original']['services']:
            q.patch_selector(service, service['selector'])
        _protect(op, record, False)
        flow['step'] = 'aborted'
        op.persist('ready')


def _restore(op, current):
    from cce_cli import write_private
    record = _record(op)
    existing = op.state.get('recovery') if op.args.resume else None
    old_values = existing['values'] if existing else current
    identities = _restore_claims(op, record, old_values, existing.get('newClaimUids') if existing else None)
    normalized = copy.deepcopy(op.values)
    for role, name in claims(old_values).items():
        normalized[SECTIONS[role]]['persistence']['existingClaim'] = name
    baseline = copy.deepcopy(old_values)
    baseline.get('global', {}).pop('resolvedImages', None)
    baseline.pop('maintenanceGate', None)
    if normalized != baseline:
        raise ClusterError('restore changes may only replace PVC names')
    if not existing:
        op.cluster.preflight(op.values, op.release)
        Quiesce(op.cluster).assert_exclusive_controllers(list(claims(op.values).values()), [])
        op.cluster.assert_claims_idle(list(claims(op.values).values()))
    if existing:
        for name, uid in existing['claimUids'].items():
            if op.cluster.get('pvc', name)['metadata']['uid'] != uid:
                raise ClusterError('original PVC identity changed during restore')
    flow = _start(op, old_values, 'restore', backup_group=record['groupName'])
    flow.setdefault('newClaimUids', identities)
    flow.setdefault('backupGroup', record['groupName'])
    if flow['backupGroup'] != record['groupName']:
        raise ClusterError('restore group changed during resume')
    op.persist('restore-' + flow['step'])
    _protect(op, record, True)
    if flow['step'].startswith('reverting-'):
        try:
            _failback(op, flow, record)
        except (Exception, KeyboardInterrupt):
            Quiesce(op.cluster).close_all(flow['original'])
            raise
        raise ClusterError('restore failed; original deployment has been recovered', 'RESTORE_FAILED')
    try:
        _stop(op, flow)
        if flow['step'] in ('stopped', 'checked'):
            _assert_stopped(op, claims(old_values), flow['original'])
            Quiesce(op.cluster).assert_exclusive_controllers(list(claims(op.values).values()), [])
            op.cluster.assert_claims_idle(list(claims(op.values).values()))
        if flow['step'] == 'stopped':
            for role in claims(op.values):
                op.maintenance('initialize', role)
            op.cluster.assert_claims_idle(list(claims(op.values).values()))
            _advance(op, flow, 'checked', 'restore')
        if flow['step'] == 'checked':
            _advance(op, flow, 'applying', 'restore')
        if flow['step'] == 'applying':
            if op.args.resume:
                live = installed_values(op)
                if claims(live) == claims(op.values):
                    _advance(op, flow, 'applied', 'restore')
                else:
                    _assert_stopped(op, claims(old_values), flow['original'])
        if flow['step'] == 'applying':
            Quiesce(op.cluster).close_all(flow['original'])
            _helm(op, op.values, flow['images'], flow['version'], flow['original'])
            _advance(op, flow, 'applied', 'restore')
        _verify_open(op, flow, op.values, open_access=False)
        _advance(op, flow, 'verified', 'restore')
        for role, name in claims(op.values).items():
            op.state['identity'][role + 'Claim'] = name
        op.state['claimUids'] = identities
        output = op.state_dir / 'restored-values.yaml'
        write_private(output, yaml.safe_dump(op.values))
        op.result['artifacts'].append(str(output))
        _advance(op, flow, 'opening', 'restore')
        for service in flow['original']['services']:
            Quiesce(op.cluster).patch_selector(service, service['selector'])
        _protect(op, record, False)
        flow['step'] = 'completed'
        op.persist('ready')
    except (Exception, KeyboardInterrupt) as exc:
        if (isinstance(exc, (KeyboardInterrupt, subprocess.TimeoutExpired))
                or getattr(exc, 'code', None) in ('TIMEOUT', 'LOCK_CONFLICT')):
            raise
        op.cluster.assert_lock()
        q = Quiesce(op.cluster)
        q.close_all(flow['original'])
        if flow['step'] not in ('stopped', 'checked', 'applying', 'applied', 'verified', 'opening'):
            raise
        if flow['step'] in ('stopped', 'checked'):
            op.cluster.assert_claims_idle(list(claims(op.values).values()))
        _advance(op, flow, 'reverting-stop', 'restore')
        try:
            _failback(op, flow, record)
        except (Exception, KeyboardInterrupt):
            q.close_all(flow['original'])
            raise
        raise


def run_recovery(op):
    from cce_cli import get_state
    with op.cluster.lease(op.args.lock_holder):
        op.state = get_state(op.cluster, op.args.release) or {}
        current = installed_values(op)
        if not op.args.resume and op.args.action != 'restore':
            declared = copy.deepcopy(current)
            declared.get('global', {}).pop('resolvedImages', None)
            declared.pop('maintenanceGate', None)
            if declared != op.values:
                raise ClusterError('operation requires the installed deployment configuration')
        if op.state.get('chartVersion') != op.release.get('chartVersion'):
            raise ClusterError('recovery requires the currently installed Chart version')
        if not op.state.get('releaseVersion'):
            raise ClusterError('installed application record is required')
        if op.state.get('maintenance') and op.args.action != 'backup':
            raise ClusterError('manual maintenance is active', 'LOCK_CONFLICT')
        if not op.args.resume:
            for name in claims(current).values():
                if op.cluster.get('pvc', name)['metadata']['uid'] != op.state.get('claimUids', {}).get(name):
                    raise ClusterError('installed PVC identity differs')
            if op.images['global']['resolvedImages'] != current.get('global', {}).get('resolvedImages'):
                raise ClusterError('recovery requires the current installed image mapping')
        if op.args.action != 'restore' and claims(op.values) != claims(current):
            raise ClusterError('backup and rollback must retain current PVCs')
        if op.args.action == 'backup':
            _backup(op)
        elif op.args.action == 'rollback':
            _rollback(op, current)
        else:
            _restore(op, current)
