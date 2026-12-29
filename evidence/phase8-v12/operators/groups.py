"""Replay the old, renamed counterexamples against one package. All worlds are created by the public CLI."""
from pathlib import Path
import sys, os, json, shutil, zipfile, subprocess, time

source=Path(__file__).resolve().parents[3]
kit=Path(sys.argv[1]).resolve()
out=Path(sys.argv[2]).resolve()
case=sys.argv[3]
queue=[sys.executable,'-B',str(Path(sys.argv[4]).resolve())] if len(sys.argv)>4 else []
os.environ['RSL_LIBRARY']=str(kit/'library')
out.mkdir(parents=True,exist_ok=False)
p=out/'client'
p.mkdir()
fixture='regression' if case in ('fixed','roles') else case
with zipfile.ZipFile(source/'evidence/review-v11/复核材料.zip') as z:
    prefix=f'root/cases/{fixture}/'
    for name in z.namelist():
        if not name.startswith(prefix): continue
        rel=name[len(prefix):]
        if not (rel=='rsl.toml' or rel.startswith(('src/','tests/','lib/')) and rel.endswith('.rsl')):continue
        path=p/rel
        path.parent.mkdir(parents=True,exist_ok=True)
        path.write_text(z.read(name).decode('utf-8-sig').replace('\r',''),encoding='utf8')
if case=='env-only':
    # Two unrelated old inventory tests predate the mandatory batch name.
    old=p/'src/validation.rsl'
    text=old.read_text('utf8')
    updated=text.replace('inject stack(mc.emerald, 4) into dut.rack.shelf[1, 1, 0]\n',
                         'inject stack(mc.emerald, 4) into dut.rack.shelf[1, 1, 0] as trialGoods\n')
    assert updated.split('testbench EnvironmentOnly')[1]==text.split('testbench EnvironmentOnly')[1]
    old.write_text(updated,'utf8')
shutil.copytree(kit/'examples/twin/profiles',p/'profiles')
shutil.copy2(kit/'examples/twin/rsl.lock',p/'rsl.lock')

def save(path,data):
    path.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
def call(label,op,live=False,**args):
    args['project']=str(p)
    request=out/(label+'.request.json')
    save(request,args)
    cmd=[*(queue if live else []),str(kit/'rsl.bat'),'api',op,'@'+str(request),'--json']
    start=time.monotonic()
    proc=subprocess.run(cmd,cwd=kit,capture_output=True)
    t=proc.stdout.decode('utf-8-sig')
    if t.startswith('running engine-'): t=t.split('\n',1)[1]
    try:result=json.loads(t)
    except Exception:print(t[:260],proc.stderr[-466:]);raise
    with (out/'calls.jsonl').open('a',encoding='utf8') as stream:
        print(json.dumps(dict(op=op,label=label,seconds=round(time.monotonic()-start,3),code=proc.returncode,cmd=cmd),ensure_ascii=False),file=stream)
    save(out/(label+'.json'),result)
    print(label,result.get('status'),result.get('stopReason'),str(result.get('message',''))[:183],flush=True)
    return result

if case=='env-only':
    body=call('body','design_compile',test='EnvironmentOnly')
    env=call('env','sim_run',True,test='EnvironmentOnly',blueprint=body['blueprint'])
    assert env['status']=='PASS' and 'fixtureId' in env
elif case=='no-spec':
    for k,entry in [('missing','demo.other.Missing'),('unknown','audit.lab.Missing')]:
        fail=call(k,'design_compile',entry=entry)
        assert fail['status']=='ERROR' and not fail.get('candidateId')
    valid=call('allowed','design_compile',entry='audit.lab.Relay')
    assert valid['status']=='STATIC_OK' and not valid.get('specId')
elif case=='other-target':
    result=call('refused','design_compile',entry='demo.logic.Counter',test='Truth')
    assert result['status']=='ERROR' and result['code']=='WRONG_TARGET'
else:
    comparison=case=='roles'
    old=call('candidate','design_compile',test='Deadline')
    if case=='extended':
        first=call('first','sim_run',True,test='Deadline',blueprint=old['candidateId'],rootJobId=old['rootJobId'])
        selection=dict(blueprint=old['candidateId'],report=first['runId'],rootJobId=old['rootJobId'])
    else:
        if comparison:
            other=call('other','design_compile',test='Guard')
            options=dict(group={'all':[{'test':'Deadline','role':'pier'},{'test':'Guard','role':'dock'}]},bindings={'pier':old['candidateId'],'dock':other['candidateId']})
        else:
            options=dict(group={'all':['Deadline','Guard']},blueprint=old['candidateId'])
        first=call('first','sim_run',True,rootJobId=old['rootJobId'],**options)
        assert [m['status'] for m in first['members']]==['FAIL','PASS']
        selection=dict(blueprint=old['candidateId'],report=first['members'][0]['runId'],rootJobId=old['rootJobId'])
    assert first['status']=='FAIL'
    located=call('located','design_diagnose',**selection)
    assert located['diagnostics'][0]['source']['path']=='path.lag'
    preview=call('preview','design_repair_preview',**selection)
    assert preview['status']=='PREVIEW' and len(preview['physicalChanges'])==1
    result=call('repair','design_repair',True,proposalId=preview['lastPreview']['proposalId'],**selection)
    fresh=result['attempts'][-1]
    assert len(result['attempts'])==2 and result['attempts'][0]['status']=='FAIL'
    assert result['candidates'][0]['candidateId']!=selection['blueprint']
    assert len({a['specId'] for a in result['attempts']}|{located['candidates'][0]['specId']})==1
    assert fresh['runId']!=result['attempts'][0]['runId']
    if case=='fixed':
        assert result['status']=='FAIL' and result['stopReason']=='UNSATISFIED'
        assert [m['status'] for m in fresh['members']]==['PASS','FAIL']
        assert len(set(fresh['bindings'].values()))==1
    else:
        assert result['status']=='PASS' and result['stopReason']=='SATISFIED'
    if comparison:
        assert [m['status'] for m in fresh['members']]==['PASS','PASS']
        assert fresh['bindings']['dock']==other['candidateId'] and fresh['bindings']['pier']!=old['candidateId']
    job=call('job','job_result',jobId=selection['rootJobId'])
    assert job['budget']['counts']['SIMULATION']==result['budget']['counts']['SIMULATION']
print(case,'verified',flush=True)
