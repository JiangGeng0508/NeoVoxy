"""Validate the control matrix and describe observed handler order without hiding log errors."""
import argparse
import hashlib
import json
import re
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
REPORT = ROOT / 'build/reports/sable-udp'


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def summarize(name, with_voxy, udp):
    work = REPORT / f'game-{name}'
    result = json.loads((work / 'result.json').read_text())
    source = json.loads((work / 'source-world.json').read_text())
    trace_path = work / 'packet-trace.jsonl'
    entries = [json.loads(line) for line in trace_path.read_text().splitlines()]
    log_path = REPORT / f'{name}.log'
    log = log_path.read_text(encoding='utf-8-sig')
    assert result['state'] == 'passed' and not (work / 'failed.txt').exists(), name
    assert result['voxyPresent'] == with_voxy == ('voxy' in result['loadedMods']), name
    assert source['withVoxy'] == with_voxy and source['sableUdpDisabled'] != udp, name
    if not with_voxy:
        paths = [p.replace('\\', '/').lower() for p in source['classpath']]
        assert not any(p.endswith('/classes/java/main') or p.endswith('/resources/main') for p in paths), name
        assert all('sableUdpProbe%%' in part for part in source['modClasses'].split(';')), name
    assert [e['sequence'] for e in entries] == list(range(len(entries))), name
    starts = [e for e in entries if e['event'] == 'ClientboundStartTrackingSubLevelPacket:before']
    finalized = [e for e in entries if e['event'] == 'ClientboundFinalizeSubLevelPacket:after']
    removed = [e for e in entries if e['event'] == 'ClientboundStopTrackingSubLevelPacket:after']
    snapshots = [e for e in entries if e['event'] == 'snapshot']
    missing = [e for e in snapshots if not e['present']]
    assert len(starts) == len(finalized) == len(removed) == result['rounds'] == 3, name
    assert all(e['present'] for e in finalized) and not any(e['present'] for e in removed), name
    assert len(snapshots) == result['snapshotCount'] and len(missing) == result['missingSnapshots'], name
    assert {e['mode'] for e in snapshots} == ({'UDP'} if udp else {'TCP'}), name
    errors = [line for line in log.splitlines() if re.search(r'/(?:ERROR|FATAL)\]', line)]
    expected_error = 'Received a sub-level movement packet for a non-existent sub-level'
    assert len(errors) == len(missing) and all(expected_error in line for line in errors), errors
    if not udp:
        assert not missing, name
    for marker in ['SABLE_UDP_PROBE PASS', 'All dimensions are saved', 'Stopping!', 'BUILD SUCCESSFUL']:
        assert marker in log, (name, marker)
    details = []
    for entry in missing:
        next_start = next((s for s in starts if s['plot'] == entry['plot'] and s['sequence'] > entry['sequence']), None)
        details.append({'snapshot': entry, 'nextStart': next_start,
                        'msBeforeNextStart': None if next_start is None else (next_start['nanos'] - entry['nanos']) / 1e6})
    return {'result': result, 'sourceWorld': source, 'handlerEvents': len(entries),
            'missingDetails': details, 'strictLogPassed': not errors, 'errors': errors,
            'traceSha256': sha(trace_path), 'logSha256': sha(log_path), 'normalSaveAndExit': True}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--control-udp', default='control-udp-3')
    parser.add_argument('--voxy-udp', default='voxy-udp-1')
    parser.add_argument('--control-tcp', default='control-tcp-1')
    args = parser.parse_args()
    matrix = [(args.control_udp, False, True), (args.voxy_udp, True, True), (args.control_tcp, False, False)]
    assert len({name for name, _, _ in matrix}) == 3
    assert all(re.fullmatch(r'[A-Za-z0-9_-]+', name) for name, _, _ in matrix)
    profiles = {name: summarize(name, with_voxy, udp) for name, with_voxy, udp in matrix}
    baseline = profiles[args.control_udp]
    assert baseline['result']['missingSnapshots'] > 0, 'No-Voxy reproduction is required'
    assert baseline['missingDetails'][0]['snapshot']['sequence'] < baseline['missingDetails'][0]['nextStart']['sequence']
    assert len({v['sourceWorld']['levelDatSha256'] for v in profiles.values()}) == 1
    previous_path = ROOT / 'build/reports/sable-loading/verification.json'
    previous = json.loads(previous_path.read_text(encoding='utf-8'))
    checked = 0
    for relative, expected in previous['sourcesSha256'].items():
        if relative.replace('\\', '/').startswith('src/') or relative in ('build.gradle', 'settings.gradle', 'gradle.properties'):
            assert sha(ROOT / relative) == expected, relative
            checked += 1
    artifacts = {}
    for name, previous_artifact in previous['artifacts'].items():
        path = ROOT / 'build/libs' / name
        assert sha(path) == previous_artifact['sha256'], name
        with zipfile.ZipFile(path) as jar:
            assert not any('sableudp' in n.lower() or 'sable-udp-probe' in n.lower() for n in jar.namelist())
        artifacts[name] = previous_artifact
    sources = sorted((ROOT / 'scripts/sable-udp-probe').rglob('*')) + [ROOT / 'scripts/sable-udp-probe.gradle']
    report = {
        'conclusion': 'Sable 2.0.5 can handle a UDP snapshot before its TCP creation bundle even with Voxy absent.',
        'scope': 'Local integrated server, Sable/Create/Sodium, three structure lifecycles per profile; not Internet frequency or a runtime fix.',
        'profiles': profiles, 'productionSourceFilesUnchanged': checked,
        'commands': [
            '.\\gradlew.bat runClient --offline --console=plain -I scripts/sable-udp-probe.gradle '
            + f'-PsableUdpId={name}' + (' -PsableUdpWithVoxy=true' if with_voxy else '')
            + (' -PsableUdpDisable=true' if not udp else '') for name, with_voxy, udp in matrix],
        'previousVerificationSha256': sha(previous_path), 'artifactsUnchanged': artifacts,
        'probeSourcesSha256': {str(p.relative_to(ROOT)): sha(p) for p in sources if p.is_file()},
    }
    (REPORT / 'verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({name: {'snapshots': p['result']['snapshotCount'], 'missing': p['result']['missingSnapshots'],
                             'strictLogPassed': p['strictLogPassed']} for name, p in profiles.items()}, indent=2))


if __name__ == '__main__':
    main()
