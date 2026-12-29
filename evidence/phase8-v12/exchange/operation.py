"""Exercise the mounted library compositions on independent stock servers."""
from pathlib import Path
import sys,json,os,shutil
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

kit,source,x=(Path(v).resolve() for v in sys.argv[1:4])
os.environ.update(RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'),RSL_JOBS=str(x/'jobs'),RSL_LIBRARY=str(kit/'library'))
p=x/'assembly'
if not p.exists():
    for filename in ['rsl.toml','rsl.lock','src/proving.rsl','profiles/target.json']:
        (p/filename).parent.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(source/'workshop'/filename,p/filename)
    with (p/'src/proving.rsl').open('a',encoding='utf8') as stream:
        print(Path(__file__).with_name('journey.rsl').read_text('utf8'),file=stream)
def simulate(name):
    build=run(kit,x,name+'-compile','compile','--project',p,'--test',name)
    ref='Shuttle' if name=='Journey' else name
    before=read(source/'results'/(ref+'.json'))
    assert build['counts']==before['counts'] and build['cells']==before['cells']
    row=run(kit,x,name,'test','--project',p,'--blueprint',build['blueprint'],'--spec',build['spec'],'--offline',code=None)
    if row['status']!='PASS':
        print(str(row.get('site',row.get('diagnostics',row.get('message'))))[:306]);return
    assert row['candidateId']==build['candidateId']
    obs=read(Path(row['report']).with_name('observations.json'))
    first=obs['trials'][0]
    facts={k:row[k] for k in ['runId','profileId','specId','candidateId','status','assertions','designId']}
    facts.update(cells=build['cells'],signals=len(first['samples']),events=len(first['events']),materialCounts=build['counts'])
    if name!='Journey':
        inv=obs['initialContentsByTrial'][0][0]['inventory']
        assert any(item.get('slot')==22 and item.get('count')==37 for item in inv)
        facts['initialInventory']=inv
    if name=='Workshop':
        facts['firstRise']=next(t['gt'] for t in first['samples'] if t['phase']=='pre' and t['values']['dst']>0)
        assert facts['firstRise']==6
    if name=='Journey':
        facts['transit']=[i for i in first['events'] if any(k in i['kind'].lower() for k in ['portal','dimension','item','move','inject','arriv','teleport'])]
        print('events',sorted({i['kind'] for i in first['events']}))
    save(x/(name+'.json'),facts)
for name in sys.argv[4:] or ['Workshop','Collection','Journey']:simulate(name)
if all((x/(n+'.json')).is_file() for n in ['Workshop','Collection','Journey']):
    save(x/'verification.json',{'status':'PASS','runs':[read(x/(n+'.json')) for n in ['Workshop','Collection','Journey']]})
    print('PASS')
else:raise RuntimeError('Review missing report(s)')
