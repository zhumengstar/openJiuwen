"""Remove owned application resources while preserving storage and backup records."""
import json
from pathlib import Path

from cluster import ClusterError
from quiesce import Quiesce, TRAFFIC


def run_uninstall(cluster, args, result):
    from cce_cli import get_state, write_private
    with cluster.lease(args.lock_holder):
        state = get_state(cluster, args.release) or {}
        flow = state.get('uninstall')
        if (state.get('maintenance')
                or state.get('recovery', {}).get('step') not in (None, 'completed', 'aborted')
                or state.get('phase') not in (None, 'ready', 'uninstalling')):
            raise ClusterError('finish the active operation before uninstall', 'LOCK_CONFLICT')
        if flow and flow.get('operationId') != args.operation_id:
            raise ClusterError('resume the recorded uninstall operation', 'LOCK_CONFLICT')
        if flow and not args.resume:
            raise ClusterError('uninstall is incomplete; use resume with the same operation-id')
        q = Quiesce(cluster)
        resources = {kind: q.list_resources(kind) for kind in ('deployments', 'services', 'ingresses', 'jobs')}
        suffixes = ('runtime', 'auth', 'frontend', 'ortools-solver', 'backend', 'mcp', 'data-proxy')
        expected = {args.release + '-' + suffix for suffix in suffixes}
        deployments = {d['metadata']['uid'] for d in resources['deployments']}
        replica_sets = q.list_resources('replicasets')
        replica_ids = set()
        for replica in replica_sets:
            refs = replica['metadata'].get('ownerReferences', [])
            if any(ref.get('uid') in deployments or (
                    state.get('identity') and ref.get('kind') == 'Deployment' and ref.get('name') in expected
                    and replica.get('spec', {}).get('template', {}).get('metadata', {}).get('labels', {}).get(
                        'app.kubernetes.io/instance') == args.release) for ref in refs):
                replica_ids.add(replica['metadata']['uid'])
            else:
                raise ClusterError('unconfirmed ReplicaSet ownership: ' + replica['metadata']['name'])
        jobs = {j['metadata']['uid'] for j in resources['jobs']}
        pods = q.list_resources('pods')
        for pod in pods:
            if not any(ref.get('uid') in replica_ids | jobs for ref in pod['metadata'].get('ownerReferences', [])):
                raise ClusterError('unconfirmed Pod ownership: ' + pod['metadata']['name'])
        for kind, items in resources.items():
            for item in items:
                meta = item['metadata']
                annotations = meta.get('annotations', {})
                if kind == 'jobs':
                    if (not annotations.get('consumer.cce/operation-id')
                            or not meta['name'].startswith(args.release + '-')):
                        raise ClusterError('unconfirmed task ownership: ' + meta['name'])
                    if not any(c.get('type') in ('Complete', 'Failed') and c.get('status') == 'True'
                               for c in item.get('status', {}).get('conditions', [])):
                        raise ClusterError('maintenance task still active: ' + meta['name'])
                elif (annotations.get('meta.helm.sh/release-name') != args.release or
                      annotations.get('meta.helm.sh/release-namespace') != args.namespace or
                      meta['name'] not in expected | {args.release, args.release + '-mcp'}):
                    raise ClusterError('unconfirmed application resource ownership: ' + meta['name'])
        flow = flow or {'operationId': args.operation_id, 'resources': {kind: {
            i['metadata']['name']: i['metadata']['uid'] for i in items} for kind, items in resources.items()}}
        for kind, items in resources.items():
            for item in items:
                if flow['resources'].get(kind, {}).get(item['metadata']['name']) != item['metadata']['uid']:
                    raise ClusterError('resource identity changed during uninstall')
        flow.setdefault('replicasets', {r['metadata']['name']: r['metadata']['uid'] for r in replica_sets})
        flow.setdefault('pods', {p['metadata']['name']: p['metadata']['uid'] for p in pods})
        state.update(phase='uninstalling', operationId=args.operation_id, uninstall=flow)
        cluster.assert_lock()
        cluster.apply({'apiVersion': 'v1', 'kind': 'ConfigMap', 'metadata': {
            'name': args.release + '-cce-state', 'namespace': args.namespace,
            'labels': {'app.kubernetes.io/instance': args.release, 'consumer.cce/state': 'true'}},
            'data': {'state.json': json.dumps(state)}})
        record = Path(args.state_dir) / args.operation_id / 'state.json'
        write_private(record, json.dumps(state))
        for item in resources['services']:
            selector = item.get('spec', {}).get('selector')
            if selector:
                q.patch_selector({'name': item['metadata']['name'], 'uid': item['metadata']['uid']},
                                  {**selector, TRAFFIC: 'closed'})
        for item in resources['deployments']:
            q.scale({'name': item['metadata']['name'], 'uid': item['metadata']['uid']}, 0)
        for replica in replica_sets:
            meta = replica['metadata']
            if flow['replicasets'].get(meta['name']) != meta['uid']:
                raise ClusterError('ReplicaSet identity changed during uninstall')
            cluster.assert_lock()
            cluster.kubectl('delete', 'replicaset', meta['name'], '--wait=true', f'--timeout={cluster.timeout}s')
        for job in resources['jobs']:
            cluster.assert_lock()
            cluster.kubectl('delete', 'job', job['metadata']['name'], '--wait=true', f'--timeout={cluster.timeout}s')
        cluster.wait_pods_gone(q.selector, args.namespace, cluster.timeout)
        cluster.assert_lock()
        if cluster.release_identity(args.namespace, args.release, optional=True):
            cluster.helm('uninstall', args.release, '-n', args.namespace, '--wait', f'--timeout={cluster.timeout}s')
        for kind in ('deployments', 'services', 'ingresses', 'jobs'):
            for item in q.list_resources(kind):
                meta = item['metadata']
                if flow['resources'][kind].get(meta['name']) != meta['uid']:
                    raise ClusterError('unconfirmed residual resource: ' + meta['name'])
                cluster.assert_lock()
                cluster.kubectl('delete', kind, meta['name'], '--wait=true', f'--timeout={cluster.timeout}s')
            if q.list_resources(kind):
                raise ClusterError('application resources remain after uninstall')
        cluster.wait_pods_gone(q.selector, args.namespace, cluster.timeout)
        cluster.assert_lock()
        cluster.kubectl('delete', 'configmap', args.release + '-cce-state', '--ignore-not-found=true')
        state['phase'] = 'uninstalled'
        write_private(record, json.dumps(state))
        result.update(phase='uninstalled', artifacts=[str(record)])
