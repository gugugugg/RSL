"""A timing helper is both an implementation input and an assertion dependency."""
from pathlib import Path
import os, sys
baseline=Path(__file__).resolve().parents[2]/"phase2-v12"
sys.path.insert(0,str(baseline))
from verify_stage2 import copy_project, read, run, save

def check(kit,x):
    x.mkdir(parents=True,exist_ok=False)
    os.environ['RSL_STATE_HOME']=str(x/'state')
    project=copy_project(baseline/'projects/quay',x/'station',kit)
    def compile(name):
        return run(kit,x,name,'compile','--project',project,'--test','AfterBell','--out',x/name)
    file=project/'src/pier.rsl'
    original=file.read_text('utf8')
    assert original.count('return 3rt')==1
    file.write_text(original.replace('return 3rt','return 2rt'),encoding='utf8')
    old=compile('old')
    file.write_text(original,encoding='utf8')
    new=compile('new')
    assert old['profileId']==new['profileId']
    assert all(old[key]!=new[key] for key in ('revision','designId','candidateId','specId'))
    cases=[(new,old,10,8),(old,new,8,10),(old,old,8,8),(new,new,10,10)]
    rows=[]
    for c,g,actual,expected in cases:
        label=('C0' if c==old else 'C1')+('-S0' if g==old else '-S1')
        a=run(kit,x,label,'test','--project',project,'--blueprint',c['candidateId'],'--spec',g['specId'],
              '--results',x/'runs','--offline',code=int(actual!=expected))
        edge=a['checks'][0]['edge']
        assert a['specId']==g['specId'] and a['candidateId']==c['candidateId']
        assert (edge['gt'],edge['expected'])==(actual,expected)
        assert a['status']==('PASS' if actual==expected else 'FAIL')
        rows.append(dict(label=label,run=a['runId'],spec=a['specId'],candidate=a['candidateId'],
                         design=c['designId'],actual=actual,expected=expected,status=a['status']))
        save(x/'matrix.json',rows)
    assert len({row['run'] for row in rows})==4
if __name__=='__main__':
    check(*(Path(p).resolve() for p in sys.argv[1:]))
