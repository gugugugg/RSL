"""Exercise historical pagination, event navigation, and record isolation via the public CLI."""
from pathlib import Path
import argparse
from run_timing import read, save, run
from verify_timing import folder, check


def verify(kit, root, work):
    work.mkdir(parents=True, exist_ok=True)
    route=folder(root,'route')
    debug=folder(root,'debug')
    trial=read(route/'observations.json')['trials'][0]
    report=read(route/'report.json')
    active=read(root/'route/cursor.json')['cursor']
    save(work/'cursor.json',active)
    marker='@'+str(work/'cursor.json')

    def query(label, *args, target=route):
        return run(kit,work,label,['trace',target/'report.json',*args])

    first=query('first','--view','waveform','--from',0,'--limit',5)
    second=query('second','--view','waveform','--from',0,'--limit',5,'--offset',first['next'])
    series=first['samples']+second['samples']
    data=[(row['gt'],row['phase'],row['values']) for row in series]
    original=[(r['gt'],r['phase'],r['values']) for r in trial['samples'] if r['gt']>=0]
    check(data==original[:10] and first['total']==len(original),'historical page overlap, gap or wrong stage')
    stats=query('statistics','--view','stats')
    check(all(row['samples']==len(original) for row in stats['stats']),'setup samples counted as timeline')
    event=query('selected','--view','events','--cursor',marker,'--phase','tick')
    check(event['cursor']==active and event['event']['seq']==active['seq'] and
          all(row['phase']=='tick' for row in event['events']),'event navigation')
    check(event['event']['world']==report['diagnostics'][0]['probeWorld'],'stale world position')
    synchronized={}
    for view in ('waveform','scene','stats','instances'):
        loaded=query('selected-'+view,'--view',view,'--cursor',marker,'--limit',96)
        check(loaded['cursor']==active and loaded['event']==event['event'] and loaded['sample']==event['sample'],
              view,'a view dropped the trial, phase or event')
        synchronized[view]=loaded
    inserted=next(cell for cell in synchronized['scene']['cells']
                  if 'repeater' in cell['block'] and cell.get('automaticDecision'))
    decision=inserted['automaticDecision']
    check(decision['reason'] and decision['connection']['file']=='src/rack.rsl'
          and decision['connection']['line']==16 and inserted['owner'].startswith('connect['),
          'missing automatic repeater source',inserted)
    check(all(inserted['world'][axis]-inserted['machinePos'][axis]==delta
              for axis,delta in zip('xyz',(32,74,96))),'inconsistent machine/world positions')
    instances=[r['path'] for r in synchronized['instances']['instances']]
    check({'gate','relay'}.issubset(instances),'missing upstream instances',instances)
    crossed=query('foreign','--view','scene','--cursor',marker,target=debug)
    check('TRACE_EVIDENCE_MISMATCH' in str(crossed),'cursor from a different run was accepted',crossed.get('code'))
    other=query('returned','--view','scene','--cursor',marker,'--limit',1)
    check(other['cursor']==active,'historical cursor lost after candidate switch')
    result=dict(cursor=active,source=report['diagnostics'][0]['source'],pages=len(series),totalSamples=len(original),
                eventPosition=event['event']['world'],foreignRecord=crossed.get('code'),returned=other['cursor'],
                synchronizedViews=list(synchronized),instances=instances,
                inserted={k:inserted[k] for k in ('block','owner','machinePos','world','source','automaticDecision')})
    save(work/'history-check.json',result)
    return result


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kit',required=True,type=Path)
    parser.add_argument('--results',required=True,type=Path)
    parser.add_argument('--out',required=True,type=Path)
    config=parser.parse_args()
    verify(config.kit.resolve(),config.results.resolve(),config.out.resolve())
    print('Verified recorded positions, statistics, paging and cursor isolation')
