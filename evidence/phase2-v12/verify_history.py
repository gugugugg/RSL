"""Check group history and sample accounting using the two actual retests from cross."""
from pathlib import Path
import copy, sys, shutil, os
from verify_stage2 import read, save, run, copy_project

def check(kit,cross,x):
    x.mkdir(parents=True,exist_ok=False)
    os.environ['RSL_STATE_HOME']=str(x/'state')
    one,two,new=[read(cross/'responses'/(s+'.json')) for s in ('cli-spec','cli-run','cli-fresh')]
    assert one['specId']==two['specId']!=new['specId']
    assert one['bindings']==two['bindings']==new['bindings']
    # Only copy the saved history. The original project and its index are not needed.
    runs=x/'runs'
    for group in (one,two,new):
        for item in [group,*group['members']]:
            name=item['runId']
            shutil.copytree(cross/'runs'/name,runs/name,ignore=shutil.ignore_patterns('*.log','profile.json','server'))
    original=runs/one['runId']
    history=original/'report.json'
    group=read(history)
    old=original/'acceptance.json'
    fresh=runs/new['runId']/'acceptance.json'
    bp=runs/one['members'][0]['runId']/'candidate.rsbp'
    project=copy_project(kit/'examples/retake',x/'project',kit)
    def judge(key,**kw):
        return run(kit,x,key,'test','--project',project,'--report',original,**kw)
    def reuse(key,*extra,requested=old):
        return run(kit,x,key,'reuse',bp,'--project',project,'--spec',requested,'--parent',bp,
                   '--parentSpec',old,*extra)['evidenceReuse']
    assert judge('intact')['status']=='PASS'
    refs=x/'refs.json'
    save(refs,[str(original),str(original)])
    count=reuse('duplicate','--reports','@'+str(refs))
    assert count['allowed'] and count['independentSamples']==count['applicableSamples']==2,count
    for key,opts in [('fresh',dict()),('other-spec',dict(requested=fresh))]:
        refused=reuse(key,'--report',original,*(['--fresh'] if key=='fresh' else []),**opts)
        assert not refused['allowed'] and refused['applicableSamples']==0,refused
        assert read(x/'responses'/(key+'.json'))['physicalReuse']['equivalent']
    swapped=copy.deepcopy(group)
    swapped['members'][1]=copy.deepcopy(two['members'][1])
    save(history,swapped)
    assert 'GROUP_RUN_MISMATCH' in str(judge('mixed',code=2))
    rejected=reuse('mixed-reuse','--report',original)
    assert not rejected['allowed'] and rejected['applicableSamples']==0 and rejected['rejected']
    member=swapped['members'][1]
    for key in ('rootJobId','groupRunId'):
        member[key]=one[key]
    save(history,swapped)
    altered=runs/member['runId']/'report.json'
    stub=read(altered)
    save(altered,dict(stub,rootJobId=one['rootJobId'],groupRunId=one['runId']))
    assert 'RECEIPT_MISMATCH' in str(judge('renamed',code=2))
    save(altered,stub)
    save(history,dict(group,bindings={}))
    assert 'ROLE_MISMATCH' in str(judge('unbound',code=2))
    save(history,group)
    file=project/'src/rack.rsl'
    file.write_text(file.read_text('utf8').split('testbench')[0].replace('as arrival','as signalNow'),encoding='utf8')
    other=run(kit,x,'changed','compile','--project',project,'--out',x/'build')
    err=run(kit,x,'lost-port','test','--project',project,'--blueprint',other['blueprint'],
            '--spec',old,'--offline','--results',x/'rejected',code=2)
    assert 'arrival' in str(err) and not (x/'rejected').exists(),err
    save(x/'verification.json',dict(status='PASS',independent=count['independentSamples'],
        controls=['fresh','other-spec','mixed','mixed-reuse','renamed','unbound','lost-port']))
if __name__=='__main__':
    check(*(Path(p).resolve() for p in sys.argv[1:]))
