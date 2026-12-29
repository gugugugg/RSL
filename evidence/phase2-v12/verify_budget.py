"""Run the R209 public client scenarios against an unpacked distribution from the workspace."""
import sys,os,time,json,shutil,subprocess
from pathlib import Path
here=Path(__file__).resolve().parent
kit=Path(sys.argv[1]).resolve()
run=Path(sys.argv[2]).resolve()
run.mkdir(parents=True,exist_ok=False)
sys.dont_write_bytecode=True
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client, RslError
sys.path.insert(0,str(here/'support' if (here/'support/verify_jobs.py').is_file() else here.parents[1]/'scripts'))
import verify_jobs
print(run,flush=True)
src=run/'project'
shutil.copytree(kit/'examples/twin',src,ignore=shutil.ignore_patterns('out','.rsl'))
file=src/'src/twin.rsl'
body=file.read_text(encoding='utf-8').replace('machine TwinDelay {','machine TwinDelay(gap: PositiveInt = 2) {').replace('place Lane(tail = 3rt) as b at (0, 0, 2)','place Lane(tail = 2rt) as b at (0, 0, gap)')
body += """
structure GraniteSurvey(width: PositiveInt) {
    size = Size(width, 2, 5)
    up = +Y
    origin = Pos(0, 0, 0)
    default anchor axis = Pos(0, 0, 0)
    self[0..<width, 0, 0..<5] = mc.stone
}
"""
file.write_text(body,encoding='utf-8')
cmd=['java','-Dfile.encoding=UTF-8','-cp',str(kit/'tools/lib/*'),'dev.rsl.tools.Main']
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),RSL_STATE_HOME=str(run/'state'))
def save(label,d):
    (run/(label+'.json')).write_text(json.dumps(d,ensure_ascii=False,indent=2),encoding='utf-8')
def cli(label,*args,env=None):
    r=subprocess.run([*cmd,*map(str,args),'--json'],env=env,cwd=run,capture_output=True)
    if not r.stdout: raise RuntimeError(r.stderr.decode('utf-8','replace'))
    result=json.loads(r.stdout.decode('utf-8'))
    save(label,result)
    print(label,result.get('status'),result.get('code'),result.get('budget',{}).get('used'),result.get('rootJobId'),flush=True)
    return result
def take(d,status):
    if d.get('status')!=status:raise AssertionError(str(d)[:1200])
    if 'budget' in d:
        b=d['budget']
        assert b['allocated']+b['remaining']+b['used']==b['limits']['work']
    return d
def status(client,key):
    return client.call('job_status',jobId=key)
def verify(src):
    a=take(cli('small','compile','demo.twin.GraniteSurvey','--project',src,'--parameters','{"width":7127}','--budget','{"work":47,"candidates":1}'),'BUDGET_EXHAUSTED')
    assert a['budget']['used']==47 and 'CANDIDATE' not in a['budget']['counts'] and a['budget']['counts']['REGION']>0
    assert not (src/'out/candidates').exists()
    with Client(cmd,cwd=run,mcp=True,journal=run/'mcp.jsonl') as m,Client(cmd,cwd=run,journal=run/'sdk.jsonl') as sdk:
        k=a['jobId']
        assert status(m,k)['budget']==status(sdk,k)['budget']==a['budget']
        r=m.call('job_result',jobId=k)
        assert r['unfinished'] and not r['completed']
        save('exhausted-read',r)
        t=take(sdk.call('design_compile',project=src,entry='demo.twin.GraniteSurvey',parameters={'width':3},rootJobId=k),'BUDGET_EXHAUSTED')
        assert t['budget']['used']==a['budget']['used']
        structure=take(cli('first-ir','ir','demo.twin.GraniteSurvey','--project',src,'--stage','structure','--parameters','{"width":7}','--budget','{"work":2048,"candidates":1}','--out',run/'structure.json'),'IR_OK')
        k=structure['jobId']
        prior=status(sdk,k)
        rd=take(m.call('design_ir',{'from':run/'structure.json'}),'IR_OK')
        cmp=take(sdk.call('design_ir',{'from':run/'structure.json','compare':run/'structure.json'}),'IR_OK')
        assert rd['rootJobId']==k==cmp['rootJobId'] and status(m,k)==prior
        logical=take(sdk.call('design_ir',{'from':run/'structure.json','stage':'logic','out':run/'logic.json'}),'IR_OK')
        layout=take(m.call('design_ir',{'from':run/'logic.json','stage':'layout','out':run/'layout.json'}),'IR_OK')
        physical=take(cli('physical-ir','ir','--from',run/'layout.json','--stage','physical','--blueprint',run/'physical.rsbp','--out',run/'physical.json'),'IR_OK')
        chain=[structure,logical,layout,physical]
        assert all(r['rootJobId']==k for r in chain)
        assert [r['attempt'] for r in chain]==[1,2,3,4]
        assert physical['budget']['counts']['CANDIDATE']==1,physical
        save('ir-chain',chain)
        other={**os.environ,'RSL_STATE_HOME':str(run/'offline')}
        lost=take(cli('offline','ir','--from',run/'layout.json','--stage','physical','--out',run/'missing.json',env=other),'ERROR')
        assert lost['code']=='IR_ROOT_JOB_MISSING' and not (run/'missing.json').exists()
        fresh=take(cli('offline-new','ir','--from',run/'layout.json','--stage','physical','--new-task','--out',run/'new.json',env=other),'IR_OK')
        assert fresh['rootJobId']!=k and fresh['budget']['counts']['CANDIDATE']==1
        original=take(cli('original','compile','demo.twin.TwinDelay','--project',src,'--test','demo.twin.Timing','--budget','{"candidates":1}'),'STATIC_OK')
        assert original['budget']['counts']['CANDIDATE']==1
        key=original['jobId']
        archive=Path(original['blueprint']).parent/'ir'
        assert {json.loads(f.read_text(encoding='utf-8'))['rootJobId'] for f in archive.glob('*.json')}=={key}
        no=take(m.call('design_ir',{'from':archive/'layout.json','stage':'physical','out':run/'unexpected.json'}),'BUDGET_EXHAUSTED')
        assert no['rootJobId']==key and no['budget']['counts']['CANDIDATE']==1
        save('single-candidate',m.job_result(key))
        denied=take(sdk.call('assistant_generate',project=src,entry='demo.twin.Lane',test='demo.twin.Timing',budget={'simulationTicks':1}),'ERROR')
        assert 'WRONG_TARGET' in str(denied)
        for name in ('Lane','demo.twin.Lane'):
            explicit=take(sdk.call('assistant_generate',project=src,target=name,test='demo.twin.Timing',budget={'simulationTicks':1}),'ERROR')
            assert 'WRONG_TARGET' in str(explicit)
            save('target-'+name,explicit)
        partial=take(sdk.call('assistant_generate',project=src,entry='demo.twin.TwinDelay',test='demo.twin.Timing',budget={'simulationTicks':1,'candidates':1}),'BUDGET_EXHAUSTED')
        record=m.job_result(partial['jobId'])
        assert record['completed'][0]['candidateId']==partial['candidates'][0]['candidateId'] and record['unfinished'] and partial['budget']['counts']['CANDIDATE']==1
        save('partial-assistant',record)
        normal,events,_=verify_jobs.optimize(sdk,src,False)
        cancel,cancel_events,_=verify_jobs.optimize(sdk,src,True)
        save('legacy-optimize',[normal,events,cancel,cancel_events])
        print('legacy optimize and cancel OK',flush=True)
        rr=take(sdk.call('design_patch',project=src,blueprint=original['blueprint'],baseRevision=original['revision'],changes=[{'path':'b.tail','value':'3rt'}],budget={'candidates':1}),'STATIC_OK')
        assert rr['budget']['counts']['CANDIDATE']==1
        save('patch',rr)
        task=sdk.design_optimize(project=src,entry='demo.twin.TwinDelay',test='demo.twin.Timing',
                                 variants=[{'gap':n} for n in range(2,13)],budget={'work':3000})
        job=verify_jobs.Job(m,task)
        while True:
            s=job.poll()
            if s['completedCount']>0:break
            assert not s['done'],s
            time.sleep(.01)
        m.job_pause(job.id)
        pause=job.wait(lambda s:s['status']=='PAUSED')
        sdk.close()
        paused=m.job_result(job.id)
        assert paused['status']=='INTERRUPTED' and paused['budget']==pause['budget'] and len(paused['completed'])>0,paused
        save('detached',paused)
        follow=take(m.call('design_compile',project=src,entry='demo.twin.TwinDelay',parameters={'gap':15},rootJobId=job.id),'STATIC_OK')
        assert follow['budget']['used']>pause['budget']['used'] and follow['budget']['limits']==pause['budget']['limits']
        recovered=m.job_result(job.id)
        assert len(recovered['completed'])==len(paused['completed'])+1 and recovered['attempts'][0]['status']=='INTERRUPTED'
        save('recovered',recovered)
        print('PASS',flush=True)
verify(src)

