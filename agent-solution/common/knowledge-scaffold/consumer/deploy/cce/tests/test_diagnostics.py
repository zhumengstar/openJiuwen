"""Synthetic log export and chat maintenance guards."""
import contextlib
import json
from types import SimpleNamespace
from unittest.mock import Mock
import zipfile

import pytest

from cluster import ClusterError
from diagnostics import run_logs, run_chat


def test_logs_keep_previous_and_report_partial_failure(tmp_path, monkeypatch):
    q = Mock()
    resources = {'deployments': [{'metadata': {'uid': 'deployment-id', 'name': 'demo-runtime', 'annotations': {
        'meta.helm.sh/release-name': 'demo', 'meta.helm.sh/release-namespace': 'demo'}}}],
                 'replicasets': [{'metadata': {'uid': 'replica-id', 'ownerReferences': [{'uid': 'deployment-id'}]}}],
                 'pods': [{'metadata': {'name': 'demo-pod', 'ownerReferences': [{'uid': 'replica-id'}]},
                           'spec': {'containers': [{'name': 'backend'}, {'name': 'mcp'}]},
                           'status': {'containerStatuses': [{'name': 'backend', 'restartCount': 1}]}}]}
    q.list_resources.side_effect = resources.__getitem__
    monkeypatch.setattr('diagnostics.Quiesce', lambda _: q)
    cluster = Mock(release="demo", namespace="demo")

    def request(*args):
        if args[0] == 'exec':
            return SimpleNamespace(stdout='null')
        if args[3] == 'mcp':
            raise ClusterError('synthetic failure')
        return SimpleNamespace(stdout='synthetic output')
    cluster.kubectl.side_effect = request
    result = {}
    run_logs(cluster, SimpleNamespace(since='2h', state_dir=str(tmp_path), operation_id='logs-demo'), result)
    assert result.get('artifacts')
    path = result.get('artifacts')[0]
    with zipfile.ZipFile(path) as archive:
        assert 'demo-pod/backend/previous.log' in archive.namelist()
        assert json.loads(archive.read('manifest.json'))['warnings']
    assert result.get('warnings')


def test_chat_rejects_manual_stop_without_opening_connection(monkeypatch):
    monkeypatch.setattr('cce_cli.get_state', lambda *a: {'phase': 'ready', 'maintenance': {'phase': 'stopped'}})
    cluster = Mock(release="demo", namespace="demo")
    cluster.lease.return_value = contextlib.nullcontext()
    with pytest.raises(ClusterError, match='ready'):
        run_chat(cluster, SimpleNamespace(lock_holder=None, release='demo'), {})
