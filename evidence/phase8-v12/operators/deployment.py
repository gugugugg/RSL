"""A09. Four independent callers use the same build on an isolated two-player test server."""
import argparse,contextlib,json,os,shutil,subprocess,sys,time
from pathlib import Path

here=Path(__file__).resolve().parent
ap=argparse.ArgumentParser()
ap.add_argument("kit",type=Path)
ap.add_argument("out",type=Path)
ap.add_argument("--blueprint",type=Path)
args=ap.parse_args()
kit,out=args.kit.resolve(),args.out.resolve()
bp=(args.blueprint or kit/'preview/twin-fail.rsbp').resolve()
assert bp.is_file()
out.mkdir(parents=True)
client=out/'external'
client.mkdir()
game=out/'game'
calls=out/'records'
calls.mkdir()
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client,RslError
os.environ.update(RSL_LIBRARY=str(kit/'library'),RSL_HOME=str(kit),RSL_STATE_HOME=str(out/'local-state'))
tool=kit/'rsl.bat'
def read(p):return json.loads(p.read_text('utf-8-sig'))
def save(p,data):
    temp=p.with_name(p.name+'.tmp')
    temp.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
    temp.replace(p)
def program(cmd,**kw):
    p=subprocess.run(cmd,cwd=client,capture_output=True,**kw)
    try:return json.loads(p.stdout.decode('utf-8-sig'))
    except ValueError:raise RuntimeError(p.stderr[-500:])
def record(name,obj):
    save(calls/(name+'.json'),obj)
    print(name,obj.get('status'),str(obj.get('error',''))[:145],flush=True)
    return obj
def command(transport,op,request):
    data=client/'request.json'
    save(data,request)
    if transport=="cli":
        return program([str(tool),'api',op,'@'+str(data),'--json'])
    return program(['java','-Dfile.encoding=UTF-8','-cp',os.pathsep.join([str(kit/'tools/lib/*'),str(client)]),
                    'CallPublic',op,str(data)])
def drive(mcp,python,p,stage):
    global old
    cid=p['candidateId']
    target=dict(name=p['name'],target=p['target'],mode=p['mode'],sessionId=p['ownerView'])
    if stage==1:
        schemas={v['name']:v for v in mcp.tools()}
        for key in ['projection_preview','build_status','build_plan','build_apply','build_resume','history_restore','design_patch_preview']:
            assert key in schemas
        assert schemas['projection_preview']['annotations']['readOnlyHint']
        assert not schemas['build_apply']['annotations']['readOnlyHint']
        save(calls/'discovery.json',list(schemas.values()))
        preview=record('preview',mcp.call('projection_preview',**target,blueprint=bp))
        plan=record('plan',mcp.call('build_plan',**target,candidateId=cid))
        assert preview['status']=='PREVIEW' and plan['status']=='PLANNED'
        assert plan['candidateId']==preview['candidateId']==cid
        return {k:plan[k] for k in ('placementId','planRevision')}
    id=p['placementId']
    who=dict(deploymentId=id,sessionId=p['workerView'])
    base=dict(placementId=id,planRevision=p['planRevision'],count=1,candidateId=cid)
    request=dict(placementId=id,sessionId=p['ownerView'],candidateId=cid)
    if stage in (2,5):
        denied=record('denied-'+str(stage),mcp.call('build_status',**who))
        assert denied['status']=='FORBIDDEN' and set(denied)<={'status','error'}
        hidden=record('unshared-'+str(stage),mcp.call('build_status',**who,candidateId='candidate-not-this-one'))
        assert hidden==denied
        if stage==5:
            revoked=record('revoked',mcp.call('build_apply',**base,sessionId=str(old)))
            assert revoked['status']=='SESSION_REVOKED'
            after=record('after',mcp.call('build_status',**request))
            before=read(calls/'progress.json')
            assert before['candidateId']==after['candidateId']==cid
            for k in ('counts','changes','materials','diff','next','planRevision','mounts','candidateId'):
                assert before.get(k)==after.get(k), k
            assert after['delivery']['parts']==before['delivery']['parts']
    if stage==3:
        rows=[record('worker-mcp',mcp.call('build_status',**who,candidateId=cid)),
              record('worker-sdk',python.build_status(id,p['workerView'],candidate_id=cid)),
              *[record('worker-'+route,command(route,'build_status',{**who,'candidateId':cid})) for route in ('cli','java')]]
        for row in rows:
            assert row['status']=='READY' and row['placementId']==id and row['candidateId']==cid
            assert row['deploymentId']==id and row['planRevision']==p['planRevision']
        # Time continues on the server while four independent processes connect.
        times=[row['delivery'].pop('observationGt') for row in rows]
        assert times==sorted(times)
        assert all(row==rows[0] for row in rows)
        save(calls/'observations.json',{'order':['mcp','sdk','cli','java'],'observationGt':times})
        denied=record('view-only',mcp.call('build_apply',**base,sessionId=p['workerView']))
        assert denied['status']=='FORBIDDEN'
    if stage==4:
        old=client/'former.json'
        shutil.copyfile(p['ownerBuild'],old)
        build={**base,'sessionId':p['ownerBuild']}
        for field,value,status in [('planRevision',p['planRevision']+1,'STALE_REVISION'),
                                   ('candidateId','candidate-not-this-one','CANDIDATE_MISMATCH')]:
            denied=record('wrong-'+field,mcp.call('build_apply',{**build,field:value}))
            assert denied['status']==status
        actual=record('step',mcp.call('build_apply',build))
        assert not actual.get('error') and actual['candidateId']==cid
        progress=record('progress',python.build_status(id,p['ownerView'],candidate_id=cid))
        assert progress['status']=='READY'
    return {}

old=None
subprocess.run(['javac','-encoding','UTF-8','-cp',str(kit/'tools/lib/*'),'-d',client,here/'CallPublic.java'],check=True)
with Client([str(tool)],cwd=client,mcp=True,journal=client/'rpc.jsonl') as mcp,Client([str(tool)],cwd=client) as python:
    server=subprocess.Popen([sys.executable,'-B',here.parent/'construction/run.py','mcp','--kit',kit,'--out',game,'--blueprint',bp])
    try:
        for step in range(1,6):
            inbox=game/'mcp'/f'in-{step}.json'
            reply=inbox.with_name(f'out-{step}.json')
            while not inbox.is_file():
                if server.poll() is not None:raise RuntimeError('Test server ended before stage '+str(step))
                time.sleep(.25)
            try:
                row=read(inbox)
                assert row['phase']==step
                answer=drive(mcp,python,row,step)
            except BaseException as failure:
                save(reply,{'error':type(failure).__name__})
                raise
            save(reply,answer)
    finally:
        if old:old.unlink(missing_ok=True)
        rc=server.wait()
    assert rc==0,rc
proof=read(game/'result/mcp.json')
assert proof['status']=='PASS'
assert len(proof['committed'])==1
assert proof['candidate']==read(calls/'preview.json')['candidateId']
save(calls/'server.json',proof)
print('PASS',proof['candidate'],proof['deployment'])
