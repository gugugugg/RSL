"""Cross-check native readings and package only the material needed for L1 review."""
from pathlib import Path
import argparse
import json
import zipfile

EXPECTED = {
    'tighter': 'FAIL', 'looser': 'PASS', 'deadline': 'PASS', 'dual': 'FAIL', 'pair': 'FAIL',
    'negative': 'FAIL', 'swapped': 'FAIL', 'oknone': 'PASS', 'measurement': None,
    'untriggered': 'INCONCLUSIVE', 'recovery': 'PASS', 'event': 'PASS', 'route': 'FAIL', 'debug': 'PASS',
}


def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))


def check(value, *details):
    if not value:
        raise ValueError(' '.join(map(str, details)))


def folder(root, name):
    paths = list((root/name/'runs').glob('run-*/observations.json'))
    check(len(paths) == 1, name, 'expected a single sealed run', len(paths))
    return paths[0].parent


def first_rises(trial, port):
    rows = [s for s in trial['samples'] if s['gt'] >= 0]
    result = []
    for index, row in enumerate(rows):
        check(row['gt'] == index//2 and row['phase'] == ('pre','post')[index % 2], 'missing sample', index)
        if index and not rows[index-1]['values'][port] and row['values'][port]:
            result.append((row['gt'],row['phase']))
    return result


def compare(root, name):
    path = folder(root, name)
    report = read(path/'report.json')
    observations = read(path/'observations.json')
    trial = observations['trials'][0]
    for k in ('runId','candidateId','designId','profileId','specId','planId'):
        check(report[k] == observations[k], name, k, 'identity mismatch')
    check(report['runId'] == path.name, name, 'run folder mismatch')
    check(report.get('status') == EXPECTED[name], name, report.get('status'), report.get('diagnostics'))
    check(report.get('measurementOnly') == (name == 'measurement'), name, 'measurement classification')
    check(report['complete'] and not report['unexecuted'], name, 'missing mandatory trial')
    check(report['sampleCoverage'][0]['complete'], name, 'partial sample coverage')
    check(len(trial['events']) == observations['eventCounts'][trial['id']], name, 'event count')
    for n, event in enumerate(trial['events'], 1):
        check(n == event['seq'], name, 'native event sequence')
    inputs = first_rises(trial, 'start')
    results = first_rises(trial, 'arrival')
    findings = report['diagnostics']
    detail = dict(runId=path.name,candidateId=report['candidateId'],specId=report['specId'],
                  status=report.get('status'),measurementOnly=report['measurementOnly'],
                  actualInputs=inputs,actualResponses=results,events=len(trial['events']),boundaries=len(trial['samples']),
                  codes=[row['code'] for row in findings])
    if name in ('negative','swapped','oknone','untriggered'):
        check(not inputs and not results, name, 'unexpected edge')
    elif name == 'route':
        check(results == [(12,'pre')], name, 'unexpected observed response', results)
    else:
        check(inputs == ([(0,'post'),(4,'post')] if name == 'pair' else [(0,'post')]),name,'input',inputs)
        check(results == [(6,'pre')], name, 'unexpected observed response', results)
    if name in ('tighter','looser','deadline','dual','pair','untriggered','debug'):
        check(len(report['protocols']) == 1,name,'reassigned the same response')
        p = report['protocols'][0]
        check(p['triggerCount'] == len(inputs) and p['responseCount'] == len(results), name, 'group counts')
        check(len({e['response']['seq'] for e in p['pairs'] if e['matched']}) == p['matchedCount'],name,'duplicate match')
        active = [x for x in report['obligations'] if x['operation']=='latency' and x['scope']=='ACCEPTANCE']
        detail['limits'] = [(x['limitGt'],x['status']) for x in active]
        detail['matches'] = [(e['trigger']['gt'],e.get('response',{}).get('gt'),e.get('deadlineGt')) for e in p['pairs']]
        if name == 'pair':
            check(detail['matches'] == [(0,6,7),(4,None,11)], name,'wrong pairing')
            check(findings[0]['code']=='MISSING_RESPONSE' and findings[0]['firstViolationGt']==11, name,'missing deadline')
        elif name == 'dual':
            check(sorted(detail['limits']) == [(3,'FAIL'),(9,'PASS')] and p['matchedCount']==1,name,'paired limits')
        elif name == 'deadline':
            check(detail['limits']==[(6,'PASS')] and p['pairs'][0]['latencyGt']==6,name,'deadline equality')
        elif name == 'tighter':
            check(detail['limits']==[(3,'FAIL')] and findings[0]['firstViolationGt']==3,name,'strict bound')
            check(p['pairs'][0]['observedLatencyGt']==6,name,'unrecorded late measurement')
        elif name == 'untriggered':
            check(report['uncovered'] and all(not r['coverage']['covered'] for r in active),name,'uncovered path')
        else:
            check(detail['limits']==[(9,'PASS')] and p['pairs'][0]['latencyGt']==6,name,'loose bound')
    if name in ('negative','swapped'):
        f = findings[0]
        check(f['code']=='NO_EDGE' and f['firstViolationGt']==6 and f['evaluatedGt']==12 and 'observedGt' not in f,
              name,'invented an edge or lost the original bound')
        detail.update(firstViolationGt=f['firstViolationGt'],evaluatedGt=f['evaluatedGt'])
    if name == 'oknone':
        check(report['checks'][0]['queries'][0]['outcome']=='NO_EDGE',name,'expected complete absence')
    if name == 'measurement':
        check('status' not in report and len(report['metrics'])==2,name,'unexpected acceptance')
        check(report['metrics'][0]['queries'][0]['gt']==6 and report['metrics'][1]['value'] is True,name,'measurement values')
    if name == 'recovery':
        check(trial['duration']==6 and report['checks'][0]['evaluatedGt']==6,name,'wait did not resume on first hit')
    if name == 'event':
        first, second = report['checks']
        check(first['cursorSeq']<first['matchedSeq']<second['cursorSeq']<second['matchedSeq'],name,'event consumption')
        sample = trial['events'][first['matchedSeq']-1]
        check(sample['afterValues']['start']>0 and sample['afterValues']['arrival']>0,name,'event subscription')
        detail.update(first=first['matchedSeq'],second=second['matchedSeq'])
    if name == 'route':
        f=findings[0]
        check((f['firstViolationGt'],f['observedGt'],f['evaluatedGt']) == (10,12,20),name,'late edge')
        check(f['sourceStatus']=='KNOWN' and f['source']['line']==15 and f['upstreamStatus']=='OBSERVED',
              name,'output source not established')
        inserted = [row for row in f['upstreamPath'] if row.get('block')=='minecraft:repeater'
                    and row.get('owner','').startswith('connect[')]
        check(len(inserted)==1 and inserted[0]['source']['line']==16,name,'automatic repeater provenance')
        relay = inserted[0]
        check(trial['events'][relay['seq']-1]['world']==relay['world'],name,'wrong historical coordinates')
        detail.update(probeWorld=f['probeWorld'],probeEvent=f['probeEvent'],automaticRelay=relay)
    if name == 'debug':
        original = read(folder(root,'looser')/'observations.json')['trials'][0]
        check(original['samples']==trial['samples'],name,'stepping changed a sample')
        def normalized(data):
            return [dict(event,nativeTime=event['nativeTime']-data['nativeT0']) for event in data['events']]
        check(normalized(original)==normalized(trial),name,'stepping changed event sequence')
        trigger,step,adjust = read(root/name/'runs/steps.json')
        check(trigger['trigger']['phase']=='tick' and trigger['trigger']['gt']==6 and trigger['gt']==6 and
              trigger['phase']=='post' and step['gt']==7 and adjust['gt']==7 and adjust['speed']==4,name,'safe stop')
        check(read(path/'live.json')['status']=='COMPLETE',name,'run not resumed')
        check(read(path/'breakpoints.json')['final'],name,'missing final control history')
        detail.update(triggerSeq=trigger['trigger']['seq'],triggerPhase='tick',safeStop=trigger['cursor'],step=step['cursor'],
                      identicalRelativeEvents=True)
    if name in ('route','debug'):
        wave = read(root/name/'waveform.json')
        check(wave['next']==6 and len(wave['samples'])==6,name,'paging')
        cursor = read(root/name/'cursor.json')
        check(cursor['cursor']['runId']==path.name and cursor['cursor']['phase']=='tick' and cursor['sample']['values']['arrival']>0,
              name,'event cursor')
        check(cursor['cursor']['seq']==cursor['event']['seq'],name,'event selection')
        check(len(read(root/name/'instances.json')['instances'])>=2,name,'instance tree')
        rows = read(root/name/'stats.json')['stats']
        check(next(r['observedRises'] for r in rows if r['port']=='arrival')==1,name,'statistics')
        check(read(root/name/'events.json')['events'],name,'port event query')
        stops = read(root/name/'breakpoints.json')['breakpoints']
        if name == 'debug':
            check(any(row.get('trigger',{}).get('seq')==detail['triggerSeq'] for row in stops),name,'recorded stop')
        pages = list((root/name).glob('trace-*.html'))
        check(len(pages)==1 and path.name in pages[0].read_text(encoding='utf-8'),name,'viewer export')
    return detail


def counter_check(path):
    report = read(path/'report.json')
    actual = read(path/'observations.json')
    check(report.get('status') == 'PASS' and report.get('runId') == path.name, 'counter', path.name)
    for field in ('runId','candidateId','designId','profileId','specId','planId'):
        check(actual[field]==report[field], 'counter identity', field)
    rows = actual['trials'][0]
    edges = first_rises(rows,'clk')
    check(len(edges)==22 and (96,'post') in edges, 'counter clock', edges)
    def bits(tick):
        sample=next(row['values'] for row in rows['samples'] if row['gt']==tick and row['phase']=='post')
        return ''.join(str(int(sample[f'count[{bit}]']>0)) for bit in reversed(range(4)))
    check((bits(96),bits(104))==('0111','1000'),'counter value or timing')
    timing=[o for o in report['obligations'] if o['operation']=='timing']
    check(timing and all(o['status']=='PASS' and o['coverage']['triggerCount']==22 for o in timing),
          'counter timing review missing')
    return dict(runId=path.name, candidateId=report['candidateId'], specId=report['specId'], status=report['status'],
                rises=len(edges),launchGt=96,validGt=104,before=bits(96),after=bits(104))


def archive(root, target, summary, counter, backfeed=None):
    with zipfile.ZipFile(target,'x',compression=zipfile.ZIP_DEFLATED,compresslevel=6) as output:
        if backfeed:
            for filename in ('candidate.rsbp','scenario.json','observations.json','report.json','execution.json','site.json'):
                if (backfeed/filename).is_file():
                    output.write(backfeed/filename,'controls/backfeed01/'+filename)
        saved=set()
        for name,row in summary.items():
            folder_path = counter if name=='counter' else folder(root,name)
            report = read(folder_path/'report.json')
            profile = report['profileId']
            if profile not in saved:
                location=folder_path/'profile.json'
                if not location.exists():
                    location=root/'profiles'/(profile+'.json')
                output.write(location,'profiles/'+profile+'.json')
                saved.add(profile)
            for filename in ('candidate.rsbp','scenario.json','observations.json','report.json','profile-check.json',
                             'history.rsev','installation.json','live.json','breakpoints.json','samples.jsonl','debug.json',
                             'execution.json','tick-usage.json','gametest.xml','server.log','site.json','acceptance.json'):
                path=folder_path/filename
                if path.is_file():
                    destination=f'counter/{folder_path.name}/{filename}' if name=='counter' else path.relative_to(root).as_posix()
                    output.write(path,destination)
            if name=='debug':
                output.write(root/'debug/runs/steps.json','debug/runs/steps.json')
            if name in ('route','debug'):
                for view in ('cursor','waveform','events','stats','instances','breakpoints'):
                    filename=f'{name}/{view}.json'
                    output.write(root/filename,filename)
                for page in (root/name).glob('trace-*.html'):
                    output.write(page,page.relative_to(root).as_posix())


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root',type=Path)
    parser.add_argument('--summary',type=Path)
    parser.add_argument('--archive',type=Path)
    parser.add_argument('--counter',type=Path,help='Recorded 4-bit counter run directory from the logic project')
    parser.add_argument('--cases',nargs='+',choices=sorted(EXPECTED))
    options=parser.parse_args()
    data={case:compare(options.root,case) for case in options.cases or EXPECTED}
    if options.counter:
        data['counter']=counter_check(options.counter)
    if options.archive:
        archive(options.root, options.archive, data, options.counter)
    if options.summary:
        options.summary.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print('Verified',len(data),'native timing cases')
