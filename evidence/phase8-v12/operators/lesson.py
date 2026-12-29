"""Execute the first handmade project from docs/language.md in an empty working directory."""
from pathlib import Path
import os,json,sys,subprocess,re,shutil
kit,x=(Path(i).resolve() for i in sys.argv[1:])
from pathlib import Path
import json,os,sys,subprocess,shutil,zipfile,time
def read(path):
    return json.loads(Path(path).read_text('utf-8-sig'))
def save(path,data):
    path=Path(path)
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
def run(kit,output,key,*args,code=0,verbose=True):
    env=dict(os.environ,PYTHONUTF8='1',PYTHONDONTWRITEBYTECODE='1',RSL_LIBRARY=str(kit/'library'))
    cmd=list(map(str,[kit/'rsl.bat',*args,'--json']))
    t=time.monotonic()
    p=subprocess.run(cmd,cwd=kit,capture_output=True,env=env)
    try: result=json.loads(p.stdout.decode('utf-8-sig'))
    except Exception:
        print(p.stdout[:230],p.stderr[-420:])
        raise
    if output:
        save(output/'responses'/(key+'.json'),result)
        with (output/'calls.jsonl').open('a',encoding='utf8') as f:
            print(json.dumps(dict(label=key,seconds=round(time.monotonic()-t,3),returncode=p.returncode,command=cmd),ensure_ascii=False),file=f)
    if verbose:
        print(key,p.returncode,result.get('status'),result.get('specId',''),result.get('runId',''),str(result.get('message',result.get('diagnostics','')))[:185],flush=True)
    if code is not None and p.returncode!=code: raise AssertionError((key,code,p.returncode,str(result)[:850]))
    return result
def copy_project(src,dst,kit):
    dst.mkdir(parents=True,exist_ok=False)
    for name in ('src','tests','lib','rsl.toml','rsl.lock'):
        f=src/name
        if f.is_dir():shutil.copytree(f,dst/name)
        elif f.exists():shutil.copy2(f,dst/name)
    shutil.copytree(kit/'examples/twin/profiles',dst/'profiles')
    if not (dst/'rsl.lock').exists():shutil.copy2(kit/'examples/twin/rsl.lock',dst/'rsl.lock')
    return dst

os.environ.update(RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'))
text=(kit/'docs/language.md').read_text('utf-8-sig')
source=re.search(r'```rsl\n(.*?)```',text,re.S)[1]
manifest=re.search(r'```toml\n(.*?)```',text,re.S)[1]
project=x/'work/bank'
(project/'src').mkdir(parents=True)
shutil.copytree(kit/'examples/twin/profiles',project/'profiles')
shutil.copyfile(kit/'examples/twin/rsl.lock',project/'rsl.lock')
(project/'rsl.toml').write_text(manifest,'utf8')
summary=[]
for delay,state in [(2,'PASS'),(3,'FAIL')]:
    (project/'src/bank.rsl').write_text(source.replace('tail: Duration = 2rt',f'tail: Duration = {delay}rt'),'utf8')
    check=run(kit,x,f'check{delay}','check','--project',project)
    trial=run(kit,x,f'compile{delay}','compile','--project',project,'--test','FirstLane')
    assert trial['cells']==32 and [p['name'] for p in trial['ports']]==['start','finish']
    row=run(kit,x,f'lesson{delay}','test','--project',project,'--blueprint',trial['blueprint'],'--spec',trial['spec'],'--offline',code=None)
    assert row['status']==state and row['candidateId']==trial['candidateId']
    obs=read(Path(row['report']).with_name('observations.json'))
    seen=next(t['gt'] for t in obs['trials'][0]['samples'] if t['phase']=='pre' and t['values']['finish']>0)
    assert seen==4+2*delay
    summary.append(dict(tailRt=delay,finishGt=seen,cells=trial['cells'],**{f:row[f] for f in ['runId','specId','candidateId','status']}))
save(x/'verification.json',dict(status='PASS',cases=summary))
print(summary)
