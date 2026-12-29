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

import argparse
parser=argparse.ArgumentParser()
parser.add_argument('kit',type=Path)
parser.add_argument('fixture',type=Path)
parser.add_argument('work',type=Path)
parser.add_argument('actions',nargs='+')
parser.add_argument('--changed-profile',type=Path)
a=parser.parse_args()
kit,fixture,x=a.kit.resolve(),a.fixture.resolve(),a.work.resolve()
x.mkdir(parents=True,exist_ok=True)
os.environ.update(RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'))
old=fixture/'original/result/profile.json'
other=fixture/'copy/result/profile.json'
changed=a.changed_profile.resolve() if a.changed_profile else fixture/'changed/result/profile.json'
def emit(p,content):
    p.parent.mkdir(parents=True,exist_ok=True)
    p.write_text(content.strip()+'\n',encoding='utf-8')
def api(label,op,project=None,code=0,**args):
    request=x/'requests'/(label+'.json')
    if project:args['project']=str(project)
    save(request,{k:str(v) if isinstance(v,Path) else v for k,v in args.items()})
    return run(kit,x,label,'api',op,'@'+str(request),code=code)
def project(path,profile,attribute):
    emit(path/'rsl.toml',"""
[project]
name = "canal.office"
version = "0.2.1"
language = "1.0"
entry = "canal.office.Pier"
[target]
minecraft = "26.4.1"
loader = "fabric"
profile = "profiles/site.json"
[dependencies]
"canal/rack" = {version="2.3.0",source="project"}
""")
    emit(path/'src/pier.rsl',"""
module canal.office
import rack.desk as dock
machine Pier {
    place dock.Reader() as boat at (-3,0,1)
    expose boat.intensity as pulse
}
environment Harbor {
    world = empty(mc.overworld)
    mount = Pos(20,95,-31)
    chunks = loaded
}
testbench Level for Pier() in Harbor() {
    timeline {
        wait 8gt
        expect dut.pulse.value == 12
    }
}
""")
    packages=path/'lib/canal'
    for name in ['rack','tile']:
        dep='"canal/tile" = {version="2.3.0",source="project"}' if name=='rack' else ''
        emit(packages/name/'2.3.0/rsl.toml',f"""
[package]
name = "canal/{name}"
version = "2.3.0"
language = "1.0"
[target]
minecraft = "26.4.1"
loader = "fabric"
[dependencies]
{dep}
""")
    emit(packages/'rack/2.3.0/src/desk.rsl',"""
module desk
import tile.devices as parts
pub component Reader {
    place parts.Frame() as panel at (1,0,0)
    output intensity: Signal<Power> at panel[1,1,0] face +X
}
""")
    emit(packages/'tile/2.3.0/src/circuit.rsl',"""
module devices
pub structure Frame {
    self[0,0,0] = mc.stone
    self[1,0,0] = mc.stone
    self[0,1,0] = block("rsl_yard:emitter", enabled = true)
    self[1,1,0] = mc.redstone_wire
    self[3,0,0] = mc.barrel
    inventory self[3,0,0] {
        slot[5] = stack(mc.apple,2)
        slot[8] = stack("rsl_yard:gauge",12)
    }
}
""".replace('enabled = true',attribute+' = true'))
    (path/'profiles').mkdir(exist_ok=True)
    shutil.copyfile(profile,path/'profiles/site.json')
    api(path.name+'-lock','lock_update',path)
    return path
def compile_project(key,profile,attribute="enabled",code=0):
    pr=project(x/key,profile,attribute)
    return api(key,'design_compile',pr,entry='canal.office.Pier',test='canal.office.Level',code=code)
def device():
    out=x/'workshop.jar'
    # Use the same registration code and data without the deployment GameTest entry point.
    with zipfile.ZipFile(fixture/'rsl-yard.jar') as src,zipfile.ZipFile(out,'w',compression=zipfile.ZIP_DEFLATED) as dst:
        for name in src.namelist():
            if name.startswith("dev/rsl/build/"):continue
            data=src.read(name)
            if name=='fabric.mod.json':
                content=json.loads(data)
                del content['entrypoints']['fabric-gametest']
                data=json.dumps(content).encode()
            dst.writestr(name,data)
    os.environ['RSL_ENGINE_MODS']=str(out)
def result(name):return read(x/'responses'/(name+'.json'))
if 'base' in a.actions:
    invalid=compile_project("invalid",old,"armed",2)
    print("diagnostic",str(invalid.get('diagnostics'))[:740])
    initial=compile_project("first",old)
    print("manual",str(initial['pendingChecks'])[:415])
    original=api('same','profile_compare',x/'first',blueprint=initial["blueprint"],spec=initial["spec"],profile=other)
    print("same",str(original.get("missing"))[:255],original["status"],flush=True)
if 'auto' in a.actions:
    alt=project(x/'auto',old,'enabled')
    f=alt/'src/pier.rsl'
    f.write_text(f.read_text(encoding='utf8').replace('as boat at (-3,0,1)','as boat auto'),encoding='utf8')
    resultAuto=api('automatic','design_compile',alt,code=None)
    print("auto",resultAuto.get("status"),resultAuto.get("code"),resultAuto.get("message","")[:220])
if 'auto' in a.actions or 'control' in a.actions:
    route=x/'unsupported'
    shutil.copytree(kit/'examples/cascade',route,ignore=shutil.ignore_patterns('out','.rsl'))
    f=route/'src/cascade.rsl'
    f.write_text(f.read_text('utf8').replace('(6, 0, 0) flexible within box((4, 0, 0), (12, 0, 0))','(9, 0, 0) fixed'),'utf8')
    subprocess.run(['java','-cp',str(kit/'tools/lib/*'),Path(__file__).with_name('OfflineRules.java'),old,route/'profiles/lab-fabric.json'],check=True)
    api('unsupported-lock','lock_update',route)
    blocked=api('unsupported','design_compile',route,code=None)
    assert blocked.get('code')=='UNSUPPORTED_RULE' and 'minecraft:redstone_wire.support' in blocked['message'],str(blocked)[:460]
if 'native' in a.actions:
    device()
    initial=result('first')
    run1=api("old-run","sim_run",x/'first',blueprint=initial['blueprint'],spec=initial["spec"],offline=True,code=None)
    print('native',run1.get('status'),str(run1.get('diagnostics'))[:395],flush=True)
if 'change' in a.actions:
    initial=result('first')
    active=api('target-changed','profile_compare',x/'first',blueprint=initial['blueprint'],spec=initial['spec'],profile=changed,code=3)
    print('profile',str(active.get('conflicts'))[:260])
    conflict=api("rejected","sim_run",x/'first',blueprint=initial['blueprint'],spec=initial["spec"],profile=changed,offline=True,code=2)
    rebuilt=compile_project("second",changed)
    print("changed",rebuilt['profileId'],rebuilt['candidateId'])
if 'native2' in a.actions or 'native-old' in a.actions:
    device()
    os.environ['JDK_JAVA_OPTIONS']='-DrslYard.reverse=true -DrslYard.capacity=32'
    if 'native-old' in a.actions:
        initial=result('first')
        stale=api('stale-live','sim_run',x/'first',blueprint=initial['blueprint'],spec=initial['spec'],offline=True,code=2)
        assert stale['code']=='RECOMPILE_REQUIRED' and 'rsl_yard:gauge' in str(stale)
    if 'native2' in a.actions:
        rebuilt=result('second')
        follow=api('fresh-run','sim_run',x/'second',blueprint=rebuilt['blueprint'],spec=rebuilt['spec'],offline=True,code=None)
        original=result('old-run')
        verifyold=api("replay-old","sim_run",x/'first',report=original['report'],code=None)
        assert all(original[k]==verifyold[k] for k in ['candidateId','runId','specId','profileId','status'])
        assert follow['runId']!=original['runId'] and follow['profileId']==rebuilt['profileId']!=original['profileId']
        print('actual',follow['status'],follow.get('ports'),flush=True)
if 'verify' in a.actions:
    fail,first,second,fixed,active,used=[result(k) for k in ('invalid','first','second','same','target-changed','rejected')]
    source=fail['diagnostics'][0]['source']
    assert fail['code']=='BLOCK_STATE' and 'boat.panel' in fail['message'] and (source['line'],source['column'])==(5,19)
    assert source['file'].endswith('canal/tile/2.3.0/src/circuit.rsl')
    numbers=[read(p.parent/'registry.json') for p in (old,other,changed)]
    ids,reverse,later=[n['rawRegistrationNumbers'] for n in numbers]
    assert ids!=reverse==later and [n['stackLimit'] for n in numbers]==[24,24,32]
    assert fixed['status']=='COMPATIBLE' and fixed['compiled']==fixed['running']==first['profileId']
    assert first['profileId']!=second['profileId'] and first['candidateId']!=second['candidateId']
    assert active['conflicts']==['item rsl_yard:gauge'] and not active['canDeploy'] and not active['canRetest']
    assert {r['action'] for r in active['revalidate']}=={'COMPILE_NEW_CANDIDATE','RETEST','RECHECK_DEPLOYMENT'}
    assert used['code']==result('stale-live')['code']=='RECOMPILE_REQUIRED'
    assert not used.get('runId') and 'rsl_yard:gauge' in used['message']
    for row in [first,result('automatic')]:
        assert row['status']=='STATIC_OK'
        todo={i['operation'] for i in row['pendingChecks'] if i.get('block')=='rsl_yard:emitter'
            and i['rule']=='UNSUPPORTED' and i['instance']=='boat.panel' and i['status']=='UNKNOWN'}
        assert todo=={'support','behavior'}
    summary=[]
    for key,compile_result in [('old-run',first),('fresh-run',second)]:
        report=result(key)
        assert all(report[k]==compile_result[k] for k in ('specId','candidateId','profileId'))
        assert report['ports']['pulse']=='PASS' and report['status']=='INCONCLUSIVE' and report['assertionStatus']=='PASS'
        assert report['profileCheck']['status']=='COMPATIBLE' and not report['profileCheck']['usedChanges']
        changes=report['profileCheck']['unusedChanges']
        assert not [c for c in changes if c['kind']=='item'],str(changes)[:310]
        assert {c['code'] for c in report['diagnostics']}=={'UNSUPPORTED_RULE'}
        observations=read(Path(report['report']).with_name('observations.json'))
        actual=observations['trials'][0]['samples'][-1]['values']['pulse']
        inventory=observations['initialContentsByTrial'][0][0]['inventory']
        assert actual==12 and dict(id='rsl_yard:gauge',count=12,slot=8) in inventory
        assert dict(id='minecraft:apple',count=2,slot=5) in inventory
        summary.append(dict(power=actual,inventory=inventory,**{k:report[k] for k in
            ('status','assertionStatus','runId','candidateId','profileId','specId','diagnostics','profileCheck')}))
    archived=result('replay-old')
    assert archived['runId']==summary[0]['runId']!=summary[1]['runId']
    save(x/'verification.json',dict(status='PASS',registries=numbers,invalid=fail['diagnostics'],
        changed=active['conflicts'],revalidate=active['revalidate'],pending=first['pendingChecks'],
        autoControl=result('unsupported')['diagnostics'],retained=archived['runId'],fresh=summary,
        preflight=used['code'],runtime=result('stale-live')['code']))
    print('PASS',summary[0]['runId'],summary[1]['runId'])

