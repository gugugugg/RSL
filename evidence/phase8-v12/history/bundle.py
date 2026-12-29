"""Reopen the packaged raw runs and recompute comparisons and farm statistics offline."""
from kit import HERE, Kit, parser, read, save
from pathlib import Path
from zipfile import ZipFile
import gzip
import json
import re
import struct


def weather(bundle, folder):
    """Read the two TAG_Byte flags in a closed test world's minecraft/weather.dat."""
    raw = gzip.decompress(bundle.read(folder + '/weather.dat'))
    flags = {}
    for key in ('raining','thundering'):
        tag = struct.pack('>BH', 1, len(key)) + key.encode('ascii')
        pos = raw.index(tag) + len(tag)
        flags[key] = bool(raw[pos])
    result = {'atServerShutdown':flags}
    cut = folder+'/history/0/pre-2.rssp'
    if cut in bundle.namelist():
        table = json.loads(bundle.read(cut))['worlds']['main']
        result['atCheckpoint'] = dict(zip(('raining','thundering'),table['weather'],strict=True))
        result['gameTime'] = table['gameTime']
    return result


def unpack(kit, bundle):
    runs = {}
    for name in bundle.namelist():
        if not name.endswith('/report.json') or name.count('/') != 1:
            continue
        prefix = name.rsplit('/', 1)[0]
        target = kit.root / f'relocated-{len(runs)}'
        target.mkdir()
        for file in ('history.rsev', 'observations.json', 'report.json', 'scenario.json', 'branch.json'):
            path = f'{prefix}/{file}'
            if path in bundle.namelist():
                (target/file).write_bytes(bundle.read(path))
        for path in bundle.namelist():
            folder, _, asset = path.partition('/')
            if folder == prefix and re.fullmatch(r'history/\d+/pre-\d+\.rssp', asset):
                (target/asset).parent.mkdir(parents=True, exist_ok=True)
                (target/asset).write_bytes(bundle.read(path))
        report = read(target/'report.json')
        key = report['runId']
        assert key not in runs, key
        runs[key] = target
    return runs


def compare(kit, runs, key, branch):
    parent, child = runs[branch['parentRunId']], runs[key]
    args = ('history', 'compare', parent, child)
    full = kit.command('full-'+key, *args)
    result = {'runId':key, 'parentRunId':branch['parentRunId'], 'mode':branch['mode'],
              'identical':full['identical'], 'comparison':branch['comparison']}
    if 'reason' in branch:
        result['reason'] = branch['reason']
    if 'checkpoint' in branch:
        result['applied'] = branch['checkpoint']['applied']
    if not full['identical']:
        difference = full['firstDifference']
        result['firstDifference'] = {k:difference[k] for k in ('gt','phase','trial','path')}
        for side in ('expected','observed'):
            event = difference.get(side)
            if isinstance(event,dict):
                result[side] = {k:event[k] for k in ('seq','kind','world','port','before','after') if k in event}
    if branch.get('exploratory'):
        prefix = kit.command('prefix-'+key, *args, '--at', str(branch['at']), '--trial', branch['trial'])
        assert branch['comparison'] == 'MATCH' and prefix['identical']
        result['prefixIdentical'] = prefix['identical']
        assert result['firstDifference']['gt'] == branch['at']
        after = kit.command('after-'+key, 'history','show',child,'--at',str(branch['at']),
                            '--trial',branch['trial'],'--phase','post')
        result['inputsAtBranch'] = [e for e in after['trials'][0]['events'] if e['kind']=='drive']
        assert len(result['inputsAtBranch']) == len(branch['inputs'])
    else:
        assert full['identical'] == (branch['comparison'] == 'MATCH')
        if not full['identical']:
            saved = branch['evidence']['firstDifference']
            for field, value in result['firstDifference'].items():
                assert value == saved[field], (key, field)
    return result


def repeat(kit, runs, label, saved):
    plan = saved['plan']
    slots = {s['id']:s for s in plan['frozen']}
    samples = []
    for point in saved['samples']:
        raw = point['raw']
        slot = slots[point['id']]
        row = {k:slot[k] for k in ('id','direction','ordinal') if k in slot}
        samples.append(dict(row, report=str(runs[raw['runId']]), trial=raw['trial']))
    current = kit.api(label, 'farm_statistics', {'plan':plan, 'samples':samples})
    for field in ('valid','scheduled','unit','metric','status','distribution','pairs','excluded'):
        assert current.get(field) == saved.get(field), (label, field)
    for prior, new in zip(saved['samples'], current['samples'], strict=True):
        assert prior['id'] == new['id'] and prior['measurement'] == new['measurement']
        for field, value in prior['raw'].items():
            if field != 'report':
                assert value == new['raw'].get(field), (label, prior['id'], field)
    return current


def verify(kit, path):
    with ZipFile(path) as bundle:
        runs = unpack(kit, bundle)
        assert runs
        output = {'runIds':list(runs), 'comparisons':[], 'campaigns':{}, 'weather':{}, 'checkpoints':{}}
        for name in bundle.namelist():
            if name.endswith('/weather.dat') and name.count('/') == 1:
                folder = name.rsplit('/', 1)[0]
                output['weather'][folder] = weather(bundle, folder)
        for key, target in runs.items():
            report = read(target/'report.json')
            shown = kit.command('show-'+key, 'history','show',target,'--at','0','--phase','pre')
            for field in ('runId','candidateId','specId'):
                assert shown[field] == report[field], (field,key)
            if 'branch' in report:
                branch = report['branch']
                parent = branch['parentRunId']
                if parent not in output['checkpoints']:
                    cut = kit.command('cut-'+parent,'history','show',runs[parent],'--at',str(branch['at']),
                                      '--trial',branch['trial'],'--phase','pre')
                    history = cut['trials'][0]['history']
                    output['checkpoints'][parent] = {'boundaries':history['boundaries'],
                                                     'snapshots':history['snapshots']}
                output['comparisons'].append(compare(kit, runs, key, branch))
        for name in bundle.namelist():
            if not name.startswith('suites/') or not name.endswith('.json'):
                continue
            saved = json.loads(bundle.read(name))
            if not isinstance(saved, dict) or 'samples' not in saved or 'distribution' not in saved:
                continue
            label = f'campaign-{len(output["campaigns"])}'
            output['campaigns'][name] = repeat(kit, runs, label, saved)
        save(kit.root/'bundle.json', output)
        print(len(runs), 'runs,', len(output['comparisons']), 'comparisons,',
              len(output['campaigns']), 'campaigns')


if __name__ == '__main__':
    options = parser()
    options.add_argument('--archive', type=Path, default=HERE/'release-01/records.zip')
    args = options.parse_args()
    verify(Kit(args), args.archive)

