"""Recorded stop-state handling with synthetic resources."""
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from cluster import ClusterError
from manual_maintenance import restart


def test_restart_preserves_stopped_services_and_checks_running_ones(monkeypatch):
    q = Mock()
    q.revision.return_value = 1
    monkeypatch.setattr('manual_maintenance.Quiesce', lambda _: q)
    cluster = Mock(timeout=1, unsafe=True)
    op = SimpleNamespace(cluster=cluster, args=SimpleNamespace(release='demo'), values={}, result={})
    original = {'helmRevision': 1, 'claims': ['runtime-data', 'auth-data'],
                'deployments': [{'name': 'demo-auth', 'uid': 'auth-id', 'replicas': 1},
                                {'name': 'demo-runtime', 'uid': 'runtime-id', 'replicas': 0}],
                'services': [{'name': 'demo-web', 'selector': {'app.kubernetes.io/component': 'frontend'}}]}
    cluster.verify.side_effect = ClusterError('unhealthy')
    with pytest.raises(ClusterError, match='unhealthy'):
        restart(op, original)
    cluster.assert_data_mounts.assert_called_once_with(original['claims'], components={'auth'})
    cluster.verify.assert_called_once_with({}, components={'auth'})
    q.patch_selector.assert_not_called()
    cluster.verify.side_effect = None
    restart(op, original)
    q.scale.assert_any_call(original['deployments'][1], 0)
    q.scale.assert_any_call(original['deployments'][0], 1)
    q.patch_selector.assert_called_once_with(original['services'][0], original['services'][0]['selector'])
    assert op.result['warnings']
