"""Run a fresh MCP session with one root. Arguments: unpacked RSL kit and new result directory."""
from pathlib import Path
import os, json, sys, time, shutil
kit,home=(Path(x).resolve() for x in sys.argv[1:])
home.mkdir(parents=True,exist_ok=False)
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),RSL_STATE_HOME=str(home/'state'),RSL_JOBS=str(home/'jobs'))
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client,RslError
def read(f):return json.loads(Path(f).read_bytes())
def write(f,value):
 f.write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n','utf8')
 return value
def log(*args):print(*args,flush=True)
p=home/'project'
kw={'project':str(p)}
shutil.copytree(kit/'examples/twin',p,ignore=shutil.ignore_patterns('out'))
src=p/'src/twin.rsl'
text=src.read_text('utf-8-sig')
assert text.count("Lane(tail = 3rt)")==1
src.write_text(text.replace("Lane(tail = 3rt)","Lane(tail = 2rt)"),'utf8',newline='\n')
def get(k):return read(home/(k+'.json'))
def put(k,v):return write(home/(k+'.json'),v)
def cached(k):return (home/(k+'.json')).is_file()
def finish(k,submit,observe=None):
 put('start-'+k,submit())
 job=get('start-'+k);assert job['jobId']==jid
 seen=0
 while True:
  x=c.job_status(jid,**kw)
  if x['done']:break
  if observe and not cached(k+'-active'):
   try:
    preview=c.job_result(jid,view='summary',limit=1,**kw)
    if preview.get('sealedCount',0)>seen:seen=preview['sealedCount'];log(k,'sealed',seen,preview['job']['status'])
    if seen>=observe and not preview['job']['done']:
     put(k+'-active',preview)
     if k=='stop':put('stop-request',c.job_cancel(jid,**kw))
   except RslError as err:
    put('interim-'+k,err.error)
  time.sleep(.21)
 r=put(k,c.job_result(jid,**kw))
 log('done',k,r['status'],r['attempt'],r.get('budget',{}).get('counts',{}).get('SIMULATION'),str(r.get('error',''))[:203])
 return r
def summary(k,**over):
 q=put(k+'-summary',c.job_result(jid,**kw,view='summary',attempt=get(k)['attempt'],limit=1,**over))
 log('summary',k,q['job']['status'],q['sealedCount'],q.get('verdict'),q.get('unfinishedCount'),str(q.get('firstProblem'))[:80])
 return q
def pages(k,first):
 q=first;members=[]
 while True:
  members+=q['members']
  if q['next']is None:break
  q=c.job_result(jid,**kw,view='summary',limit=1,attempt=first['attempt'],offset=q['next'],page_ref=q['pageRef'])
  assert q['pageRef']==first['pageRef']
  assert q['job']['status']==first['job']['status']and q['job']['done']==first['job']['done']
  assert q['sealedCount']==first['sealedCount']
 put(k+'-last',q)
 return members
with Client([str(kit/'rsl.bat')],cwd=home,mcp=True)as c:
 put('compile',c.design_compile(**kw,test='Timing'))
 b=get('compile')
 assert b['status']=='STATIC_OK'
 jid=b['rootJobId']
 common=dict(**kw,blueprint=b['blueprint'],root_job_id=jid,offline=True,spec=b['spec'])
 first=finish('single',lambda:c.sim_run(**common))
 assert first['result']['status']=='PASS'
 start=summary('single')
 assert start['sealedCount']==1 and start['verdict']=='PASS'
 opts=[dict(trial='default')]+[dict(trial='default',inputs=[dict(gt=0,port=q,value=False)])for q in ['inB','inA']]
 batch=finish('batch',lambda:c.sim_batch(**common,cases=opts),2)
 assert batch['status']=='SUCCEEDED',str(batch.get('error',''))[:185]
 assert batch['result']['baseSpecId']==b['specId']
 submissions=batch['result']['completed']
 assert [e['status']for e in submissions]==['PASS','ERROR','ERROR']
 past=get('batch-active')
 previous=pages('during',past)
 assert len(previous)==2 and [m['caseIndex']for m in previous]==[0,1]
 latest=get('during-last')['latestJob']
 assert latest['done']and not past['job']['done']
 q=summary('batch')
 members=pages('complete',q)
 assert len(members)==3 and q.get('verdict') is None
 assert [x['caseIndex']for x in members]==[0,1,2]
 assert all(x['baseSpecId']==b['specId']for x in members)
 assert len(set(x['runId']for x in members))==3
 for x in members:
  same=c.sim_run(**kw,report=x['runId'])
  assert x['verdict']==same['status']
 lead=submissions[0]['runId']
 restored=finish('branch',lambda:c.sim_branch(lead,4,[dict(port='inA',value=False)],**kw,trial='default',root_job_id=jid,offline=True))
 child=restored['result']
 assert child['status']=='ERROR' and child['branch']['comparison']=='MATCH'
 assert c.sim_run(**kw,report=child['runId'])['status']==child['status']
 retry=finish('retry',lambda:c.sim_run(**common))
 assert retry['result']['status']=='PASS' and retry['result']['runId']!=first['result']['runId']
 q=summary('retry')
 assert q['verdict']=='PASS'and q['sealedCount']==1
 stopped=finish('stop',lambda:c.sim_batch(**common,cases=opts),1)
 assert stopped['status']=='CANCELLED'
 partial=summary('stop')
 assert 0<partial['sealedCount']<3 and partial.get('verdict')is None and partial['unfinishedCount']>0
 assert pages('stopped',partial)[0]['verdict']=='PASS'
 try:
  c.sim_run(**common)
  raise AssertionError('Unexpected dispatch of a cancelled root')
 except RslError as exc:
  assert 'cancelled'in str(exc).lower(),str(exc)
  put('declined',exc.error)
 assert summary('stop')['sealedCount']==partial['sealedCount']
 assert pages('again',past)==previous
 assert summary('single')['members'][0]['runId']==first['result']['runId']
 runs=[read(d)for d in (p/'out/runs').glob('run-*/report.json')]
 total=sum(r['advancedGt']for r in runs)
 assert total==stopped['budget']['counts']['SIMULATION']
 log('all',len(runs),total,[(r['attempt'],r.get('caseIndex'),r['status'])for r in runs])
 put('accepted',dict(job=jid,usage=total,members=[{k:r.get(k)for k in ('runId','baseSpecId','specId','attempt','caseIndex','status','advancedGt')}for r in runs],active=[x['caseIndex']for x in previous],afterCancel=partial['sealedCount'],terminalRejected=True))
