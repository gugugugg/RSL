"""Collect complete run_native.py native outputs. Check the actual run identities before archiving."""
import argparse
import json
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile
from run_native import HERE, PAIRED, read

FILES = {'candidate.rsbp', 'scenario.json', 'profile-check.json', 'execution.json', 'gametest.xml',
         'tick-usage.json', 'tick-progress.jsonl', 'observations.json', 'report.json', 'site.json',
         'failure.json', 'reservation.json', 'native-started.json', 'installation.json', 'history.rsev'}


def subset(row, *keys):
    return {k: row[k] for k in keys if k in row}


def capture(archive, original, folder):
    directory, = (folder/'runs').glob('run-*')
    name = original['id']
    prefix = 'runs/'+name+'/'
    profile = read(directory/'profile.json')['profileId']
    profile_path = 'profiles/'+profile+'.json'
    if profile_path not in archive.namelist():
        archive.write(directory/'profile.json', profile_path)
    site = read(directory/'site.json')
    metadata = read(folder/'compile.json')
    row = subset(original, 'id','project','test','rebind','siteOnly')
    row.update(subset(metadata,'compilerBuild','minecraft','loader','revision'))
    row.update(profileId=profile, site=site['status'], runId=directory.name)
    if (folder/'test.json').is_file():
        row['testParameters']=read(folder/'test.json')
    plan = read(directory/'scenario.json')
    row['specId'] = plan['specId']
    if row.get('siteOnly'):
        rejection = read(folder/'run.json')
        row['rejection'] = subset(rejection, 'status','code')
        row['simulatedGt'] = rejection['budget']['counts']['SIMULATION']
        if rejection['status'] != 'ERROR' or rejection['code'] != 'SITE_FAIL' or row['simulatedGt'] != 0:
            raise ValueError((name,'Missing zero-tick site rejection',row))
        if site['status'] != 'FAIL' or (directory/'observations.json').is_file():
            raise ValueError((name, 'Expected an installation conflict', row))
    else:
        report = read(directory/'report.json')
        raw = read(directory/'observations.json')
        for key in ('profileId','specId','runId'):
            if not (row[key] == report[key] == raw[key]):
                raise ValueError((name,key,row[key],report.get(key),raw.get(key)))
        subject = report.get('candidateId') or report.get('fixtureId')
        if subject != (raw.get('candidateId') or raw.get('fixtureId')):
            raise ValueError((name,'Subject differs between report and observations'))
        row.update(subset(report,'candidateId','fixtureId','designId','status','measurementOnly','complete'))
        row['diagnostics'] = [d['code'] for d in report['diagnostics']]
        if report.get('teardown'):
            row['cleanupReview'] = report['teardown']
        row.update(subset(raw,'advancedGt','maxGt'))
        row['trials'] = [dict(id=t['id'],warmup=t['warmup'],duration=t['duration'],
                              events=len(t['events']),samples=len(t['samples'])) for t in raw['trials']]
    for file in sorted([*directory.glob('*'), *directory.glob('trials/*/*/*')]):
        if file.name in FILES and file.is_file():
            archive.write(file, prefix + file.relative_to(directory).as_posix())
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('sources', nargs='+', type=Path)
    args = parser.parse_args()
    originals = {row['id']: row for row in read(HERE/'summary.json')}
    folders = {}
    for source in args.sources:
        for name,result in read(source/'results.json').items():
            if name in folders or not result['matches']:
                raise ValueError((source, name, result))
            folders[name] = source/name
    for other,(first,_) in PAIRED.items():
        if other in folders and first in folders:
            def blueprint(name):
                path, = (folders[name]/'runs').glob('run-*/candidate.rsbp')
                return path.read_bytes()
            if blueprint(other) != blueprint(first):
                raise ValueError((first,other,'Different candidate bytes'))
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with ZipFile(args.out,'x',compression=ZIP_DEFLATED) as archive:
        summary = [capture(archive,originals[name],folders[name]) for name in originals if name in folders]
        archive.writestr('summary.json',json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
    print('Collected', len(summary), 'cases,', sum(bool(r.get('siteOnly')) for r in summary),
          'pre-installation refusals')


if __name__ == '__main__':
    main()
