"""Uninstall keeps storage and refuses foreign or active resources."""
import contextlib
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from cluster import ClusterError
from uninstall import run_uninstall


def test_uninstall_guards_ownership_and_preserves_data_on_retry(tmp_path, monkeypatch):
    q = Mock()
    q.list_resources.return_value = []
    monkeypatch.setattr('uninstall.Quiesce', lambda _: q)
    cluster = Mock(unsafe=True, timeout=1)
    cluster.lease.return_value = contextlib.nullcontext()
    cluster.release_identity.return_value = None
    args = SimpleNamespace(lock_holder=None, release='demo', namespace='demo', operation_id='remove-demo',
                           state_dir=str(tmp_path), resume=None)
    monkeypatch.setattr('cce_cli.get_state', lambda *a: {'phase': 'deploying'})
    with pytest.raises(ClusterError, match='active operation'):
        run_uninstall(cluster, args, {})
    monkeypatch.setattr('cce_cli.get_state', lambda *a: {'phase': 'ready'})

    def list_resources(kind):
        return [{'metadata': {'name': 'foreign', 'uid': 'foreign-id'}}] if kind == 'services' else []

    q.list_resources.side_effect = list_resources
    with pytest.raises(ClusterError, match='ownership'):
        run_uninstall(cluster, args, {})
    cluster.apply.assert_not_called()
    cluster.kubectl.assert_not_called()
    q.list_resources.side_effect = None
    monkeypatch.setattr('cce_cli.get_state', lambda *a: None)
    result = {}
    run_uninstall(cluster, args, result)
    deletions = [call.args for call in cluster.kubectl.call_args_list]
    assert deletions and all(call[:3] == ('delete', 'configmap', 'demo-cce-state') for call in deletions)
    assert result.get('phase') == 'uninstalled'
    cluster.helm.assert_not_called()
