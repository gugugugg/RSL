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
def copy_project(src,dst,kit):
    dst.mkdir(parents=True,exist_ok=False)
    for name in ('src','tests','lib','rsl.toml','rsl.lock'):
        f=src/name
        if f.is_dir():shutil.copytree(f,dst/name)
        elif f.exists():shutil.copy2(f,dst/name)
    shutil.copytree(kit/'examples/twin/profiles',dst/'profiles')
    if not (dst/'rsl.lock').exists():shutil.copy2(kit/'examples/twin/rsl.lock',dst/'rsl.lock')
    return dst


def inputs(kit,x,source):
    def compile(project,name,test,*options):
        return run(kit,x,name,'compile','--project',project,'--test',test,*options,'--out',x/'build'/name)
    def execute(project,name,c,spec):
        r=run(kit,x,name,'test','--project',project,'--blueprint',c['candidateId'],'--spec',spec,'--results',x/'runs','--offline')
        assert r['status']=='PASS' and r['specId']==spec
        raw=read(Path(r['report']).parent/'observations.json')
        assert raw['advancedGt']==r['budget']['counts'].get('SIMULATION',0)==r['advancedGt']
        assert r['budget']['allocated']==0 and raw['receipt']['reservedGt']==r['reservedGt']>=r['advancedGt']
        return r,raw
    room=copy_project(source/'regions',x/'stock',kit)
    counter=compile(room,'count','Count')
    count,raw=execute(room,'inventory',counter,counter['specId'])
    assert len(count['checks'])==4 and raw['injections'] and raw['initialContentsByTrial']
    for key,value,code in [('bin',1,'FIXED_HOLDER'),('marker',2,'FIXED_ANCHOR'),('span',2,'FIXED_AREA')]:
        path=x/(key+'.json')
        save(path,{key:value})
        r=run(kit,x,'reject-'+key,'compile','--project',room,'--spec',counter['specId'],
              '--parameters','@'+str(path),'--out',x/key,code=2)
        assert code in str(r),r
    station=copy_project(source/'dispatch',x/'station',kit)
    late=x/'late.json'
    save(late,dict(lag='2rt'))
    timings={}
    for test,expected in [('Feedback',[4,6]),('Fixed',[4,4])]:
        early=compile(station,test+'-1',test)
        slow=compile(station,test+'-2',test,'--parameters','@'+str(late))
        assert early['specId']==slow['specId'] and early['designId']!=slow['designId']
        rows=[]
        for i,c in enumerate([early,slow]):
            r,raw=execute(station,test+str(i),c,early['specId'])
            t=raw['trials'][0]
            release=[q['gt'] for q in t['driveReadbacks'] if q['stage']=='timeline' and q['port']=='start']
            assert release==[expected[i]]
            if test=='Feedback':
                assert t['feedback'][0]['gt']==expected[i]-1 and t['feedback'][0]['outcome']=='MATCH'
            else:
                assert not t['feedback']
            rows.append(dict(specId=r['specId'],runId=r['runId'],candidateId=r['candidateId'],
                             feedback=t['feedback'],driveGt=release[0],advancedGt=r['advancedGt'],reservedGt=r['reservedGt']))
        timings[test]=rows
        save(x/'timings.json',timings)
    c=compile(station,'switch','SwitchTwice')
    r,raw=execute(station,'same-tick',c,c['specId'])
    sequence=raw['trials'][0]['driveReadbacks']
    assert [(d['gt'],d['requested']) for d in sequence]==[(0,15),(0,0)]
    timings['sameTick']=sequence
    save(x/'timings.json',timings)


def job(client,jid,x,key):
    while not client.job_status(jid)['done']:
        time.sleep(.75)
    result=client.job_result(jid)
    save(x/'jobs'/(key+'.json'),result)
    return result

def cross(kit,x,source):
    from rsl import Client
    project=copy_project(source/'retake',x/'project',kit)
    gfile=source/'retake/group.json'
    def compile(name):
        return run(kit,x,name,'compile','--project',project,'--test','field.delay.Arrival','--out',x/'build'/name)
    p=compile('original')
    f=run(kit,x,'frozen','freeze','--project',project,'--revision',p['revision'],'--blueprint',p['candidateId'],'--group','@'+str(gfile))
    assert set(f['members'][0]['scenario']['dependencies']['requiredDefinitions'])>={'field.delay.window','field.delay.goal'}
    seen=set()
    rows=[]
    def record(label,result,choice,goal):
        assert result['status']==('PASS' if goal==6 else 'FAIL'),str(result)[:350]
        assert len(result['members'])==2 and result['rule']==f['rule']
        assert result['specId']==(f['specId'] if goal==6 else latest['specId'])
        ids=[result['runId']]+[member['runId'] for member in result['members']]
        assert len(set(ids))==3 and seen.isdisjoint(ids)
        seen.update(ids)
        assert result['bindings']=={'dut':choice['candidateId']}
        assert [m['status'] for m in result['members']]==[result['status'],'PASS']
        assert all(m['candidateId']==choice['candidateId'] and m['advancedGt']==24 and m['groupRunId']==result['runId'] for m in result['members'])
        edge=result['members'][0]['checks'][0]['edge']
        assert edge['phase']=='pre' and edge['expected']==goal and edge['gt']==6
        rows.append(dict(label=label,group=ids[0],runs=ids[1:],candidate=choice['candidateId'],spec=result['specId'],
                         actual=edge['gt'],expected=edge['expected'],verdict=result['status'],job=result['rootJobId']))
        print(label,result['status'],ids[0],flush=True)
        save(x/'identity.json',rows)
        checked=run(kit,x,label+'-checked','test','--project',project,'--report',result['runId'],'--blueprint',choice['candidateId'],code=(0 if goal==6 else 1),verbose=False)
        assert checked['status']==result['status'] and 'budget' not in checked
    initial=run(kit,x,'baseline','test','--project',project,'--blueprint',p['candidateId'],'--spec',f['specId'],'--results',x/'runs','--offline')
    record('baseline',initial,p,6)
    src=project/'src/rack.rsl'
    src.write_text(src.read_text('utf8').replace('return 6gt','return 8gt'),'utf8')
    c=compile('new')
    assert c['designId']==p['designId'] and c['specId']!=p['specId'] and c['candidateId']!=p['candidateId']
    latest=run(kit,x,'fresh','freeze','--project',project,'--blueprint',c['candidateId'],'--revision',c['revision'],'--group','@'+str(gfile))
    assert latest['specId']!=f['specId']
    bad=x/'missing.json'
    incomplete=read(f['spec'])
    defs=incomplete['members'][0]['scenario']['dependencies']
    del defs['field.delay.window']
    save(bad,incomplete)
    ref=initial['members'][1]['runId']
    for key,reason,options in [
        ('combined','SELECTOR_CONFLICT',['--spec',f['specId'],'--spec-from-run',ref]),
        ('duplicate','SELECTOR_CONFLICT',['--spec',f['specId'],'--spec',latest['specId']]),
        ('missing','field.delay.window',['--spec',bad]),
        ('stale','STALE_REVISION',['--revision',p['revision'],'--group','@'+str(gfile)])]:
        refused=run(kit,x,key,'test','--project',project,'--blueprint',c['candidateId'],*options,code=2)
        assert reason in str(refused) and not refused.get('budget',{}).get('counts',{}).get('SIMULATION'),refused
    common=dict(project=str(project),blueprint=c['candidateId'],results=str(x/'runs'),offline=True)
    limit=dict(work=10000,simulationTicks=96)
    save(x/'limit.json',limit)
    account=None
    classes=x/'classes'
    classes.mkdir()
    jars=str(kit/'tools/lib/*')
    subprocess.run(['javac','-encoding','UTF-8','-cp',jars,'-d',str(classes),str(source.parent/'Run.java')],check=True)
    for mode in ('cli','sdk','mcp','java'):
        for pick in ('spec','run','fresh'):
            label=mode+'-'+pick
            goal=8 if pick=='fresh' else 6
            options={'spec':dict(spec_id=f['specId']),'run':dict(spec_from_run=ref),'fresh':dict(group=read(gfile),revision=c['revision'])}[pick]
            if mode=='cli':
                selector={'spec':['--spec',f['specId'],'--budget','@'+str(x/'limit.json')],'run':['--spec-from-run',ref],
                          'fresh':['--group','@'+str(gfile),'--revision',c['revision']]}[pick]
                a=run(kit,x,label,'test','--project',project,'--blueprint',c['candidateId'],'--results',x/'runs','--offline',*selector,code=0 if goal==6 else 1)
                if pick=='spec':
                    account=a['rootJobId']
                    assert a['budget']['counts']['SIMULATION']==48
            elif mode=='java':
                j=x/'requests'/(label+'.json')
                target=x/'responses'/(label+'.json')
                save(j,{**common,**{dict(spec_id='specId',spec_from_run='specFromRun').get(k,k):v for k,v in options.items()}})
                subprocess.run(['java','-cp',os.pathsep.join([str(classes),jars]),'Run','sim_run',str(j),str(target)],cwd=kit,check=True)
                a=read(target)
            else:
                with Client(kit/'rsl.bat',cwd=kit,mcp=mode=='mcp') as client:
                    if mode=='sdk' and pick=='run':
                        options.update(root_job_id=account)
                    j=client.sim_run(**common,**options)
                    done=job(client,j['jobId'],x,label)
                    a=done['result']
                    save(x/'responses'/(label+'.json'),a)
                    if mode=='sdk' and pick=='run':
                        assert j['jobId']==account and done['budget']['counts']['SIMULATION']==96
            record(label,a,c,goal)
    with Client(kit/'rsl.bat',cwd=kit,mcp=True) as client:
        before=client.job_status(account)['budget']
        assert client.job_status(account)['budget']==before
        attempt=client.sim_run(**common,spec_id=f['specId'],root_job_id=account)
        after=job(client,attempt['jobId'],x,'no-extra-ticks')
        assert after['result']['status']=='BUDGET_EXHAUSTED' and after['budget']['counts']['SIMULATION']==96
        assert after['budget']['allocated']==0 and after['budget']['limits']==before['limits']
        save(x/'meter.json',dict(before=before,after=after['budget'],rootJobId=account,attempts=len(after['attempts'])))
    assert len(rows)==13 and len(seen)==39


def world(kit,x,source):
    project=copy_project(source/'retake',x/'copy',kit)
    worlds=sorted((x.parent/'inputs/runs/.engine').glob("*/world"))
    first=worlds[0];second=worlds[1]
    shutil.copytree(first,project/'seat',ignore=shutil.ignore_patterns("session.lock"))
    source=project/'src/rack.rsl';source.write_text(source.read_text('utf8').replace('empty(mc.overworld)','copy("seat")').replace('32, 74, 96','-71, 96, 121'),'utf8')
    r=run(kit,x,'compile','compile','--test','Arrival','--project',project,'--out',x/'blueprint')
    s=read(r['spec']);print(s['dependencies']['worldBaseline']['revision'],len(s['dependencies']['worldBaseline']['files']),flush=True)
    def check(k,code):return run(kit,x,k,'test','--project',project,'--blueprint',r['blueprint'],'--spec',r["specId"],'--results',x/'runs',code=code)
    a=check('profile',None)
    if a.get('code')=='RECOMPILE_REQUIRED':
        assert a['budget']['allocated']==0 and not a['budget']['counts'].get('SIMULATION')
        active=next((x/'runs').glob('run-*/active-profile.json'))
        assert read(active)['profileId']==read(active.parent/'profile-check.json')['running']
        shutil.copy2(active,project/'profiles/lab-fabric.json')
        r=run(kit,x,'compiled-again','compile','--test','Arrival','--project',project,'--out',x/'updated')
        a=check('baseline',0)
    assert a['status']=='PASS' and a['worldRevision']==s['dependencies']['worldBaseline']['revision']
    print(a.get('worldRevision'),a.get('status'),flush=True)
    target=project/'seat'/'dimensions/minecraft/overworld/region'
    replacement=second/'dimensions/minecraft/overworld/region'
    patch=next((f for f in target.glob("*.mca") if (replacement/f.name).is_file() and f.read_bytes()!=(replacement/f.name).read_bytes()),None)
    if not patch: patch=project/'seat/level.dat';replacement=second
    assert patch.read_bytes()!=(replacement/patch.name).read_bytes()
    shutil.copy2(replacement/patch.name,patch)
    b=check('changed',2)
    print(b.get('missing',[])[:4])
    path=project/'seat-moved';(project/'seat').rename(path)
    c=check('missing',2)
    print(c.get('missing',[])[:3])
    assert 'CHANGED' in str(b['missing']) and 'level.dat' in str(c['missing'])
    d=run(kit,x,'history','test','--project',project,'--blueprint',r['blueprint'],'--report',a['runId'],code=0)
    assert d['status']==a['status'] and d['worldRevision']==a['worldRevision']


def roles(kit,x,source):
    project=copy_project(source/'retake',x/'test',kit)
    manifest=project/'rsl.toml'
    manifest.write_text(manifest.read_text('utf8').replace('"gate.width"','"span"'),'utf8')
    src=project/'src/rack.rsl'
    text=src.read_text('utf8')
    arrival=text[text.index('testbench Arrival'):text.index('testbench Quiescent')]
    src.write_text(text+'\n'+arrival.replace('Arrival','Other').replace('== goal()','== 8gt'),'utf8')
    save(x/'slow.json',dict(span='3rt'))
    def build(key,*args):
        return run(kit,x,key,'compile','--project',project,'--test','Arrival',*args,'--out',x/'build'/key)
    a=build('one')
    b=build('two','--parameters','@'+str(x/'slow.json'))
    assert a['designId']!=b['designId'] and a['specId']==b['specId']
    first='field.delay.Arrival'
    second='field.delay.Other'
    groups={'same':{'all':[first,second]},'either':{'any':[second,first]},
            'split':{'all':[dict(test=first,role='west'),dict(test=second,role='east')]},
            'nested':{'all':[dict(any=[second,first]),'field.delay.Quiescent']}}
    bindings=dict(west=a['candidateId'],east=b['candidateId'])
    save(x/'separate.json',bindings)
    save(x/'incomplete.json',dict(west=a['candidateId']))
    separate=['--bindings','@'+str(x/'separate.json')]
    specs={}
    for name,g in groups.items():
        file=x/(name+'.json')
        save(file,g)
        bind=separate if name=='split' else ['--blueprint',a['candidateId']]
        spec=run(kit,x,'freeze-'+name,'freeze','--project',project,'--revision',a['revision'],'--group','@'+str(file),*bind)
        specs[name]=spec['specId']
    assert len(set(specs.values()))==4
    missing=run(kit,x,'missing-role','test','--project',project,'--bindings','@'+str(x/'incomplete.json'),'--spec',specs['split'],code=2)
    assert 'MISSING_CANDIDATE east' in str(missing)
    summary=[]
    for key,which,expected in [('same',a,['PASS','FAIL']),('same',b,['FAIL','PASS']),('split',None,['PASS','PASS']),
                               ('either',a,['FAIL','PASS']),('nested',a,['FAIL','PASS','PASS'])]:
        bind=separate if which is None else ['--blueprint',which['candidateId']]
        label=key+str(len(summary))
        rc=int(key=='same')
        r=run(kit,x,label,'test','--project',project,'--results',x/'runs','--offline','--spec',specs[key],*bind,code=rc)
        assert [m['status'] for m in r['members']]==expected and r['status']==('FAIL' if rc else 'PASS')
        assert r['bindings']==(bindings if not which else {'dut':which['candidateId']})
        checked=run(kit,x,label+'-checked','test','--report',r['runId'],'--project',project,*bind,code=rc)
        assert checked['status']==r['status']
        summary.append(dict(name=key,specId=r['specId'],bindings=r['bindings'],status=r['status'],members=expected,runId=r['runId']))
        save(x/'roles.json',summary)


def sources(kit,x,source):
    def at(project,origin):
        path=project/origin['file']
        with path.open(encoding='utf8',newline='') as f:
            return f.read()[origin['start']:origin['end']]
    for name,test,expected,rc in [('head','Arrival','4rt',1),('offset','OnTime','3rt',0)]:
        p=copy_project(source/name,x/name,kit)
        c=run(kit,x,name+'-candidate','compile','--project',p,'--test',test,'--out',x/'built'/name)
        a=run(kit,x,name+'-run','test','--project',p,'--blueprint',c['candidateId'],'--spec',c['specId'],'--results',x/'runs','--offline',code=rc)
        assert a['observedEdges']['default.arrival.firstRise']==(10 if name=='head' else 8)
        if rc:
            issue=next(d for d in a['diagnostics'] if d.get('port')=='arrival')
            assert issue['effectiveValue']==expected and at(p,issue['source'])==expected
        q=run(kit,x,name+'-port','locate',c['candidateId'],'--project',p,'--report',a['runId'],'--port','arrival',code=None)
        assert q['upstreamValue']==expected and at(p,q['upstreamSource'])==expected
        raw=read(Path(a['report']).parent/'observations.json')
        events=raw['trials'][0]['events']
        event=next(r for r in events if r.get('port')=='arrival' and r.get('after',0)>0)
        result=run(kit,x,name+'-event','locate',c['candidateId'],'--project',p,'--report',a['runId'],'--event',event['seq'],code=None)
        assert result['upstreamValue']==expected and at(p,result['upstreamSource'])==expected
    for which,expected in [('array-update','3rt'),('array-sibling','1rt'),('helper-false','3rt')]:
        p=copy_project(source/'diag',x/which,kit)
        shutil.copy2(source/'provenance'/(which+'.rsl'),p/'src/survey.rsl')
        b=run(kit,x,which+'-candidate','compile','--project',p,'--test','Run','--out',x/'built'/which)
        item=run(kit,x,which,'locate',b['candidateId'],'--project',p,'--pos','-9,3,4','--state','delay')
        assert item['effectiveValue']==expected and at(p,item['source'])==expected
    p=copy_project(source/'diag',x/'over',kit)
    for name,opts in [('compile',[]),('ir',['--stage','physical'])]:
        d=run(kit,x,'over-'+name,name,'--project',p,'--test','Run',*opts,code=2)['diagnostics'][0]
        assert d['code']=='DELAY' and d['effectiveValue']=='5rt' and at(p,d['argumentSource'])=='5rt'
        assert (d['source']['line'],d['argumentSource']['line'])==(6,31)
    for name in ('tighter','looser'):
        p=copy_project(source/name,x/name,kit)
        opts=['--spec',frozen] if name=='looser' else ['--test','Arrival']
        item=run(kit,x,name,'compile','--project',p,*opts,'--out',x/'built'/name)
        frozen=item['spec']
    conditions=[d for d in item['effectiveObligations'] if d.get('operation')=='latency']
    assert {d['limitGt'] for d in conditions}=={3,9}
    assert all(d['status']=='UNKNOWN' for d in conditions)
    save(x/'conditions.json',conditions)
    observed=run(kit,x,'bound-native','test','--project',p,'--blueprint',item['candidateId'],
                 '--spec',item['specId'],'--results',x/'runs','--offline',code=3)
    assert observed['status']=='INCONCLUSIVE' and observed['assertionStatus']=='PASS'
    pending={(d['scope'],d['limitGt'],d['status']) for d in observed['unverifiedRequirements']
             if d.get('operation')=='latency'}
    assert pending=={('ACCEPTANCE',3,'UNKNOWN'),('CALLER',9,'UNKNOWN')},pending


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
                    entry=send.assistant_route_repair(p,file,'array16',['X0'],**opts)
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


def package(kit,x,source):
    from rsl import Client
    original=x.parent/'cross'
    bp=read(original/'responses/new.json')
    selected=read(original/'responses/cli-spec.json')
    alt=read(original/'responses/cli-fresh.json')
    project=original/'project'
    group=selected['runId']
    extra=[original/'runs'/key for key in [group,*[m['runId'] for m in selected['members']]]]
    dest=x/'shared.rsproj'
    with Client(kit/'rsl.bat',cwd=kit,mcp=True) as c:
        exported=c.project_export(bp['blueprint'],dest,project=project,spec_from_run=extra[1],extras=extra)
        assert exported['candidateId']==bp['candidateId'] and exported['specId']==selected['specId']
        save(x/'export.json',exported)
    moved=x/'moved'
    with Client(kit/'rsl.bat',cwd=kit) as c:
        imported=c.project_import(dest,moved)
        save(x/'import.json',imported)
        assert imported['canRetest'] and set(imported['indexedRuns'])=={path.name for path in extra}
        for path in extra:
            result=c.sim_run(project=moved,report=path.name)
            assert result['status']=='PASS' and result['runId']==path.name
            stable=c.spec_read(project=moved,spec_from_run=path.name)
            assert stable['specId']==selected['specId'] and len(stable['members'])==2
            save(x/(path.name+'.json'),result)
        query=c.design_query(bp['candidateId'],project=moved,report=group)
        assert query['status']=='PASS' and len(query['members'])==2
        save(x/'query.json',query)
        rejected=False
        try:c.sim_run(bp['candidateId'],project=moved,report=group,spec_id=alt['specId'])
        except Exception as err:
            rejected='SPEC_ID_MISMATCH' in str(err)
        assert rejected
    with Client(kit/'rsl.bat',cwd=kit,mcp=True) as c:
        assistant=c.assistant_locate(project=project,blueprint=bp['blueprint'],report=alt['report'])
        save(x/'assistant.json',assistant)
        assert assistant['status']=='FAIL' and assistant['previewCandidateId']==bp['candidateId']
        assert assistant['diagnostics'][0]['memberRunId']==alt['members'][0]['runId']
        print('Archive',group,'queries',len(extra),'assistant fields',list(assistant.keys()))

def ir(kit,x,source):
    from rsl import Client
    with (x/'resume.log').open('w',encoding='utf8') as log:
        subprocess.run(['java','-Dfile.encoding=UTF-8','-cp',str(kit/'tools/lib/*'),str(source.parent/'Probe.java'),
                        str(kit),str(x/'roundtrip')],stdout=log,stderr=subprocess.STDOUT,cwd=kit,check=True)
    print((x/'resume.log').read_text('utf8').count('OK '),'entries',flush=True)
    p=copy_project(source/'impl',x/'modular',kit)
    direct=run(kit,x,'direct','ir','--project',p,'--test','Run','--stage','physical','--out',x/'direct.json')
    first=run(kit,x,'first','ir','--project',p,'--test','Run','--stage','structure','--out',x/'structure.json')
    f=x/'structure.json'
    assert 'cells' not in read(f)
    (p/'src').rename(p/'saved-src')
    for stage in ['logic','layout','physical']:
        dest=x/(stage+'.json')
        opts=['--compare',direct['ir'],'--blueprint',x/'resumed.rsbp'] if stage=='physical' else []
        step=run(kit,x,stage,'ir','--from',f,'--stage',stage,'--out',dest,*opts)
        assert step['rootJobId']==first['rootJobId']
        f=dest
    a=read(direct['ir'])
    b=read(f)
    for key in ['cells','metadata','designId','operations','instances','parts','blockEntities','entities','networks','ports']:
        assert a[key]==b[key],key
    assert len(b['cells'])==12 and not step['comparison']['changed'] and not step['invalidated']
    (p/'saved-src').rename(p/'src')
    project2=copy_project(source/'supply',x/'cargo',kit)
    rows=[]
    with Client(kit/'rsl.bat',cwd=kit,mcp=True) as c:
        for key,project,old,new,owner in [
            ('cargo',project2,'return 9','return 7','morning'),
            ('private',p,'<= 7gt','<= 6gt','south'),
            ('setting',p,'return 3rt','return 4rt','south')]:
            file=project/'src/survey.rsl'
            original=file.read_text('utf8')
            assert original.count(old)==1
            selected=dict(project=project)
            if project==p:selected.update(test='Run')
            for stage in ['structure','logic','layout','physical']:
                path=x/(key+'-'+stage+'.json')
                before=c.design_ir(stage,out=path,**selected)
                file.write_text(original.replace(old,new),'utf8')
                try: delta=c.design_ir(stage,compare=path,out=x/(key+'-'+stage+'-after.json'),**selected)
                finally: file.write_text(original,'utf8')
                save(x/'responses'/(key+'-'+stage+'.json'),delta)
                assert delta['invalidated'] and delta['comparison']['changed'],(key,stage)
                changed=[item['key'] for item in delta['comparison']['changed']]
                assert not any('north' in obj for obj in delta['invalidated'] if isinstance(obj,str))
                assert owner in str(delta['comparison']) or (key=='setting' and stage in ('layout','physical'))
                rows.append(dict(case=key,stage=stage,changed=changed,invalidated=delta['invalidated']))
                save(x/'invalidation.json',rows)
        lead=c.design_compile(project=p,test='Run')
        g=read(lead['spec'])
        checks=[q for q in lead['effectiveObligations'] if q.get('operation')=='latency']
        assert {q['limitGt'] for q in checks}=={5,7,11,13}
        save(x/'latencies.json',checks)

def reuse(kit,x,source):
    from rsl import Client, RslError
    project=copy_project(kit/'examples/twin',x/'twin',kit)
    bp=kit/'preview/twin-pass.rsbp'
    profile=kit/'preview/twin-pass.rsbp.files/profile.json'
    report=profile.parent/'report.json'
    subprocess.run(['java','-cp',str(kit/'tools/lib/*'),str(source.parent/'Mutate.java'),str(profile),str(x)],check=True)
    rows=[]
    with Client(kit/'rsl.bat',cwd=kit,mcp=True) as c:
        restored=x/'restored'
        c.project_import(kit/'examples/twin-pass.rsproj',restored)
        mismatch=c.reuse_check(bp,profile=profile,project=project,report=report)
        assert not mismatch['compatibility']['canCompile'] and mismatch['compatibility']['canRetest']
        save(x/'responses/other-source.json',mismatch)
        for name in ['saved','settings','pack','used','unused','missing','place']:
            target=profile if name=='saved' else x/(name+'.json')
            result=c.reuse_check(bp,profile=target,project=restored,reports=[report,report])
            save(x/'responses'/(name+'.json'),result)
            ev=result['evidenceReuse']
            comp=result['compatibility']
            row=dict(id=name,canRead=comp['canRead'],canCompile=comp['canCompile'],canRetest=comp['canRetest'],
                     canDeploy=comp['canDeploy'],allowed=ev['allowed'],applicableSamples=ev['applicableSamples'])
            print(row,flush=True)
            assert ev['allowed']==(name in ('saved','unused','place'))
            assert ev['applicableSamples']==int(ev['allowed']) and ev['newIndependentSamples']==0
            assert comp['canDeploy']==(name in ('saved','unused'))
            rows.append(row)
        save(x/'profiles.json',rows)
        f=project/'src/twin.rsl'
        f.write_text(f.read_text('utf8')+"""
testbench Quiet for TwinDelay() in Lab() {
    setup {
        drive dut.inB = false
        wait 12gt
    }
    timeline {
        wait 1gt
        expect !dut.outB.value
    }
}
""",'utf8')
        p=c.design_compile(project=project,test='Timing')
        g=c.spec_freeze(p['candidateId'],project=project,tests=['Timing','Quiet'])
        group=c.design_compile(project=project,spec_id=g['specId'])
        assert p['designId']==group['designId'] and p['specId']!=group['specId']
        changes=[dict(path='b.tail',before='3rt',value='2rt')]
        for key,spec in [('implicit',None),('file',group['spec']),('id',g['specId']),('wrong',p['specId'])]:
            try:
                changed=c.design_patch(group['revision'],changes,project=project,blueprint=group['candidateId'],spec=spec)
            except RslError as err:
                if key!='wrong': raise
                changed=dict(message=str(err))
            save(x/'responses'/('patch-'+key+'.json'),changed)
            if key=='wrong':
                assert 'FROZEN_SPEC_CHANGED' in str(changed)
            else:
                assert changed['status']=='STATIC_OK' and changed['specId']==group['specId']
                assert len(changed['physicalChanges'])==1 and changed['verification']=='PENDING'
                assert len(read(changed['acceptance'])['members'])==2
        bad=read(group['spec'])
        del bad['members'][0]['scenario']['dependencies']['requiredDefinitions']
        save(x/'bad-spec.json',bad)
        try:
            c.project_export(group['candidateId'],x/'bad.rsproj',project=project,spec=x/'bad-spec.json')
        except RslError as err:
            assert 'MISSING_DEPENDENCY' in str(err)
            save(x/'missing-rejection.json',dict(message=str(err)))
        assert not (x/'bad.rsproj').exists()

def assistant(kit,x,source):
    from rsl import Client
    project=copy_project(kit/'examples/twin',x/'panel',kit)
    f=project/'src/twin.rsl'
    f.write_text(f.read_text('utf8')+"""
testbench Idle for TwinDelay() in Lab() {
    setup {
        drive dut.inA = false
        drive dut.inB = false
        wait 12gt
    }
    timeline {
        wait 1gt
        expect !dut.outA.value && !dut.outB.value
    }
}
""",'utf8')
    body=f.read_bytes()
    with Client(kit/'rsl.bat',cwd=kit) as client, Client(kit/'rsl.bat',cwd=kit,mcp=True) as mcp:
        c=client.design_compile(project=project,test='Timing')
        g=client.spec_freeze(c['candidateId'],project=project,tests=['Timing','Idle'])
        start=client.assistant_generate(project,spec_id=g['specId'],backend='off',budget=dict(work=10000,simulationTicks=111))
        save(x/'start.json',start)
        print('Before',start['status'],start['budget']['counts'],flush=True)
        assert start['status']=='FAIL'
        original=start['candidates'][0]
        child=original['members'][0]['runId']
        view=mcp.assistant_locate(project,blueprint=original['candidateId'],report=original['runId'])
        save(x/'locate.json',view)
        assert view['location']['candidateId']==original['candidateId'] and view['diagnostics'][0]['memberRunId']==child
        pending=mcp.assistant_repair(project,blueprint=original['candidateId'],report=child,
                                     root_job_id=start['rootJobId'],backend='off')
        result=job(client,pending['jobId'],x,'repair')
        after=result['result']
        print('After',after.get('status'),after.get('stopReason'),result['budget']['counts'],flush=True)
        save(x/'after.json',after)
        assert after['status']=='PASS' and after['stopReason']=='SATISFIED'
        assert after['rootJobId']==start['rootJobId'] and after['candidates'][0]['candidateId']!=original['candidateId']
        assert result['budget']['counts']['SIMULATION']==111 and result['budget']['allocated']==0
        assert [i['status'] for i in after['attempts']]==['FAIL','PASS']
        assert all(i['specId']==g['specId'] for i in after['attempts'])
        assert len(after['physicalChanges'])==1 and after['physicalChanges'][0]['sourcePath']=='b.tail'
        assert f.read_bytes()==body
        saved=after['candidates'][0]
        replay=client.sim_run(saved['candidateId'],project=project,report=saved['runId'])
        assert replay['status']=='PASS' and len(replay['members'])==2
        save(x/'final-check.json',replay)


if __name__=='__main__':
    import argparse
    parser=argparse.ArgumentParser()
    parser.add_argument('kit',type=Path)
    parser.add_argument('dest',type=Path)
    parser.add_argument('suite',choices=['inputs','cross','roles','world','package','startup','sources','ir','reuse','assistant'])
    opts=parser.parse_args()
    kit=opts.kit.resolve()
    x=opts.dest.resolve()
    x.mkdir(parents=True,exist_ok=False)
    os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),RSL_STATE_HOME=str(x/'state'),PYTHONDONTWRITEBYTECODE='1')
    sys.path.insert(0,str(kit/'sdk/python'))
    globals()[opts.suite](kit,x,Path(__file__).resolve().parent/'projects')
    print('PASS',opts.suite,x)
