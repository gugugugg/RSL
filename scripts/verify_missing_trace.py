"""Withdraw parts of a real Ordered record in a scratch directory and re-run the installed judge."""
import json, os, subprocess, sys
from pathlib import Path
from tempfile import TemporaryDirectory
from observations import read_original
def verify(root,folder):
    source=folder/'Ordered'
    original=read_original(source)
    lib=root/'tools/lib'
    if not lib.is_dir():lib=root/'rsl-tools/build/install/rsl/lib'
    java=Path(os.environ['JAVA_HOME'])/'bin/java' if os.environ.get('JAVA_HOME') else 'java'
    judge=Path(__file__).with_name('CheckMissingTrace.java').resolve()
    rows=[]
    with TemporaryDirectory(dir=folder) as tmp:
        temp=Path(tmp)
        for name,what,index in [('full',None,None),('event-middle','events',2),('event-tail','events',-1),
                                ('sample','samples',1)]:
            raw=read_original(source)
            trial=raw['trials'][0]
            if what:del trial[what][index]
            if what:
                # Only the intact run has a report and receipt. The judge can also assess
                # gaps before sealing, without inventing a receipt for a damaged copy.
                probe=temp/'partial.json'
                probe.write_text(json.dumps(raw,ensure_ascii=False),encoding='utf-8')
                args=[java,'-cp',str(lib/'*'),judge,source,probe]
            else:
                args=[root/'rsl.bat','test','--json','--blueprint',source/'candidate.rsbp',
                      '--spec',source/'scenario.json','--report',source]
            run=subprocess.run(args,cwd=root,capture_output=True,check=True)
            result=json.loads(run.stdout.decode('utf-8-sig'))
            assert result['status']==('INCONCLUSIVE' if what else 'PASS'),result
            if what:
                missing={'MISSING_DATA'} if what=='events' else {'MISSING_DATA','MISSING_INPUT'}
                assert result['diagnostics'][0]['code'] in missing, result['diagnostics']
            rows.append(dict(change=name,events=len(trial['events']),samples=len(trial['samples']),
                             status=result['status'],diagnostics=result['diagnostics']))
    assert read_original(source)==original
    return dict(runId=original['runId'],reportedEvents=original['eventCounts'],cases=rows)
if __name__=='__main__':
    root=Path(sys.argv[1]).resolve()
    where=Path(sys.argv[2]).resolve()
    record=verify(root,where)
    print(record)
    (where/'missing-records.json').write_text(json.dumps(record,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')

