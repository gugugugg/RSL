"""Exercise one running commission, approved patch and cancellation from four unrelated clients."""
import argparse,json,sys,time,shutil,subprocess,os
from pathlib import Path
here=Path(__file__).resolve().parent
ap=argparse.ArgumentParser()
ap.add_argument('kit',type=Path)
ap.add_argument('out',type=Path)
args=ap.parse_args()
kit,x=args.kit.resolve(),args.out.resolve()
x.mkdir(parents=True,exist_ok=False)
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client,RslError
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'))
# Distinct working directories, with the ordinary project index linking the processes.
def save(name,data):
    p=x/(name+'.json')
    p.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
    return p
tool=kit/'rsl.bat'
cp=str(kit/'tools/lib/*')
folders={}
for route in ('java','cli','mcp','sdk','another'):
    folders[route]=x/route
    folders[route].mkdir()
subprocess.run(['javac','-encoding','UTF-8','-cp',cp,'-d',folders['java'],here/'CallPublic.java'],check=True)
java=['java','-Dfile.encoding=UTF-8','-cp',os.pathsep.join([cp,str(folders['java'])]),'CallPublic']
def call(sequence,key,op,**args):
    name=sequence+'-'+key
    path=save(name+'.input',args)
    if key in ('java','cli'):
        proc=subprocess.run([*java,op,path] if key=='java' else [tool,'api',op,'@'+str(path),'--json'],cwd=folders[key],capture_output=True)
        try:r=json.loads(proc.stdout.decode('utf-8-sig'))
        except Exception:raise ValueError(proc.stderr[-360:])
    else:
        try:r=clients[key].call(op,**args)
        except RslError as ex:r=ex.error
    save(name,r)
    print(name,op,r.get('status'),r.get('code',''),flush=True)
    return r
def connect(route):
    return Client([tool],cwd=folders[route],mcp=route!='sdk',journal=x/(route+'.jsonl'))
def await_state(user,job,predicate):
    while True:
        status=user.job_status(job,project=search)
        if predicate(status):return status
        if status['done']:raise RuntimeError(str(status)[:365])
        time.sleep(.06)
def submit(title):
    req=dict(project=str(search),entry="demo.twin.TwinDelay",test="demo.twin.Timing",
             variants=[{'gap':g} for g in range(2,68)],objectives=['volume','blocks'])
    row=call(title,'mcp','design_optimize',**req)
    job=row['jobId']
    assert job==row.get('rootJobId',job)
    await_state(sdk,job,lambda r:r['completedCount']>0)
    call(title+'-pause','sdk','job_pause',jobId=job,project=str(search))
    await_state(mcp,job,lambda r:r['status']=='PAUSED')
    return dict(jobId=job,project=str(search))
project=x/'source'
shutil.copytree(kit/'examples/twin',project,ignore=shutil.ignore_patterns('out','.rsl'))
search=x/'search'
shutil.copytree(project,search)
f=search/'src/twin.rsl'
s=f.read_text('utf8')
s=s.replace('machine TwinDelay {','machine TwinDelay(gap: PositiveInt = 2) {').replace('as b at (0, 0, 2)','as b at (0, 0, gap)')
assert 'as b at (0, 0, gap)' in s
f.write_text(s,'utf8')
bp=kit/'preview/twin-fail.rsbp'
original=json.loads((bp.with_name(bp.name+'.files')/'report.json').read_text('utf8'))
with connect('mcp') as mcp,connect('sdk') as sdk,connect('another') as other:
    clients=dict(mcp=mcp,sdk=sdk,another=other)
    base=call('source','mcp','project_inspect',project=str(project))
    before=dict(project=str(project),candidateId=original['candidateId'],blueprint=str(bp),baseRevision=base['revision'],
                changes=[dict(path='b.tail',before='3rt',value='2rt')],actor='lab')
    preview=call('first','cli','design_patch_preview',**before)
    assert preview['status']=='PREVIEW',str(preview)[:362]
    approved={**before,'rootJobId':preview['rootJobId'],'proposalId':preview['proposalId']}
    for key in ['mcp','sdk','java']:
        view=call('repeat',key,'design_patch_preview',**approved)
        for name in ('authorization','proposalId','changes','physicalChanges','requiredRuns','affectedEntries'):
            assert view.get(name)==preview.get(name),(key,name)
    for key in ['cli','java','sdk','mcp']:
        rejected=call('denied',key,'design_patch',**{**approved,'actor':'someone-else'})
        assert rejected.get('code')=='OUT_OF_SCOPE'
    result=call('applied','mcp','design_patch',**approved)
    assert result['parentCandidateId']==original['candidateId'] and result['specId']==original['specId']
    unique=set()
    for key in ['cli','java','sdk','mcp']:
        row=call('verified',key,'job_result',project=str(project),jobId=preview['rootJobId'])
        assert row['result']['candidateId']==result['candidateId'] and row['status']=='SUCCEEDED'
        assert row['budget']==result['budget']
        unique.add(row['jobId'])
    assert len(unique)==1
    # Running controllers can read a stable snapshot without spending the worker's budget.
    live=submit('pause')
    stopped=[call('paused',key,'job_status',**live) for key in ('cli','java','sdk','mcp')]
    assert all(r['status']=='PAUSED' and r['budget']==stopped[0]['budget'] for r in stopped)
    page=0
    events=[]
    for index in range(0,stopped[0]['eventCount'],3):
        route=('sdk','mcp','another')[page%3]
        part=call('page-'+str(page),route,'job_events',**live,after=index,limit=3)
        assert 0<len(part['events'])<=3 and part['next']==index+len(part['events'])
        events.extend(part['events'])
        page+=1
    assert [v['seq'] for v in events]==list(range(1,len(events)+1)) and len(events)==stopped[0]['eventCount']
    call('resume','java','job_resume',**live)
    await_state(sdk,live['jobId'],lambda r:r['completedCount']>stopped[0]['completedCount'])
    call('cancel','another','job_cancel',**live)
    await_state(mcp,live['jobId'],lambda r:r['done'])
    terminal=call('final','cli','job_result',**live)
    assert terminal['status']=='CANCELLED' and terminal['completedCount']>stopped[0]['completedCount']
    check=call('retained','java','design_query',project=str(search),candidateId=terminal['completed'][0]['candidateId'])
    assert check['candidateId']==terminal['completed'][0]['candidateId']
    # Close the process owning a paused worker. A clean disconnect must preserve its receipts.
    lost=submit('orphan')
    mcp.close()
    after=await_state(other,lost['jobId'],lambda r:r['done'])
    disconnected=call('recover','another','job_result',**lost)
    assert disconnected['status']=='INTERRUPTED' and disconnected['completedCount']>=1
    assert disconnected['budget']==after['budget']
    reopened=call('retained','sdk','design_query',project=str(search),candidateId=disconnected['completed'][0]['candidateId'])
    assert reopened['candidateId']==disconnected['completed'][0]['candidateId']
    summary=dict(status="PASS",candidateId=original['candidateId'],specId=original['specId'],child=result['candidateId'],
                 physicalChanges=result['physicalChanges'],proposalId=preview['proposalId'],patchRoot=preview['rootJobId'],
                 liveRoot=live['jobId'],eventPages=page,events=len(events),cancelled=terminal['status'],
                 retained=terminal['completedCount'],lostRoot=lost['jobId'],lost=disconnected['status'],
                 recovered=disconnected['completedCount'])
    save('verification',summary)
    print(summary,flush=True)
