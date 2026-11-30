"""Recovery safety checks using synthetic records and resources."""
import json
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from cluster import ClusterError
from recovery import _backup, _rollback_images, save_materials, save_upgrade_materials


@pytest.fixture
def upgrade_materials(tmp_path):
    images = {'global': {'resolvedImages': {'backend': 'example.com/backend@sha256:' + '1' * 64}}}
    version = {'releaseVersion': '0.1.0', 'chartVersion': '0.1.0'}
    original = {'claims': ['runtime-demo', 'auth-demo'], 'helmRevision': 1,
                'deployments': [{'name': 'demo-runtime', 'replicas': 1}],
                'services': [{'name': 'demo-backend'}], 'images': images}
    missing_package = str(tmp_path / 'missing-old-package')
    op = SimpleNamespace(
        args=SimpleNamespace(action='upgrade'),
        state={'packagePath': missing_package, **version, 'upgrade': {
            'materials': {'values': {'global': {}}, 'images': images, 'packagePath': missing_package},
            'metadata': version, 'original': original}},
        state_dir=tmp_path / 'operation', result={'artifacts': []},
        root=tmp_path / 'new-package', release={'releaseVersion': '0.2.0'},
        values={}, images=images)
    return op, Mock(record={})


def test_upgrade_materials_accept_legacy_inventory_without_old_package(upgrade_materials):
    op, backup = upgrade_materials
    save_upgrade_materials(op, backup)
    path = op.state_dir / 'deployment/materials.json'
    inventory = json.loads(path.read_text())
    inventory.pop('schemaVersion')
    inventory.update(packagePath=op.state['packagePath'], packageChecksumsSha256='2' * 64)
    inventory['imageRetention']['confirmed'] = True
    path.write_text(json.dumps(inventory))
    save_upgrade_materials(op, backup)
    assert 'confirmed' not in json.loads(path.read_text())['imageRetention']


def test_upgrade_materials_reject_changed_records(upgrade_materials):
    op, backup = upgrade_materials
    save_upgrade_materials(op, backup)
    directory = op.state_dir / 'deployment'
    (directory / 'values.yaml').write_text('changed: true\n')
    with pytest.raises(ClusterError, match='materials changed'):
        save_upgrade_materials(op, backup)


@pytest.mark.parametrize('action', ['backup', 'rollback'])
def test_backup_and_rollback_materials_use_cluster_baseline(upgrade_materials, action):
    op, backup = upgrade_materials
    op.args.action = action
    original = op.state['upgrade']['original']
    op.state['maintenance'] = {'original': original}
    op.state['recovery'] = {'original': original, 'values': op.values, 'images': op.images,
                            'version': '0.1.0', 'chartVersion': '0.1.0'}
    save_materials(op, backup)
    op.state_dir = op.state_dir.parent / 'another-host'
    save_materials(op, backup)
    inventory = json.loads((op.state_dir / 'deployment/materials.json').read_text())
    assert inventory['applicationVersion']['releaseVersion'] == '0.1.0'
    assert 'packagePath' not in inventory and 'packageChecksumsSha256' not in inventory
    assert 'confirmed' not in inventory['imageRetention']
    assert backup.record['deploymentMaterials'] == str(op.state_dir / 'deployment/materials.json')


def test_restore_selects_cluster_backup_and_resumes_without_local_files(monkeypatch):
    from recovery import _record, _start
    cluster = Mock()
    record = {'groupName': 'backup-demo', 'release': 'demo', 'namespace': 'demo',
              'clusterUID': 'cluster-id', 'namespaceUID': 'namespace-id', 'status': 'succeeded'}

    def get(kind, name, **kwargs):
        if kind == 'configmap':
            return {'metadata': {'labels': {'app.kubernetes.io/instance': 'demo',
                                           'consumer.cce/backup-group': 'true'}},
                    'data': {'backup.json': json.dumps(record)}}
        return {'metadata': {'uid': 'cluster-id' if name == 'kube-system' else 'namespace-id'}}

    cluster.get.side_effect = get
    op = SimpleNamespace(cluster=cluster, args=SimpleNamespace(resume=None, backup_group='backup-demo',
        operation_id='restore-demo', release='demo', namespace='demo'), fingerprint='synthetic',
        state={'phase': 'ready', 'releaseVersion': '0.1.0', 'chartVersion': '0.1.0',
               'identity': {}, 'claimUids': {}}, images={}, values={}, persist=Mock())
    assert _record(op) == record
    monkeypatch.setattr('recovery.claims', lambda _: {})
    monkeypatch.setattr('manual_maintenance.capture', lambda *args: {
        'deployments': [{'name': 'demo-' + role} for role in ('runtime', 'auth', 'frontend')]})

    def persist(phase):
        assert op.state['recovery']['backupGroup'] == 'backup-demo'
        op.state.update(operationId='restore-demo', phase=phase)

    op.persist.side_effect = persist
    _start(op, {}, 'restore', backup_group=record['groupName'])
    op.args.resume, op.args.backup_group = 'restore-demo', None
    assert _record(op) == record
    record['clusterUID'] = 'other-cluster'
    with pytest.raises(ClusterError, match='another installation'):
        _record(op)
    op.state['recovery'].pop('backupGroup')
    with pytest.raises(ClusterError, match='backup group'):
        _record(op)


def test_restore_parameter_contract():
    from cce_cli import parse, OperationError
    assert parse(['restore', '--backup-group', 'backup-demo']).backup_group == 'backup-demo'
    assert parse(['restore', '--resume', 'restore-demo', '--operation-id', 'restore-demo']).backup_group is None
    for arguments in (['restore'], ['restore', '--resume', 'restore-demo', '--backup-group', 'backup-demo'],
                      ['backup', '--backup-group', 'backup-demo'], ['restore', '--backup-record', 'unused'],
                      ['backup', '--confirm-image-retention']):
        with pytest.raises(OperationError):
            parse(arguments)


def test_rollback_keeps_added_service_and_requires_backend_mcp_consistency(monkeypatch):
    old = 'example.com/backend@sha256:' + '1' * 64
    new = 'example.com/backend@sha256:' + '2' * 64
    solver = 'example.com/solver@sha256:' + '3' * 64
    q = Mock()
    q.list_resources.return_value = [{'metadata': {'name': n}} for n in ('runtime', 'solver')]
    monkeypatch.setattr('recovery.Quiesce', lambda _: q)
    cluster = Mock()
    cluster.get.return_value = {'spec': {'template': {'spec': {'containers': [{'name': 'backend'}, {'name': 'mcp'}]}}}}
    images = {'global': {'resolvedImages': {'backend': new, 'ortools-solver': solver}}}
    op = SimpleNamespace(cluster=cluster, images=images)
    previous = {'servicesBefore': ['runtime'], 'servicesAfter': ['runtime', 'solver'],
                'images': {'runtime': {'backend': old, 'mcp': old}}}
    assert _rollback_images(op, previous, {})['global']['resolvedImages'] == {'backend': old, 'ortools-solver': solver}
    previous['images']['runtime']['mcp'] = new
    with pytest.raises(ClusterError, match='inconsistent'):
        _rollback_images(op, previous, {})


def test_backup_requires_stopped_writers_and_never_restarts_them(monkeypatch):
    marker = {'operationId': 'demo', 'fingerprint': 'same', 'phase': 'stopped',
              'original': {'deployments': [{'name': 'runtime', 'uid': 'runtime-id'}]},
              'claimUids': {'runtime-data': 'runtime-id', 'auth-data': 'auth-id'}}
    cluster = Mock(unsafe=True)

    def get_claim(kind, name):
        return {'metadata': {'uid': name.replace('-data', '-id')}}

    cluster.get.side_effect = get_claim
    op = SimpleNamespace(args=SimpleNamespace(operation_id='demo', confirm_writes_stopped=True),
        state={}, fingerprint='same', cluster=cluster,
        values={'consumer': {'persistence': {'existingClaim': 'runtime-data'}},
                'sharedAuth': {'persistence': {'existingClaim': 'auth-data'}}}, persist=Mock())
    with pytest.raises(ClusterError, match='manual stop'):
        _backup(op)
    op.state['maintenance'] = marker
    q = Mock(unsafe=True)
    q.list_resources.return_value = [{'metadata': {'name': 'runtime', 'uid': 'runtime-id'}, 'spec': {'replicas': 1}}]
    monkeypatch.setattr('recovery.Quiesce', lambda _: q)
    with pytest.raises(ClusterError, match='stopped'):
        _backup(op)
    cluster.assert_claims_idle.assert_not_called()
    q.list_resources.return_value[0]['spec']['replicas'] = 0
    backup = Mock()
    monkeypatch.setattr('recovery._snapshot', lambda *a: backup)
    create = Mock(side_effect=ClusterError('synthetic snapshot failure'))
    monkeypatch.setattr('recovery._create_backup', create)
    with pytest.raises(ClusterError):
        _backup(op)
    backup.mark_success.assert_not_called()
    assert marker['phase'] == 'stopped'
    create.side_effect = None
    _backup(op)
    backup.mark_success.assert_called_once_with(action='backup')
    assert marker['phase'] == 'stopped'
    cluster.helm_apply.assert_not_called()


def test_restore_rejects_original_volume_before_stopping():
    from recovery import _restore_claims
    values = {'consumer': {'persistence': {'existingClaim': 'runtime-data'}},
              'sharedAuth': {'persistence': {'existingClaim': 'auth-data'}}}
    op = SimpleNamespace(values=values, cluster=Mock())
    record = {'sources': {'runtime': {'pvcName': 'runtime-data'}, 'auth': {}},
              'snapshots': {'runtime': {}, 'auth': {}}}
    with pytest.raises(ClusterError, match='new PVCs'):
        _restore_claims(op, record, values)
    op.cluster.get.assert_not_called()


def test_previous_backup_matches_installation_without_querying_old_snapshots():
    from recovery import _validate_previous_backup
    previous = {'backupGroup': 'demo-backup', 'releaseVersion': '1.0.0', 'chartVersion': '1.0.0', 'images': {}}
    record = {'groupName': 'demo-backup', 'release': 'demo', 'namespace': 'demo',
              'clusterUID': 'cluster-id', 'namespaceUID': 'namespace-id',
              'metadata': {'releaseVersion': '1.0.0', 'chartVersion': '1.0.0', 'previousImages': {}},
              'cleanup': {'complete': True}}
    cluster = Mock()

    def get(kind, name, **kwargs):
        if kind == 'configmap':
            return {'metadata': {'labels': {'app.kubernetes.io/instance': 'demo', 'consumer.cce/backup-group': 'true'}},
                    'data': {'backup.json': json.dumps(record)}}
        assert kind == 'namespace'
        return {'metadata': {'uid': 'cluster-id' if name == 'kube-system' else 'namespace-id'}}
    cluster.get.side_effect = get
    op = SimpleNamespace(cluster=cluster, args=SimpleNamespace(namespace='demo', release='demo'))
    _validate_previous_backup(op, previous)
    for key, value in [('namespace', 'other'), ('metadata', {})]:
        before, record[key] = record[key], value
        with pytest.raises(ClusterError):
            _validate_previous_backup(op, previous)
        record[key] = before
