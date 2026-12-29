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

kit,x,portable=map(lambda a:Path(a).resolve(),sys.argv[1:4])
portable.mkdir(parents=True,exist_ok=False)
for name,folder in [('twin-fail','twin'),('twin-pass','repair')]:
    p=x/folder
    dest=portable/name
    dest.mkdir()
    rid=read(p/'report.json')['runId']
    files=('candidate.rsbp','profile.json','scenario.json','report.json','observations.json','profile-check.json','site.json','execution.json','gametest.xml','acceptance.json','reservation.json','tick-usage.json','native-started.json','history.rsev','installation.json')
    for file in files:
        origin=x/'runs'/rid/file
        if (p/file).is_file():assert (p/file).read_bytes()==origin.read_bytes(),file
        shutil.copy2(origin,dest/file)
    if folder=='repair':
        shutil.copy2(p/'edits.json',dest/'edits.json')
        summary=read(p/'patch.json')
        save(dest/'patch-details.json',{k:summary[k] for k in ('baseRevision','revision','specId','parentCandidateId','candidateId','physicalChanges','instanceChanges','sourceChanges','proposalId','authorization') if k in summary})
for file in ('verification.json','difference.json','permissions.json','forged-verdict.json'):
    shutil.copy2(x/file,portable/file)
archive=portable/'twin-pass.rsproj'
rid=read(x/'repair/report.json')['runId']
save(x/'package-runs.json',[rid])
result=run(kit,x,'package','pack',archive,'--project',x/'original','--blueprint',x/'repair/candidate.rsbp','--spec',x/'repair/scenario.json','--runs','@'+str(x/'package-runs.json'))
print(result.get('included'),str(result.get('omitted'))[:185],result['memberCount'])
with zipfile.ZipFile(archive) as z:
    assert not z.testzip()
    assert z.read('out/candidates/selected.rsbp')==(portable/'twin-pass/candidate.rsbp').read_bytes()
    assert b'tail = 2rt' in z.read('src/twin.rsl')
    assert json.loads(z.read('out/runs/'+rid+'/report.json'))['runId']==rid
    for n in z.namelist():
        assert not any(part.lower() in {'saves','world','worlds','secrets','credentials','config','logs'} for part in Path(n).parts)
print('PASS',rid,archive)
