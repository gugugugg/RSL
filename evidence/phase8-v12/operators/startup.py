"""Repeat engine startup accounting with the current routing interface."""
from pathlib import Path
import json,os,sys,subprocess,shutil,zipfile,time
def save(path,data):
    path=Path(path)
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
def copy_project(src,dst,kit):
    dst.mkdir(parents=True,exist_ok=False)
    for name in ('src','tests','lib','rsl.toml','rsl.lock'):
        f=src/name
        if f.is_dir():shutil.copytree(f,dst/name)
        elif f.exists():shutil.copy2(f,dst/name)
    shutil.copytree(kit/'examples/twin/profiles',dst/'profiles')
    if not (dst/'rsl.lock').exists():shutil.copy2(kit/'examples/twin/rsl.lock',dst/'rsl.lock')
    return dst
def job(client,jid,x,key):
    while not client.job_status(jid)['done']:
        time.sleep(.75)
    result=client.job_result(jid)
    save(x/'jobs'/(key+'.json'),result)
    return result
def startup(kit,x,source):
    from rsl import Client
    os.environ.update(RSL_ENGINE_HOME=str(x/'absent-engine'),GRADLE_USER_HOME=str(x/'absent-gradle'))
    with Client(kit/'rsl.bat',cwd=kit) as c,Client(kit/'rsl.bat',cwd=kit,mcp=True) as m:
        for name,ticks in [('twin',24),('crossbar',576)]:
            p=copy_project(kit/'examples'/name,x/name,kit)
            bp=c.design_compile(project=p,test='Timing' if name=='twin' else None)
            file=bp['blueprint']
            jid=None
            for n,(send,poll) in enumerate([(m,c),(c,m)]):
                opts={'budget':{'simulationTicks':ticks}} if jid is None else {'root_job_id':jid}
                if name=='twin':
                    entry=send.sim_batch(file,project=p,cases=[{}],**opts)
                else:
                    entry=send.design_route_repair(p,file,'array16',['X0'],**opts)
                if not jid:jid=entry['jobId']
                assert entry['jobId']==jid
                done=job(poll,jid,x,name+str(n))
                balance=done['budget']
                print(name,jid,n,done['outcome'],balance['allocated'],str(done.get('stopReason',''))[:126],flush=True)
                assert not balance['allocated'] and not balance['counts'].get('SIMULATION')
                assert 'BUDGET_EXHAUSTED' not in str(done) and 'ENGINE_' in str(done)
                events=poll.job_events(jid)['events']
                settles=[e['data'] for e in events if e.get('data',{}).get('event')=='settled']
                assert len(settles)==n+1 and all(s.get('actual')==0 for s in settles)
                save(x/(name+'-events.json'),events)
if __name__=='__main__':
    import argparse
    parser=argparse.ArgumentParser()
    parser.add_argument('kit',type=Path)
    parser.add_argument('dest',type=Path)
    parser.add_argument('suite',choices=['startup'])
    opts=parser.parse_args()
    kit=opts.kit.resolve()
    x=opts.dest.resolve()
    x.mkdir(parents=True,exist_ok=False)
    os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),RSL_STATE_HOME=str(x/'state'),PYTHONDONTWRITEBYTECODE='1')
    sys.path.insert(0,str(kit/'sdk/python'))
    startup(kit,x,None)
    print('PASS',opts.suite,x)
