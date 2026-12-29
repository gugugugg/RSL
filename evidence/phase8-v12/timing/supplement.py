"""Acquire register, retry, and rate controls. Each launch uses one independent world."""
from pathlib import Path
import argparse
from declarations import acquire
from run_timing import HERE,read,save,run
from verify_timing import folder,check,first_rises

CASES=('triggers','register','offset','domains','fast','keyed')


def source(name):
    if name in ('triggers','keyed'):
        return (HERE/('checks/'+name+'.rsl')).read_text(encoding='utf-8')
    if name=='fast':
        return (HERE/'projects/looser/src/rack.rsl').read_bytes().decode('utf-8')
    original=(HERE/'checks/register.rsl').read_text(encoding='utf-8')
    if name=='register':
        return original
    if name=='offset':
        return original.replace('(14,0,-65)','(14,0,-98)').replace('(-30,0,-32)','(-35,0,-37)')
    if name=='domains':
        physical=original[:original.index('    place Fan()')] + '''    connect send.y -> take.x auto
    expose send.beat as launch
    expose take.beat as capture
''' + original[original.index('    expose send.x as inputBit'):]
        for bit in ('true','false'):
            physical=physical.replace('drive dut.beat = '+bit,'drive dut.launch = '+bit+'\n        drive dut.capture = '+bit)
        return physical
    raise ValueError(name)


def one(kit,root,name,compile_only):
    folder=root/name
    if (folder/'compile.json').exists():
        project=folder/'project'
        build=read(folder/'compile.json')
    else:
        folder,project,build=acquire(kit,root,name,source(name))
    assert build.get('specId'),build.get('message')
    if compile_only:return
    args=['test','--project',project,'--blueprint',build['candidateId'],'--spec',build['specId'],
          '--results',folder/'runs','--offline']
    if name=='fast':
        save(folder/'speed.json',dict(speed=4))
        args.extend(['--debug','@'+str(folder/'speed.json')])
    verdict=run(kit,folder,'run',args)
    if 'report' not in verdict:
        raise ValueError(verdict.get('message'))

def rises(trial,pin):
    samples=[r for r in trial['samples'] if r['gt']>=0]
    return [b['gt'] for a,b in zip(samples,samples[1:]) if not a['contacts'][pin] and b['contacts'][pin]]


def confirm(root,name):
    path=folder(root,name)
    report=read(path/'report.json')
    observations=read(path/'observations.json')
    for field in ('runId','candidateId','designId','profileId','specId','planId'):
        check(report[field]==observations[field],name,field,'identity mismatch')
    required='INCONCLUSIVE' if name in ('domains','keyed') else 'PASS'
    check(report['runId']==path.name and report.get('status')==required,name,report.get('diagnostics'))
    summary=dict(runId=path.name,candidateId=report['candidateId'],specId=report['specId'],status=required)
    trial=observations['trials'][0]
    if name=='fast':
        baseline=read(folder(root,'looser')/'observations.json')
        stepped=read(folder(root,'debug')/'observations.json')
        for key in ('specId','planId','designId','profileId'):
            check(baseline[key]==observations[key]==stepped[key],name,'different experiment',key)
        original=baseline['trials'][0]
        step=stepped['trials'][0]
        def normalized(t):
            return [dict(e,nativeTime=e['nativeTime']-t['nativeT0']) for e in t['events']]
        check(trial['setupSamples']==original['setupSamples']==step['setupSamples']
              and trial['samples']==original['samples']==step['samples']
              and normalized(original)==normalized(trial)==normalized(step),'speed-dependent trace')
        speed=read(path/'debug.json')['speed']
        check(speed==4 and read(path/'live.json')['status']=='COMPLETE','acceleration setting lost')
        summary.update(speed=speed,samples=len(trial['samples']),identicalRelativeEvents=True,
                       originalRun=baseline['runId'],steppedRun=stepped['runId'],planId=observations['planId'])
    elif name=='keyed':
        trials=observations['trials']
        protocols={row['trial']:row for row in report['protocols']}
        check(len(trials)==len(protocols)==2,name,'missing or duplicate trials')
        for row in trials:
            check(first_rises(row,'start')==[(0,'post'),(7,'post')],name,'request boundaries')
            check(first_rises(row,'arrival')==[(10,'pre'),(17,'pre')],name,'response boundaries')
            group=protocols[row['id']]
            check(group['pairing']=='KEYED' and group['requestKey']=='ticket' and group['responseKey']=='reply',
                  name,'keyed relation was not frozen')
        group=protocols[trial['id']]
        readings={(s['gt'],s['phase']):s['values'] for s in trial['samples']}
        check([readings[t,'post']['ticket'] for t in (0,7)]==[3,7] and
              [readings[t,'pre']['reply'] for t in (10,17)]==[7,3],name,'wrong native key levels')
        pairs=group['pairs']
        check([(m['requestKey'],m['responseKey'],m['trigger']['gt'],m['response']['gt'],m['latencyGt'])
               for m in pairs]==[(3,3,0,17,17),(7,7,7,10,3)],name,'wrong direction or duplicate match')
        repeated=protocols[trials[1]['id']]
        check(repeated.get('code')=='LATENCY_AMBIGUOUS_KEY' and not repeated.get('pairs') and
              all(v['values']['ticket']==7 for v in trials[1]['samples'] if v['phase']=='post' and v['gt'] in (0,7)),
              name,'invented a match between overlapping requests with duplicate identifiers')
        summary.update(pairs=pairs,duplicateKey=repeated)
    elif name=='triggers':
        observations=report['coverage']['relay']
        check([r['status'] for r in observations]==['UNCOVERED','TRIGGERED','TRIGGERED'],name,'coverage outcomes')
        total=report['coverageTotals'][0]
        check(total['minimum']==total['triggered']==2 and total['met'] and not report['measurementOnly']
              and len(report['metrics'])==3 and not report['uncovered'],name,'miscounted triggers')
        summary.update(trials=[r['trial'] for r in observations],minimum=total['minimum'],
                       triggered=total['triggered'],measurements=len(report['metrics']))
    else:
        clocks={o['clock']:o for o in report['obligations'] if o.get('operation')=='timing'}
        check({k:v['windowGt']['minPeriod'] for k,v in clocks.items()}=={'send.beat':250,'take.beat':260},
              name,'instance windows')
        receiver=clocks['take.beat']['trials'][0]['cycles']
        sender=clocks['send.beat']['trials'][0]['cycles']
        launches,captures=rises(trial,'send.beat'),rises(trial,'take.beat')
        check(len(launches)==len(captures)==2 and launches==[v['edge']['gt'] for v in sender]
              and captures==[v['edge']['gt'] for v in receiver],name,'receiving clocks')
        data=rises(trial,'send.y');arrival=rises(trial,'take.x')
        check(len(data)==len(arrival)==1,name,'data did not cross once')
        crossing=receiver[1]['cascades'][0]
        check(crossing['source']=='send.y' and crossing['destination']=='take.x'
              and crossing['stableFrom']['gt']==arrival[0],name,'wrong receiving lane')
        check(receiver[1]['intersection']['observed']['covers'] and receiver[1]['inputs']['take.x']
              and receiver[1]['observed']['take.y'],name,'capture window')
        if name=='domains':
            check(crossing['domain']=='INDEPENDENT' and any(d['code']=='CLOCK_DOMAIN_CROSSING'
                  and d.get('destinationPath')=='take.x' for d in report['diagnostics']),name,'cross-domain path')
        else:
            check(crossing['domain']=='COMMON_SOURCE' and crossing['launchSource']==crossing['receiverSource']=='pulse.line',
                  name,'shared clock origin')
        summary.update(launches=launches,captures=captures,dataDeparture=data[0],dataArrival=arrival[0],
            propagationGt=arrival[0]-data[0],receiver=receiver[1]['intersection'],crossing=crossing)
    return summary


def verify(root):
    result={name:confirm(root,name) for name in CASES}
    base,offset=result['register'],result['offset']
    check(base['propagationGt']!=offset['propagationGt'] and
          (base['launches'],base['captures'])!=(offset['launches'],offset['captures']),
          'changed geometry did not alter the observed data and clock arrival')
    return result

if __name__=='__main__':
    args=argparse.ArgumentParser(description=__doc__)
    args.add_argument('--kit',required=True,type=Path)
    args.add_argument('--out',required=True,type=Path)
    args.add_argument('--case',required=True,choices=CASES)
    args.add_argument('--compile-only',action='store_true')
    cfg=args.parse_args()
    one(cfg.kit.resolve(),cfg.out.resolve(),cfg.case,cfg.compile_only)
