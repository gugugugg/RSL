"""Inspect the pre-fix receiver and compare it with the corrected physical register."""
from pathlib import Path
import argparse
import io
import json
import zipfile

from run_timing import HERE, read, save
from verify_timing import folder, check


def receiver(blueprint,scenario,report,observations):
    with zipfile.ZipFile(io.BytesIO(blueprint)) as archive:
        manifest=json.loads(archive.read('manifest.json'))
    for key in ('runId','specId','candidateId','designId','profileId','planId'):
        check(report[key]==observations[key],key,'identity changes between report and readings')
    check(manifest['candidateId']==report['candidateId'] and scenario['specId']==report['specId'],'wrong candidate or case')
    step=next(t for t in manifest['metadata']['traceData']['transforms'] if t.get('instance')=='take')
    transform=step['worldTransform']
    origin=scenario['mounts'][step['part']]
    def address(point):
        return {k:origin[k]+transform['offset'][k]+sum(transform[a+'Axis'][k]*v for a,v in zip('xyz',point))
                for k in 'xyz'}
    pins=[(0,1,n) for n in (0,10,11,12)]
    trial=observations['trials'][0]
    rules=report['obligations']
    clock=next(o for o in rules if o.get('clock')=='take.beat')
    sample=clock['trials'][0]['cycles'][1]
    at=sample['edge']['gt']
    reading=next(s for s in trial['samples'] if s['gt']==at and s['phase']=='pre')
    data=next(o for o in rules if o.get('operation')=='connection' and o['destinationPath']=='take.x')
    stages=[]
    for p in pins:
        w=address(p)
        rises=[dict(gt=e['gt'],phase=e['phase'],seq=e['seq'],kind=e['kind'],power=e['after'],block=e['block'])
               for e in trial['events'] if e.get('world')==w and e['gt']<at and e['kind'] in ('power','repeater')
               and not e.get('before') and e.get('after')]
        stages.append(dict(local=p,world=w,rises=rises))
    return dict(runId=report['runId'],status=report.get('status'),contractMinimum=data['protocol']['minimumPower'],
                strength=reading['contacts']['take.x'],clockGt=at,requiredOutput=sample['expected']['take.y'],
                observedOutput=sample['observed']['take.y'],validFrom=sample['validFrom'],stages=stages,
                findings=[d['code'] for d in report['diagnostics']])


def verify(root=None):
    result={}
    with zipfile.ZipFile(HERE/'receiver-before.zip') as saved:
        for name in ('base','longer'):
            def content(file):
                return saved.read(name+'/'+file)
            result[name]=receiver(content('candidate.rsbp'),*(json.loads(content(f+'.json'))
                                       for f in ('scenario','report','observations')))
    base,old=result['base'],result['longer']
    check(base['strength']==12 and base['status']=='PASS' and base['stages'][-1]['rises'],'incorrect baseline')
    check(old['strength']==11 and old['stages'][1]['rises'] and not old['stages'][2]['rises']
          and not old['stages'][3]['rises'] and old['status']=='FAIL' and 'OUTPUT_VALID' in old['findings'],
          'expected a known failure of the original receiver')
    if root:
        path=folder(root,'offset')
        result['after']=new=receiver((path/'candidate.rsbp').read_bytes(),*(read(path/(f+'.json'))
                                            for f in ('scenario','report','observations')))
        check(new['contractMinimum']>=12 and new['strength']>=new['contractMinimum'] and new['status']=='PASS'
              and new['stages'][3]['rises'] and new['observedOutput'],'receiver strength did not recover')
    return result


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runs',type=Path)
    parser.add_argument('--out',type=Path,required=True)
    args=parser.parse_args()
    save(args.out,verify(args.runs))
