"""Verify the repaired handler path, full builds and distribution; preserve investigation evidence."""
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
REPORT = ROOT / 'build/reports/sable-udp-fix'
UDP = ROOT / 'build/reports/sable-udp'
LOADING = ROOT / 'build/reports/sable-loading'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_json(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def strict_log(path, markers):
    text = path.read_text(encoding='utf-8-sig')
    errors = [line for line in text.splitlines() if re.search(r'/(?:ERROR|FATAL)\]', line)]
    assert not errors, (path, errors)
    for marker in markers + ['All dimensions are saved', 'Stopping!', 'Instance shutdown', 'BUILD SUCCESSFUL']:
        assert marker in text, (path, marker)
    return {'path': path.relative_to(ROOT).as_posix(), 'sha256': sha(path),
            'errors': 0, 'normalSaveAndExit': True}


def suite(profile):
    log = REPORT / f'{profile}-build.log'
    text = log.read_text(encoding='utf-8-sig')
    assert 'BUILD SUCCESSFUL' in text, profile
    status = read_json(REPORT / f'{profile}-run.json')
    assert status['state'] == 'passed' and status['gpuRequested'] == (profile == 'gpu'), status
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    files = sorted((REPORT / f'{profile}-xml').glob('TEST-*.xml'))
    assert files, profile
    for xml in files:
        attrs = ET.parse(xml).getroot().attrib
        for key in totals:
            totals[key] += int(attrs.get(key, 0))
    assert totals == dict(tests=388, failures=0, errors=0, skipped=40 if profile == 'cpu' else 0), totals
    inbox = [p for p in files if p.name.endswith('.SableSnapshotInboxTest.xml')]
    assert len(inbox) == 1 and int(ET.parse(inbox[0]).getroot().get('tests')) == 8
    return totals | {'status': status, 'logSha256': sha(log),
                     'xmlSha256': {p.name: sha(p) for p in files}}


def packets(name, udp, faults):
    work = UDP / f'game-{name}'
    result = read_json(work / 'result.json')
    source = read_json(work / 'source-world.json')
    trace_path = work / 'packet-trace.jsonl'
    events = [json.loads(line) for line in trace_path.read_text().splitlines()]
    assert result['state'] == 'passed' and not (work / 'failed.txt').exists(), name
    assert result['voxyPresent'] and 'voxy' in result['loadedMods'], name
    assert source['withVoxy'] and source['sableUdpDisabled'] != udp and source['faults'] == faults, name
    assert source['sable'] == '2.0.5', name
    assert [e['sequence'] for e in events] == list(range(len(events))), name
    starts = [e for e in events if e['event'] == 'ClientboundStartTrackingSubLevelPacket:before']
    finalized = [e for e in events if e['event'] == 'ClientboundFinalizeSubLevelPacket:after']
    removed = [e for e in events if e['event'] == 'ClientboundStopTrackingSubLevelPacket:after']
    snapshots = [e for e in events if e['event'] == 'snapshot']
    applied = [e for e in events if e['event'] == 'applied']
    assert len(starts) == len(finalized) == len(removed) == result['rounds'] == 3, name
    assert all(e['present'] for e in finalized + applied) and not any(e['present'] for e in removed), name
    assert len(snapshots) == result['snapshotCount'] and len(applied) == result['appliedSnapshots'] > 0, name
    assert sum(not e['present'] for e in snapshots) == result['missingSnapshots'], name
    assert {e['mode'] for e in snapshots + applied} == ({'UDP'} if udp else {'TCP'}), name
    assert result['inbox']['active'] == result['inbox']['pending'] == 0, name
    for start, final, stop in zip(starts, finalized, removed):
        assert start['plot'] == final['plot'] == stop['plot'], name
        assert start['sequence'] < final['sequence'] < stop['sequence'], name
        delivered = [e for e in applied if start['sequence'] < e['sequence'] < stop['sequence']]
        assert len(delivered) > 1 and all(e['plot'] == start['plot'] for e in delivered), name
        if udp:
            assert all(b['tick'] > a['tick'] for a, b in zip(delivered, delivered[1:])), name
        if faults:
            early = [e for e in events if e['event'] == 'injected'
                     and start['sequence'] < e['sequence'] < final['sequence']]
            assert len(early) == 2 and not any(e['present'] for e in early), name
            latest, older = early
            assert latest['tick'] == older['tick'] + 1, name
            replay = [e for e in delivered if e['tick'] == latest['tick']]
            assert len(replay) == 1 and replay[0]['sequence'] < final['sequence'], name
            assert not any(e['tick'] == older['tick'] for e in delivered), name
    if faults:
        assert result['faultChecks'] == 18 and result['inbox']['replayed'] == 3, name
        assert sum(e['event'] == 'injected' for e in events) == 18, name
        assert result['missingSnapshots'] >= 9 and result['inbox']['stale'] >= 9, name
    else:
        assert result['faultChecks'] == 0 and not any(e['event'] == 'injected' for e in events), name
    if not udp:
        assert result['missingSnapshots'] == 0 and len(applied) == len(snapshots), name
    return {'result': result, 'sourceWorld': source, 'traceSha256': sha(trace_path),
            'log': strict_log(UDP / f'{name}.log', ['SABLE_UDP_PROBE PASS'])}


def loading(name):
    game = LOADING / f'game-{name}'
    result = read_json(game / 'sable-loading-pass.json')
    source = read_json(game / 'source-world.json')
    assert not (game / 'sable-loading-failed.txt').exists()
    assert result['state'] == 'passed' and result['naturalLightDirty'] is True and result['ticks'] == 380
    assert result['peakTickets'] > 4 and 0 < result['peakRequests'] <= 4, result
    assert source['sableUdpDisabled'] is False, source
    return {'result': result, 'sourceWorld': source,
            'log': strict_log(LOADING / f'game-{name}.log', ['SABLE_LOADING_SMOKE PASS'])}


def artifacts():
    result = {}
    classes = ROOT / 'build/classes/java/main'
    resources = ROOT / 'build/resources/main'
    jars = sorted((ROOT / 'build/libs').glob('*.jar'))
    assert jars
    for path in jars:
        with zipfile.ZipFile(path) as jar:
            names = jar.namelist()
            forbidden = ['sableloadingsmoke', 'sableudpprobe', 'snapshotfaults', 'sable-udp-probe',
                         '/testing/', '/audit/', 'modellodbenchmark', 'sectionsnapshotcheck',
                         'networkstress', 'gputestcontext']
            assert not any(probe in n.lower() for n in names for probe in forbidden), path
            count = 0
            for base in (classes, resources):
                for file in base.rglob('*'):
                    if file.is_file():
                        name = file.relative_to(base).as_posix()
                        assert jar.read(name) == file.read_bytes(), (path, name)
                        count += 1
            for lang in ('en_us', 'zh_cn'):
                name = f'assets/voxy/lang/{lang}.json'
                assert jar.read(name) == (ROOT / 'src/main/resources' / name).read_bytes(), name
            assert 'me/cortex/voxy/client/compat/sable/SableSnapshotInbox.class' in names
        result[path.name] = {'sha256': sha(path), 'bytes': path.stat().st_size,
                             'productionEntriesChecked': count, 'testProbesAbsent': True}
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--faults', default='fixed-faults-2')
    parser.add_argument('--tcp', default='fixed-tcp-1')
    parser.add_argument('--loading', default='udp-fixed')
    args = parser.parse_args()
    assert all(re.fullmatch(r'[A-Za-z0-9_-]+', name) for name in vars(args).values())
    tests = {p: suite(p) for p in ('cpu', 'gpu')}
    profiles = {args.faults: packets(args.faults, True, True), args.tcp: packets(args.tcp, False, False)}
    smoke = loading(args.loading)
    assert len({p['sourceWorld']['levelDatSha256'] for p in [*profiles.values(), smoke]}) == 1
    # These gates may be UP-TO-DATE in the second build; require their actual success in the first.
    cpu_log = (REPORT / 'cpu-build.log').read_text(encoding='utf-8-sig')
    assert 'Mixin validation passed:' in cpu_log and 'Language keys OK:' in cpu_log
    gpu_log = (REPORT / 'gpu-build.log').read_text(encoding='utf-8-sig')
    gpu_env = [json.loads(line) for line in re.findall(r'GPU_ENV (\{[^\r\n]+\})', gpu_log)]
    assert gpu_env, 'GPU context evidence missing'
    sources = sorted(p for folder in ('src', 'scripts') for p in (ROOT / folder).rglob('*')
                     if p.is_file() and p.suffix in {'.java', '.glsl', '.comp', '.frag', '.vert', '.json', '.toml', '.gradle', '.py', '.ps1'})
    sources += [ROOT / name for name in ('build.gradle', 'settings.gradle', 'gradle.properties')]
    report = {
        'date': datetime.now(timezone.utc).isoformat(),
        'baseCommit': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip(),
        'scope': 'Sable 2.0.5 client compatibility: pending latest poses, creation tick floor, stale UDP rejection and world cleanup; wire format unchanged.',
        'limits': 'Integrated server only. No live dimension switch/reconnect or Internet loss test. Wire packets lack dimension/session/UUID, so packets first arriving after a switch cannot be fully identified.',
        'tests': tests, 'gpuEnvironment': gpu_env, 'profiles': profiles, 'loadingDefaultUdp': smoke,
        'historicalManifestsSha256': {p.relative_to(ROOT).as_posix(): sha(p) for p in
                                    [LOADING / 'verification.json', UDP / 'verification.json',
                                     ROOT / 'build/reports/upstream-fixes/verification.json']},
        'sourcesSha256': {p.relative_to(ROOT).as_posix(): sha(p) for p in sources},
        'artifacts': artifacts(),
        'commands': [
            '.\\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle '
            f'-PsableUdpId={args.faults} -PsableUdpWithVoxy=true -PsableUdpFaults=true',
            '.\\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle '
            f'-PsableUdpId={args.tcp} -PsableUdpWithVoxy=true -PsableUdpDisable=true',
            '.\\gradlew.bat runClient --offline --console=plain -I scripts/sable-loading-smoke.gradle '
            f'-PsableSmokeId={args.loading}',
            '.\\gradlew.bat build --offline --console=plain',
            '.\\gradlew.bat build --offline --console=plain -PverifyGpu=true',
            f'python scripts/sable-udp-probe/verify-fix.py --faults {args.faults} --tcp {args.tcp} --loading {args.loading}',
        ],
    }
    (REPORT / 'verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({'tests': {k: {n: v[n] for n in ('tests', 'failures', 'errors', 'skipped')} for k, v in tests.items()},
                      'profiles': {k: p['result'] for k, p in profiles.items()},
                      'loading': smoke['result'], 'artifacts': report['artifacts']}, indent=2))


if __name__ == '__main__':
    main()
