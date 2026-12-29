"""Withdraw parts of a real Ordered record in a scratch directory and re-run the installed judge."""
import json, subprocess, sys
from pathlib import Path
from tempfile import TemporaryDirectory
def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def verify(root,folder):
    source=folder/'Ordered'
    original=read(source/'observations.json')
    rows=[]
    with TemporaryDirectory(dir=folder) as tmp:
        temp=Path(tmp)
        for name,what,index in [('full',None,None),('event-middle','events',2),('event-tail','events',-1),
                                ('sample','samples',1)]:
            raw=read(source/'observations.json')
            trial=raw['trials'][0]
            if what:del trial[what][index]
            (temp/'observations.json').write_text(json.dumps(raw,ensure_ascii=False),encoding='utf-8')
            args=[str(root/'rsl.bat'),'test','--json','--blueprint',str(source/'candidate.rsbp'),
                  '--spec',str(source/'scenario.json'),'--report',str(temp)]
            run=subprocess.run(args,cwd=root,capture_output=True)
            result=json.loads(run.stdout.decode('utf-8-sig'))
            assert result['status']==('INCONCLUSIVE' if what else 'PASS'),result
            assert run.returncode==(3 if what else 0)
            if what:assert result['diagnostics'][0]['code']=='MISSING_DATA'
            rows.append(dict(change=name,events=len(trial['events']),samples=len(trial['samples']),
                             status=result['status'],diagnostics=result['diagnostics']))
    assert read(source/'observations.json')==original
    return dict(runId=original['runId'],reportedEvents=original['eventCounts'],cases=rows)
if __name__=='__main__':
    root=Path(sys.argv[1]).resolve()
    where=Path(sys.argv[2]).resolve()
    record=verify(root,where)
    print(record)
    (where/'missing-records.json').write_text(json.dumps(record,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')

