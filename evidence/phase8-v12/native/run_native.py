"""Replay native records, compile fixture projects or start fresh isolated runs with an RSL distribution."""
import argparse
import json
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
PAIRED = {'islands02': ('islands01','Aligned'), 'east01': ('west01','West')}


def read(path):
    return json.loads(path.read_text('utf-8-sig'))


def save(path, value):
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + '\n', 'utf-8')


def invoke(kit, folder, name, *args):
    command = [str(kit/'rsl.bat' if os.name == 'nt' else kit/'rsl'), *map(str, args), '--json']
    data = folder/(name+'.json')
    env = dict(os.environ, RSL_HOME=str(kit), RSL_LIBRARY=str(kit/'library'), RSL_STATE_HOME=str(folder/'state'))
    with data.open('wb') as out, (folder/(name+'.log')).open('wb') as err:
        process = subprocess.run(command, cwd=folder, env=env, stdout=out, stderr=err)
    if not data.stat().st_size:
        raise RuntimeError(f'{name} exited with {process.returncode}, see {folder}/{name}.log')
    return read(data)


def extract(archive, member, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    with archive.open(member) as source, destination.open('wb') as output:
        shutil.copyfileobj(source, output)


def run_one(mode, kit, root, row, archive):
    folder = root/row['id']
    folder.mkdir()
    if mode == 'replay':
        record = folder/'record'
        prefix = 'runs/'+row['id']+'/'
        for member in archive.namelist():
            if member.startswith(prefix):
                destination = (record/member[len(prefix):]).resolve()
                if not destination.is_relative_to(record):
                    raise ValueError(member)
                extract(archive, member, destination)
        extract(archive, 'profiles/'+row['profileId']+'.json', record/'profile.json')
        if not (record/'observations.json').exists():
            if row.get('siteOnly') and (record/'site.json').is_file():
                return dict(site=read(record/'site.json').get('status'), record='site.json')
            raise RuntimeError('No raw observations for '+row['id'])
        return invoke(kit, folder, 'replay', 'test', '--report', record/'report.json', '--blueprint', record/'candidate.rsbp')
    project = folder/'project'
    shutil.copytree(HERE/'projects'/row['project'], project)
    extract(archive, 'profiles/'+row['profileId']+'.json', project/'profiles/lab-fabric.json')
    base = ['compile', '--project', project]
    options = ['--test',row['test']]
    if row.get('testParameters'):
        parameters = dict(row['testParameters'])
        if 'prior' in parameters and (root/'unknown01/runs').exists():
            original = next((root/'unknown01/runs').glob('run-*/site.json'))
            parameters['prior'] = read(original)['unknown'][0]['id']
        save(folder/'test.json', parameters)
        options.extend(['--testParameters','@'+str(folder/'test.json')])
    result = invoke(kit, folder, 'compile', *base, *options, '--out', folder/'built')
    if 'rebind' in row and result.get('specId'):
        params = folder/'parameters.json'
        save(params, row['rebind'])
        previous = result['specId']
        result = invoke(kit, folder, 'rebind', *base, '--spec', folder/'built/scenario.json',
                        '--parameters', '@'+str(params), '--out', folder/'rebound')
        if result.get('specId') != previous:
            raise RuntimeError('Frozen test did not remain bound to the original specification')
    if mode == 'compile' or not result.get('specId'):
        return result
    candidate = result.get('candidateId') or result['fixtureId']
    if row['id'] in PAIRED:
        reference, first = PAIRED[row['id']]
        original = root/reference/'built/candidate.rsbp'
        if original.is_file():
            candidate = original
        else:
            previous = invoke(kit, folder, 'baseline', *base, '--test', first, '--out', folder/'baseline')
            candidate = previous['candidateId']
    verdict = invoke(kit, folder, 'run', 'test', '--project', project, '--blueprint', candidate,
                     '--spec', result['specId'], '--results', folder/'runs', '--offline')
    if row.get('siteOnly'):
        site = next((folder/'runs').glob('run-*/site.json'))
        return dict(site=read(site)['status'], record='site.json', runId=site.parent.name,
                    rejection={k:verdict.get(k) for k in ('status','code')},
                    simulatedGt=verdict.get('budget',{}).get('counts',{}).get('SIMULATION'))
    return read(Path(verdict['report'])) if verdict.get('report') else verdict


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['replay', 'compile', 'native'])
    parser.add_argument('--kit', type=Path, required=True)
    parser.add_argument('--records', type=Path, default=HERE/'records.zip')
    parser.add_argument('--out', type=Path, required=True, help='A new directory for the selected records')
    parser.add_argument('cases', nargs='*', help='Run IDs from summary.json, default all')
    args = parser.parse_intermixed_args()
    with zipfile.ZipFile(args.records) as archive:
        index = json.loads(archive.read('summary.json')) if 'summary.json' in archive.namelist() else read(HERE/'summary.json')
    rows = {row['id']: row for row in index}
    selected = args.cases or list(rows)
    if unknown := set(selected)-set(rows):
        parser.error('Unknown IDs '+str(sorted(unknown)))
    if args.mode == 'native':
        for other,(reference,_) in PAIRED.items():
            if other in selected and reference in selected and selected.index(reference)>selected.index(other):
                selected.remove(reference)
                selected.insert(selected.index(other),reference)
    if args.mode == 'native' and any('prior' in rows[name].get('testParameters',{}) for name in selected):
        selected = [name for name in selected if name != 'unknown01']
        first = next(i for i,name in enumerate(selected) if 'prior' in rows[name].get('testParameters',{}))
        selected.insert(first, 'unknown01')
    root = args.out.resolve()
    root.mkdir(parents=True)
    results = {}
    failed = []
    with zipfile.ZipFile(args.records) as archive:
        for name in selected:
            row = rows[name]
            try:
                value = run_one(args.mode, args.kit.resolve(), root, row, archive)
                expected = row.get('compileCode', 'STATIC_OK') if args.mode == 'compile' else row.get('status')
                actual = value.get('code') if 'compileCode' in row else value.get('status')
                if row.get('siteOnly') and args.mode != 'compile':
                    expected, actual = row['site'], value['site']
                different = expected != actual
                if args.mode == 'native' and row.get('siteOnly'):
                    different |= value['rejection'] != dict(status='ERROR',code='SITE_FAIL') or value['simulatedGt'] != 0
                if args.mode == 'replay' and not row.get('siteOnly'):
                    for field in ('candidateId', 'fixtureId', 'specId', 'runId', 'measurementOnly'):
                        different |= value.get(field) != row.get(field)
                    different |= value.get('teardown', []) != row.get('cleanupReview', [])
                if args.mode in ('replay','native') and not row.get('siteOnly'):
                    different |= [d['code'] for d in value.get('diagnostics', [])] != row['diagnostics']
                    different |= value.get('measurementOnly') != row.get('measurementOnly')
                    different |= [r['status'] for r in value.get('teardown',[])] != [r['status'] for r in row.get('cleanupReview',[])]
                if expected is None:
                    different |= value.get('measurementOnly') is not True
                results[name] = dict(expected=expected, actual=actual, matches=not different)
                if args.mode == 'native':
                    results[name].update({key:value[key] for key in ('runId','candidateId','fixtureId','specId','measurementOnly','rejection','simulatedGt') if key in value})
                    results[name]['diagnostics'] = [d['code'] for d in value.get('diagnostics', [])]
            except Exception as error:
                different = True
                results[name] = dict(error=str(error), matches=False)
            if different:
                failed.append(name)
            save(root/'results.json', results)
            print(name, results[name], flush=True)
    return int(bool(failed))


if __name__ == '__main__':
    sys.exit(main())
