"""Check archived build runs, the real Sable probe, and the probe-free distribution."""
import argparse
import hashlib
import json
import re
import subprocess
import xml.etree.ElementTree as ET
import zipfile
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
REPORT = ROOT / 'build/reports/sable-loading'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def suite(profile):
    log = REPORT / f'{profile}-build.log'
    assert 'BUILD SUCCESSFUL' in log.read_text(encoding='utf-8-sig'), profile
    status = json.loads((REPORT / f'{profile}-run.json').read_text(encoding='utf-8-sig'))
    assert status['state'] == 'passed', status
    assert status['gpuRequested'] == (profile == 'gpu'), status
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    files = sorted((REPORT / f'{profile}-xml').glob('TEST-*.xml'))
    assert files, profile
    for xml in files:
        attrs = ET.parse(xml).getroot().attrib
        for key in totals:
            totals[key] += int(attrs.get(key, 0))
    assert totals['tests'] == 380, totals
    assert totals['failures'] == totals['errors'] == 0, totals
    assert totals['skipped'] == (40 if profile == 'cpu' else 0), totals
    return totals | {'status': status, 'logSha256': sha(log),
                     'xmlSha256': {p.name: sha(p) for p in files}}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--game', required=True, help='Fresh sableSmokeId used for the accepted game run')
    args = parser.parse_args()
    assert re.fullmatch(r'[A-Za-z0-9_-]+', args.game)
    game = REPORT / f'game-{args.game}'
    log = REPORT / f'game-{args.game}.log'
    text = log.read_text(encoding='utf-8-sig')
    result = json.loads((game / 'sable-loading-pass.json').read_text())
    world = json.loads((game / 'source-world.json').read_text())
    network_option = ' -PsableSmokeDisableUdp=true' if world['sableUdpDisabled'] else ''
    assert not (game / 'sable-loading-failed.txt').exists()
    assert result['state'] == 'passed' and result['naturalLightDirty'] is True, result
    assert result['peakTickets'] > 4 and 0 < result['peakRequests'] <= 4, result
    assert not re.search(r'/(?:ERROR|FATAL)\]', text), 'Game log has ERROR/FATAL'
    for marker in ['SABLE_LOADING_SMOKE PASS', 'All dimensions are saved', 'Instance shutdown', 'BUILD SUCCESSFUL']:
        assert marker in text, marker
    report = {
        'date': datetime.now(timezone.utc).isoformat(),
        'baseCommit': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip(),
        'version': '0.2.20-beta+neoforge',
        'tests': {profile: suite(profile) for profile in ('cpu', 'gpu')},
        'game': {'path': str(game.relative_to(ROOT)), 'result': result, 'logSha256': sha(log),
                 'sourceWorld': world,
                 'parentLoading': 'native forceload; Sable COMMAND_FORCED structure owner',
                 'errors': 0, 'normalSaveAndExit': True},
        'commands': [
            f'.\\gradlew.bat runClient --offline --console=plain -I scripts/sable-loading-smoke.gradle -PsableSmokeId={args.game}{network_option}',
            '.\\gradlew.bat build --offline --console=plain',
            '.\\gradlew.bat build --offline --console=plain -PverifyGpu=true',
            f'python scripts/sable-loading-smoke/verify.py --game {args.game}',
        ],
    }
    # Preserve the default-network scenario's functional result and its failed strict-log check.
    previous = REPORT / 'game-eighth'
    previous_log = REPORT / 'game-eighth.log'
    previous_text = previous_log.read_text(encoding='utf-8-sig')
    errors = [line for line in previous_text.splitlines() if re.search(r'/(?:ERROR|FATAL)\]', line)]
    report['defaultUdpRun'] = {
        'path': str(previous.relative_to(ROOT)),
        'result': json.loads((previous / 'sable-loading-pass.json').read_text()),
        'logSha256': sha(previous_log), 'errors': errors, 'strictLogPassed': not errors,
        'limitation': 'Movement packet for non-existent sub-level; cause not isolated against a no-Voxy baseline.',
    }
    gpu_log = (REPORT / 'gpu-build.log').read_text(encoding='utf-8-sig')
    report['gpuEnvironment'] = [json.loads(line) for line in re.findall(r'GPU_ENV (\{[^\r\n]+\})', gpu_log)]
    sources = sorted(p for folder in ('src', 'scripts') for p in (ROOT / folder).rglob('*')
                     if p.is_file() and p.suffix in {'.java', '.glsl', '.comp', '.frag', '.vert', '.json', '.toml', '.gradle', '.py', '.ps1'})
    sources += [ROOT / name for name in ('build.gradle', 'settings.gradle', 'gradle.properties')]
    report['sourcesSha256'] = {str(p.relative_to(ROOT)): sha(p) for p in sources}
    report['artifacts'] = {}
    artifacts = sorted((ROOT / 'build/libs').glob('*.jar'))
    assert artifacts
    for artifact in artifacts:
        with zipfile.ZipFile(artifact) as jar:
            names = jar.namelist()
            probes = ['SableLoadingSmoke', 'ModelLodBenchmark', 'SectionSnapshotCheck', 'NetworkStress', '/audit/', 'GpuTestContext']
            assert not any(probe in name for name in names for probe in probes), artifact
            classes = ROOT / 'build/classes/java/main'
            for path in classes.rglob('*.class'):
                name = path.relative_to(classes).as_posix()
                assert jar.read(name) == path.read_bytes(), name
            for language in ('en_us', 'zh_cn'):
                name = f'assets/voxy/lang/{language}.json'
                assert jar.read(name) == (ROOT / 'src/main/resources' / name).read_bytes(), name
        report['artifacts'][artifact.name] = {'sha256': sha(artifact), 'bytes': artifact.stat().st_size,
                                            'productionClassesMatch': True, 'testProbesAbsent': True}
    (REPORT / 'verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({'tests': {k: {n: v[n] for n in ('tests', 'failures', 'errors', 'skipped')} for k, v in report['tests'].items()},
                      'game': result, 'artifacts': report['artifacts']}, indent=2))


if __name__ == '__main__':
    main()
