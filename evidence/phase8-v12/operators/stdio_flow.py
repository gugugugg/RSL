"""Use a public stdio connection from two unrelated working directories."""
from pathlib import Path
import json, os, shutil, sys, time
kit,root=(Path(p).resolve() for p in sys.argv[1:3])
root.mkdir(parents=True)
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client, RslError
project=root/'夜航信号'
shutil.copytree(kit/'examples/twin',project,ignore=shutil.ignore_patterns('out','.rsl'))
f=project/'rsl.toml'
f.write_text(f.read_text('utf8').replace('demo.twin.TwinDelay','atelier.quay.QuaySignals')
             .replace('demo.twin','atelier.quay').replace('b.tail','berth.armed'),'utf8')
(project/'src/twin.rsl').rename(project/'src/night.rsl')
source=Path(__file__).with_name('quay.rsl').read_text('utf8')
(project/'src/night.rsl').write_text(source,'utf8')
for d in ['接入甲','接入乙']:(root/d).mkdir()
def save(key,data):
    (root/(key+'.json')).write_text(json.dumps(data,ensure_ascii=False,indent=2),'utf8')
    return data
def call(c,op,key,**data):
    r=c.call(op,project=project,**data)
    save(key,r)
    print(key,r.get('status'),r.get('code'),flush=True)
    return r
def finish(c,job,key):
    while not c.job_status(job['jobId'],project=project)['done']:time.sleep(.7)
    r=save(key,c.job_result(job['jobId'],project=project))['result']
    print(key,r.get('status'),r.get('code'),str(r.get('message',''))[:130],flush=True)
    return r
def snapshot():
    return {str(f.relative_to(project)):(f.stat().st_size,f.stat().st_mtime_ns)
            for f in project.rglob('*') if f.is_file()}
def instance(s):
    return Client([str(kit/'rsl.bat')],cwd=root/('接入'+s),mcp=True,journal=root/(s+'.jsonl'))
with instance('甲') as c:
    pid=c.pid
    tools={t['name']:t for t in c.tools()}
    assert tools['design_diagnose']['annotations']['readOnlyHint']
    assert tools['design_diagnose']['inputSchema']['required']==['project','report']
    base=call(c,'project_inspect','project')
    search=call(c,'library_search','catalog',query='Marker',version='26.4.1')
    inputs=dict(test='QuayBoarding',revision=base['revision'],profileId=base['profileId'])
    checked=call(c,'design_check','check',**inputs)
    parent=call(c,'design_compile','built',**inputs)
    assert parent['status']==checked['status']=='STATIC_OK'
    root_id=parent['rootJobId']
    old=finish(c,c.sim_run(parent['blueprint'],project=project,spec_id=parent['specId'],
                            root_job_id=root_id,offline=True),'initial')
    assert old['status']=='FAIL'
    reference=dict(report=old['runId'])
    before=snapshot()
    why=save('diagnosed',c.design_diagnose(project,old['runId']))
    assert before==snapshot() and 'jobId' not in why
    assert why['status']=='FAIL' and why['diagnostics'] and why['candidates'][0]['runId']==old['runId']
    permission=dict(actor='docks',authorization={'paths':['berth.armed']},root_job_id=root_id)
    draft=save('draft',c.design_repair_preview(project,old['runId'],**permission))
    assert draft['status']=='PREVIEW',str(draft)[:400]
    proposal=draft['lastPreview']
    assert proposal['applicable'] and len(proposal['physicalChanges'])==1
    assert proposal['physicalChanges'][0]['sourcePath']=='berth.armed'
    assert len(list((project/'out/candidates').glob('*/candidate.rsbp')))==1
    assert (project/'src/night.rsl').read_text('utf8')==source
with instance('乙') as c:
    assert c.pid!=pid
    claim=c.design_repair(project,old['runId'],proposal_id=proposal['proposalId'],offline=True,**permission)
    assert claim['jobId']==root_id
    final=finish(c,claim,'submitted')
    assert final['status']=='PASS' and final['stopReason']=='SATISFIED',str(final)[:400]
    reproduced,fresh=final['attempts']
    assert reproduced['status']=='FAIL' and fresh['status']=='PASS'
    assert old['candidateId']==reproduced['candidateId']!=fresh['candidateId']
    assert parent['specId']==old['specId']==reproduced['specId']==fresh['specId']
    assert len({old['runId'],reproduced['runId'],fresh['runId']})==3
    assert final['physicalChanges']==proposal['physicalChanges']
    after=c.design_diagnose(project,old['runId'],candidate_id=parent['candidateId'])
    assert why['diagnostics']==after['diagnostics'] and after['status']=='FAIL'
    try:
        c.design_diagnose(project,old['runId'],candidate_id=fresh['candidateId'])
        raise AssertionError('unrelated candidate accepted')
    except RslError as error:
        mismatch=save('mismatch',error.error)
        assert mismatch['code']=='CANDIDATE_MISMATCH',mismatch
    assert (project/'src/night.rsl').read_text('utf8')==source
    def brief(run):return {k:run[k] for k in ('runId','candidateId','specId','status')}
    summary=dict(status='PASS',tools=len(tools),transport='stdio',processes=[pid,c.pid],rootJobId=root_id,
        readOnly=True,sourcePreserved=True,wrongCandidate=mismatch['code'],target=why['target'],
        initial=brief(old),reproduction=brief(reproduced),fresh=brief(fresh),physicalChanges=final['physicalChanges'])
    save('verification',summary)
    print(summary,flush=True)
