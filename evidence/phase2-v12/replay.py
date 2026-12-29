"""Re-evaluate the shipped Stage 2 observations in a fresh local state directory."""
from pathlib import Path
from collections import Counter
import json, os, sys

def read(p):
    return json.loads(p.read_text(encoding='utf-8-sig'))

def verdict(r):
    return 'MEASURE' if r.get('measurementOnly') else r.get('status')

def check(kit,out,records):
    out.mkdir(parents=True,exist_ok=False)
    sys.path.insert(0,str(kit/'sdk/python'))
    os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),RSL_STATE_HOME=str(out/'state'))
    from rsl import Client
    checked={}
    totals={'group':Counter(),'member':Counter()}
    rows=[]
    with Client(kit/'rsl.bat',cwd=out) as client:
        for file in sorted(records.glob('*/runs/run-*/report.json')):
            stored=read(file)
            key=file.relative_to(records).as_posix()
            identity=stored['runId']
            assert identity==file.parent.name and identity not in checked, key
            group='members' in stored
            if not group:
                observed=read(file.with_name('observations.json'))
                assert observed['runId']==identity and file.with_name('candidate.rsbp').is_file(), key
            result=client.sim_run(report=file)
            assert verdict(result)==verdict(stored) and verdict(stored), (key, str(result)[:350])
            fields=['runId','specId','rootJobId','groupRunId','revision','bindings','rule'] if group else [
                'runId','specId','profileId','designId','candidateId','fixtureId','planId','member',
                'rootJobId','groupRunId','role','observedEdges','measurementOnly','metrics','assertionStatus']
            for field in fields:
                if field in stored:
                    assert result.get(field)==stored[field], (key,field,str(result.get(field))[:95],str(stored[field])[:95])
            kind='group' if group else 'member'
            row=dict(file=key,kind=kind,status=verdict(result),runId=identity,specId=stored['specId'])
            if group:
                def signatures(r):
                    return [(m['runId'],m.get('role'),verdict(m)) for m in r['members']]
                assert signatures(stored)==signatures(result), key
                row['members']=[m['runId'] for m in result['members']]
            else:
                row.update(candidateId=stored.get('candidateId',stored.get('fixtureId')),test=stored.get('test'))
                if 'groupRunId' in stored:
                    row['groupRunId']=stored['groupRunId']
            checked[identity]=row
            totals[kind][row['status']]+=1
            rows.append(row)
    for row in rows:
        for child in row.get('members',[]):
            assert checked[child]['groupRunId']==row['runId'], child
        parent=row.get('groupRunId')
        if parent:assert row['runId'] in checked[parent]['members'],parent
    assert rows
    summary=records.parent/'verification.json'
    if summary.is_file():
        expected=read(summary)['replay']
        assert totals==expected['totals'] and len(rows)==expected['reports']
        original=read(records/'replay.json')
        assert original['reports']==rows
    report=dict(status='PASS',build=read(kit/'manifest.json')['build'],totals=totals,reports=rows)
    (out/'replay.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
    print(len(rows), 'reports matched',totals)

if __name__=='__main__':
    check(Path(sys.argv[1]).resolve(),Path(sys.argv[2]).resolve(),Path(__file__).resolve().parent/'records')
