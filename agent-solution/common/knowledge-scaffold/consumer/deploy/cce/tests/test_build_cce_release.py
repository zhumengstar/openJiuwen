# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Real metadata and packaging, with synthetic Docker image builds."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import textwrap

import pytest
import yaml

ENTRYPOINT = Path(__file__).resolve().parents[2] / 'build_cce_release.sh'


def program(path, body):
    path.write_text(f'#!{sys.executable}\n' + textwrap.dedent(body))
    path.chmod(0o755)


@pytest.fixture
def release(tmp_path, monkeypatch):
    deploy = tmp_path / 'repo/consumer/deploy'
    shutil.copytree(ENTRYPOINT.parent / 'cce', deploy / 'cce',
                    ignore=shutil.ignore_patterns('tests', '__pycache__'))
    script = Path(shutil.copy2(ENTRYPOINT, deploy)).resolve()
    script.chmod(0o755)
    for name in ('LICENSE', 'NOTICE'):
        (tmp_path / 'repo' / name).write_text('Synthetic notice\n')
    (deploy / 'opsctl-lib').mkdir()
    shutil.copy2(ENTRYPOINT.parent / 'opsctl-lib/synthetic_chat.py', deploy / 'opsctl-lib/synthetic_chat.py')
    (deploy / 'build_jiuwenbox.sh').write_text('exit 0\n')
    tools = tmp_path / 'bin'
    tools.mkdir()
    shutil.copy2(Path(__file__).with_name('image_fixtures.py'), tools)
    program(tools / 'docker', '''
        import json, pathlib, sys
        from image_fixtures import docker_save
        args = sys.argv[1:]
        state = pathlib.Path(__file__).with_name('platform')
        if args[:2] == ['buildx', 'build']:
            state.write_text(args[args.index('--platform') + 1])
        if args[0] == 'save':
            docker_save(args[args.index('-o') + 1], args[-1], arch=state.read_text().split('/')[1])
    ''')
    monkeypatch.setenv('PATH', str(tools) + os.pathsep + os.environ['PATH'])
    output = tmp_path / 'out'

    def build(*extra):
        return subprocess.run([str(script), '--version', '1.2.3',
                               '--arch', 'arm64', '--output-dir', str(output), *extra],
                              capture_output=True, text=True, timeout=30)
    return build, output, tools


def verify_bundle(output, version='1.2.3'):
    bundle = output.parent / 'extracted' / f'consumer-cce-{version}-arm64'
    archive = output / (bundle.name + '.tar.gz')
    assert list(output.iterdir()) == [archive]
    with tarfile.open(archive) as saved:
        assert f'{bundle.name}/release.yaml' in saved.getnames()
        saved.extractall(bundle.parent, filter='data')
    checked = set()
    for line in (bundle / 'checksums.sha256').read_text().splitlines():
        checksum, name = line.split('  ', 1)
        assert hashlib.sha256((bundle / name).read_bytes()).hexdigest() == checksum
        checked.add(name)
    actual = {path.relative_to(bundle).as_posix() for path in bundle.rglob('*') if path.is_file()}
    assert checked == actual - {'checksums.sha256'}
    chart = yaml.safe_load((bundle / 'deploy/chart/Chart.yaml').read_text())
    assert chart['annotations']['consumer.cce/platform'] == 'linux-arm64'
    return bundle, yaml.safe_load((bundle / 'release.yaml').read_text())


@pytest.mark.parametrize('version', ['1.2.3', '0.26.10.0'])
def test_build_real_package(release, version):
    build, output, _ = release
    chart_file = output.parent / 'repo/consumer/deploy/cce/chart/Chart.yaml'
    chart = yaml.safe_load(chart_file.read_text())
    chart['version'] = '2.0.0'
    chart_file.write_text(yaml.safe_dump(chart))
    original_chart = chart_file.read_bytes()
    result = build('--cpu-level', 'v2', '--version', version)
    assert result.returncode == 0, result.stderr
    bundle, metadata = verify_bundle(output, version)
    assert chart_file.read_bytes() == original_chart
    packaged_chart = yaml.safe_load((bundle / 'deploy/chart/Chart.yaml').read_text())
    assert packaged_chart['version'] == '2.0.0'
    assert packaged_chart['appVersion'] == version
    assert metadata['releaseVersion'] == version
    assert metadata['chartVersion'] == '2.0.0'
    assert (bundle / 'deploy/lib/synthetic_chat.py').read_bytes() == (
        ENTRYPOINT.parent / 'opsctl-lib/synthetic_chat.py').read_bytes()
    assert set(metadata['images']) == {'backend', 'frontend', 'auth-server', 'jiuwenbox', 'opsctl-runtime'}
    for image in metadata['images'].values():
        assert image['platform'] == 'linux/arm64'
        with tarfile.open(bundle / image['archive']) as archive:
            config = archive.extractfile('config.json').read()
        assert image['configDigest'] == 'sha256:' + hashlib.sha256(config).hexdigest()
        assert json.loads(config)['architecture'] == 'arm64'


@pytest.mark.parametrize('override', [False, True])
def test_chart_version_rejects_four_parts_and_cli_override(release, override):
    build, output, _ = release
    chart_file = output.parent / 'repo/consumer/deploy/cce/chart/Chart.yaml'
    chart = yaml.safe_load(chart_file.read_text())
    chart['version'] = '0.26.10.0'
    chart_file.write_text(yaml.safe_dump(chart))
    result = build('--chart-version', '2.0.0') if override else build()
    assert result.returncode != 0
    expected = 'unknown option: --chart-version' if override else 'Chart.yaml version must be a semantic version'
    assert expected in result.stderr
    assert not output.exists() or not list(output.iterdir())
