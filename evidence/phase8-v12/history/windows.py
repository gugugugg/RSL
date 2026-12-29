"""Run the controlled 1/3/5/9-tick trace and missing-event variants against a packaged interpreter."""
from kit import HERE, Kit, read, parser
import subprocess


def windows(k):
    bp=k.compile('kiln','Delayed')
    watchers=k.compile('marsh','CheckWatch')
    path=k.root/'windows.json'
    subprocess.run([str(k.java),'-Dfile.encoding=UTF-8','-cp',str(k.release/'tools/lib/*'),
                    str(HERE/'Windows.java'),str(bp),str(HERE/'records/Live/history.rsev'),
                    str(path),str(watchers),str(HERE/'records/NightWatch/history.rsev'),
                    str(HERE/'records/Catch853')],check=True,cwd=k.root,env=k.env)
    data=read(path)
    normal=data['normal']
    assert normal['review']['status']=='PASS' and not normal['skipped']
    assert [(e['fromGt'],e['gt'],e['deadlineGt']) for e in normal['feedback']]==[(0,1,2),(1,3,4),(5,9,9)]
    for mode in ['noSettlement','noDeath','unrelated']:
        case=data[mode]
        review=case['review']
        assert review['status']==('FAIL' if mode=='noDeath' else 'INCONCLUSIVE')
        assert len(case['feedback'])==2 and len(review['unexecuted'])==2
        query,assertion=review['unexecuted']
        assert query['operation']=='deathDrops' and assertion['check']==2
        assert query['reason']==assertion['reason']
        assert query['reason']==('DEATH_NOT_MATCHED' if mode=='noDeath' else 'DEATH_NOT_SETTLED')
    observers=data['participation']
    assert observers['complete']['status']==observers['knownAbsent']['status']=='PASS'
    assert observers['missing']['status']=='INCONCLUSIVE'
    assert len(observers['missing']['checks'])==2
    assert all(check['reason']=='MISSING_PARTICIPATION_EVIDENCE' and check['condition']=='UNKNOWN'
               and check['missingParticipation'][0]['fromGt']==1 for check in observers['missing']['checks'])
    delayed=data['delayedCollection']
    assert delayed['status']=='PASS' and delayed['window']['windowGt']==1540
    query=delayed['queries'][0]
    assert query['intake']==3 and query['firstDelivery']==dict(minimum=2,maximum=2)
    assert delayed['value']==2*72000/1540
    print(path)


if __name__=='__main__':
    windows(Kit(parser().parse_args()))
