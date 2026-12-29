"""Collect selected local observations. Never copy game libraries, world directories, keys or server configuration."""
from pathlib import Path
import sys,json,re,shutil,zipfile
here=Path(__file__).resolve().parent
repo=here.parents[1]
base=repo/'.lab/phase8-v12'
lab=base/'mcp'
current=base/'final'
release=base/'release-rsl'
out=here/'operators/records'
exchange=here/'exchange/terminal'

def read(p):
    return json.loads(Path(p).read_text('utf-8-sig'))
def portable(data):
    if isinstance(data,str):
        for root,label in [(base/'terminal-rsl','$KIT'),(current/'clean-release','$KIT'),(base/'terminal-mcp','$KIT'),(lab/'clean-release','$KIT'),(current,'$FINAL'),(lab,'$WORK'),(base,'$LAB'),(repo,'$SOURCE')]:
            for key in (str(root),root.as_posix()):
                data=data.replace(key,label)
        if data.startswith('$'):data=data.replace('\\','/')
        return data
    if isinstance(data,list):return [portable(v) for v in data]
    if isinstance(data,dict):return {k:portable(v) for k,v in data.items() if k.lower() not in {
        'grantfile','token','sessiontoken','sessionkey','session_token','apikey','secret','password','bearer','accesskey','granttoken'}}
    return data
def write(path,value):
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(json.dumps(portable(value),ensure_ascii=False,indent=2)+'\n','utf8')
def export(src,dest):
    source,target=Path(src),Path(dest)
    if source.suffix=='.json':write(target,read(source))
    elif source.suffix in ('.md','.txt','.tsv','.log'):
        target.parent.mkdir(parents=True,exist_ok=True)
        target.write_text(portable(source.read_text('utf-8-sig')),'utf8')
    else:
        target.parent.mkdir(parents=True,exist_ok=True)
        shutil.copyfile(source,target)
        assert target.read_bytes()==source.read_bytes()
def fields(item,keys):
    return {key:item[key] for key in keys.split() if key in item}
def take(name,dest,files):
    for f in files.split():export(lab/name/f,dest/f)
def status(label,data):
    assert data.get('status')=='PASS',(label,str(data)[:80])
    return data

def front():
    path=current/'front-final'
    folder=out/'front'
    test=read(next(path.glob('check-*.json')))
    assert all(v==0 for checks in test.values() for v in checks.values() if type(v)==int)
    lines={}
    for sub in ['syntax/results.txt','semantics/results.txt','numbers/NumericCases.txt',
                'numbers/GenerationCases.txt','numbers/StaticCases.txt','eval/results.tsv','eval/bindings.txt',
                'eval/boundaries.txt','instances/results.tsv','instances/review.tsv']:
        export(path/sub,folder/sub)
        lines[sub]=len((path/sub).read_text('utf8').splitlines())
    baseline=repo/'evidence/phase1-v12/instances'
    deltas=[]
    for table in ['results.tsv','review.tsv']:
        old=(baseline/table).read_text('utf8').splitlines()
        new=(path/'instances'/table).read_text('utf8').splitlines()
        assert len(old)==len(new)
        for a,b in zip(old,new):
            if a==b: continue
            label,was,*_=a.split('\t')
            name,now,*_=b.split('\t')
            assert label==name
            deltas.append(dict(table=table,case=name,oldStatus=was,newStatus=now,before=a,after=b))
    changed=[s['case'] for s in deltas if s['oldStatus']!=s['newStatus']]
    assert changed==['map']
    assert '2 parts 2 cells' in next(v['after'] for v in deltas if v['case']=='map')
    write(folder/'differences.json',deltas)
    packages=next((path/'packages').glob('replay-*'))
    for f in ('lock','preview','loader','pinned','conflict','different-version','different-publisher','missing-source','damaged','unpack','mismatch','legacy'):
        export(packages/(f+'.json'),folder/'packages'/(f+'.json'))
    assert 'studio/panels@2 -> metal/tile@2' in str(read(packages/'loader.json'))
    for name in ('different-version','different-publisher'):
        assert read(packages/(name+'.json'))['code']=='TYPE_MISMATCH'
    summary=dict(status='PASS',versions='v1.2-stage8',harness=test,lines=lines,changes=changed,
        summary={f:(path/f).read_text('utf8').splitlines()[-1] for f in lines if f.endswith('.txt') and not f.startswith('eval/')})
    write(folder/'verification.json',summary)

def distribution():
    f=out/'release'
    check=read(release/'checked.json')
    clean=status('clean',read(current/'report-clean/verification.json'))
    assert clean['unchanged'] and check['verified']==clean['kit']['files']==135
    assert len(clean['projects'])==14 and clean['mcpTools']==54
    assert check['common']==117 and len(check['binaryFiles'])==7
    for sub in ['verification.json','tools.json']:export(current/'report-clean'/sub,f/sub)
    write(f/'contents.json',{name:value for name,value in check.items() if name!='changedSinceInternalBuild'})
    export(release/'RSL-0.1.0-v1.2-stage8/manifest.json',f/'manifest.json')
    a=read(lab/'earlier-final-1/verification.json')
    b=status('phase 2 records',read(lab/'earlier-final-2/replay.json'))
    n=sum(a['statusCounts'].values())
    m=sum(sum(t.values()) for t in b['totals'].values())
    assert (n,m)==(56,96)
    write(f/'legacy.json',dict(phase1=a,phase2=b,matched=n+m))
    z=next((lab/'archive-final').glob('r207-*'))
    for name in ['checks.json','compression.json']:export(z/name,out/'archive'/name)
    data=json.loads((lab/'archive-final.log').read_text('utf-8-sig',errors='replace').strip().splitlines()[-1])
    assert data['independentReader']==data['cli']==data['mcp']=='PASS'
    write(out/'archive/verification.json',data)
    for sub in ['ir','reuse','startup']:
        log=(current/f'ir-final-{sub}.log').read_text('utf-8-sig',errors='replace')
        assert 'PASS '+sub in log
        write(out/'ir'/(sub+'-replay.json'),dict(status='PASS',output=log.splitlines()))
    for item in ['ir/invalidation.json','ir/latencies.json','reuse/profiles.json','reuse/missing-rejection.json']:
        export(current/'ir-final'/item,out/'ir'/item)
    export(current/'delivered-import/comparison.json',f/'import.json')
    export(current/'delivered-replay.json',f/'replay.json')
    export(current/'delivered-diff.json',f/'diff.json')
    for slug in ['pins','scope','cross','classify']:
        target=out/slug
        name={'scope':'verified.json','classify':'summary.json'}.get(slug,'verification.json')
        result=read((current if slug in ['scope','cross','classify','reads','budget'] else lab)/(slug+'-final')/name)
        if slug!='classify':status(slug,result)
        write(target/'verification.json',result)
    for file in 'other-actor.json other-root.json changed-value.json moved-index.json siblings-apply.json other-entry-apply.json'.split():
        export(current/'scope-final'/file,out/'scope'/file)
    take('pins-final',out/'pins','named.json sdk-design_check-profile_id.json mcp-design_compile-revision.json')
    for sub in ['twin','tamper','alternative','repair']:
        records=[r for r in read(here/'portable/verification.json')['runs'] if r['case']==sub]
        assert len(records)==1
        run=records[0]
        path=base/'twinMcp/runs'/run['runId']
        row=read(path/'report.json')
        assert all(run[k]==row[k] for k in ('candidateId','runId','specId','status'))
        for name in ['candidate.rsbp','scenario.json','acceptance.json','installation.json','observations.json','report.json','history.rsev','profile.json']:
            if sub in ('tamper','alternative'):export(path/name,here/'portable'/sub/name)
    export(base/'twinMcp/verification.json',here/'portable/four-worlds.json')

def profile():
    f=out/'profiles'
    r=status('profiles',read(lab/'profiles-final/verification.json'))
    assert len(r['fresh'])==2 and r['preflight']==r['runtime']=='RECOMPILE_REQUIRED'
    write(f/'verification.json',r)
    for name in ['invalid','same','unsupported','target-changed','stale-live','rejected']:
        export(lab/'profiles-final/responses'/(name+'.json'),f/(name+'.json'))


def transfer():
    d=lab/'exchange-final'
    dst=exchange
    for f in ['offline','catalog','world','exchange','isolation','missing']:
        export(d/(f+'.json'),dst/(f+'.json'))
    catalog=read(d/'catalog.json')
    assert catalog['count']==54 and len(catalog['compiled'])==39
    assert catalog['hardFilters'] and catalog['untestedScope']
    assert all(v['status']=='STATIC_OK' for v in catalog['compiled'])
    data=read(d/'exchange.json')
    for fmt in ['nbt','litematic']:
        t=data[fmt]
        assert (t['restoredCells'],t['entities'],t['inventories'],t['reservedLosses'])==(28,2,2,2)
    count=0
    for mask in ('*.nbt','*.litematic','*.exchange.json','*.rsbp'):
        for source in d.glob(mask):
            export(source,dst/'formats'/source.name)
            count+=1
    for name in ['early','interlock','external']:
        p=d/(name+'.rsproj')
        with zipfile.ZipFile(p) as z:
            assert z.testzip() is None
            for n in z.namelist():
                if n.endswith('/'):continue
                assert all(q not in n.split('/') for q in ('..','level.dat','.git','.env','session.lock','private.json')),n
                assert all(k not in z.read(n) for k in (b'F:\\Projects\\',b'F:\\\\Projects\\\\',b'F:/Projects/',Path.home().name.encode('utf-8'))),n
        export(p,dst/p.name)
    export(current/'mounts-final/verification.json',dst/'mounts/verification.json')
    base=read(d/'results/signal-run.json')
    early=read(d/'results/signal-too-early.json')
    assert base['status']=='PASS' and early['status']=='FAIL'
    assert base['candidateId']==early['candidateId'] and base['specId']!=early['specId']
    assert base['runId']!=early['runId'] and early['diagnostics'][0]['observedGt']==10
    assert read(d/'offline.json')['runId']==base['runId']
    def verdict(label):
        row=read(d/'results'/(label+'.json'))
        return fields(row,'status code candidateId designId specId runId planId profileId parameters cells counts entry assertions diagnostics message')
    def coverage(key):
        result=read(d/'results'/(key+'.json'))['results'][0]
        return fields(result,'name entry status version coverageReview')
    matrix={n:coverage('uncovered-'+n) for n in ['profileId','orientation','environment','specId','parameters']}
    assert all(e['coverageReview']['status']=='UNVERIFIED' for e in matrix.values())
    matrix['exact']=coverage('coverage')
    assert matrix['exact']['coverageReview']['status']=='PASS'
    write(dst/'queries.json',matrix)
    approved=read(d/'isolation.json')
    assert approved['noDefaultCandidate'] and approved['conflict']=='PACKAGE_CONTENT_CONFLICT'
    assert not read(d/'results/hidden.json')['results']
    for name in ['reject-unrelated-candidate','reject-unrelated-spec','collision','hidden-lock']:
        assert verdict(name)['status']=='ERROR'
    result=dict(status='PASS',formatFiles=count,packageSelection={name:verdict(name) for name in
        ('reject-unrelated-spec','reject-unrelated-candidate','hidden-lock','collision','empty-consumer','Workshop','Collection','Shuttle')},
        observations={name:verdict(name) for name in ('signal-run','signal-too-early','failure-restored','history-check')})
    write(dst/'verification.json',result)

def workshop():
    status('workshop',read(lab/'workshop-final/verification.json'))
    take('workshop-final',exchange/'assembly','verification.json assembly/src/proving.rsl assembly/rsl.toml assembly/rsl.lock')
    for key in ('Workshop','Collection','Journey'):
        run=read(lab/'workshop-final/responses'/(key+'.json'))
        assert run['status']=='PASS'
        source=Path(run['report']).parent
        with zipfile.ZipFile(exchange/'assembly'/(key+'.zip'),'w',compression=zipfile.ZIP_DEFLATED) as z:
            for f in ('candidate.rsbp','profile.json','scenario.json','acceptance.json','report.json','observations.json','installation.json','history.rsev'):
                z.write(source/f,f)



def groups():
    d=lab/'group-final'
    dst=out/'groups'
    def one_case(row):
        result=fields(row,'status runId stage groupRunId role specId candidateId bindings rule')
        if row.get('members'):
            result['members']=[fields(m,'test status runId specId role candidateId advancedGt observedEdges') for m in row['members']]
        return result
    all_cases={}
    for slug in ['extended','fixed','roles']:
        first,located,change,actual,job=[read(d/slug/(g+'.json')) for g in ['first','located','preview','repair','job']]
        assert first['status']=='FAIL'
        assert actual['status']==('FAIL' if slug=='fixed' else 'PASS')
        assert actual['physicalChanges']==change['physicalChanges'] and len(change['physicalChanges'])==1
        assert actual['physicalChanges'][0]['sourcePath']==located['diagnostics'][0]['source']['path']=='path.lag'
        a,b=actual['attempts']
        assert a['runId']!=b['runId'] and a['specId']==b['specId'] and a['candidateId']!=b['candidateId']
        assert job['budget']['counts']['SIMULATION']==actual['budget']['counts']['SIMULATION']
        if slug!='extended':
            assert [m['status'] for m in first['members']]==[m['status'] for m in a['members']]==['FAIL','PASS']
            assert [m['status'] for m in b['members']]==['PASS','FAIL' if slug=='fixed' else 'PASS']
            assert len(set(b['bindings'].values()))==(1 if slug=='fixed' else 2)
        all_cases[slug]=dict(initial=one_case(first),
            reproduce=one_case(a),fresh=one_case(b),changes=actual['physicalChanges'],status=actual['status'],
            stop=actual['stopReason'],consumed=job['budget']['counts'],jobId=actual['jobId'])
        write(dst/(slug+'-location.json'),fields(located,'target test location diagnostics trace'))
    controls={}
    for path,need in [('no-spec/missing','ERROR'),('no-spec/unknown','ERROR'),('no-spec/allowed','STATIC_OK'),('other-target/refused','ERROR'),('env-only/env','PASS')]:
        row=read(d/(path+'.json'))
        assert row['status']==need
        controls[path]=fields(row,'status entry test code message candidateId runId')
        if path=='env-only/env':controls[path]['fixtureId']=row['fixtureId']
    write(dst/'verification.json',dict(status='PASS',cases=all_cases,controls=controls))

def jobs():
    f=current/'jobs-final/summary'
    t=status('jobs',read(f/'verification.json'))
    s=t['simulations']
    assert len(s['receipts'])==3
    for name in ('verification','events','trace'):
        export(f/(name+'.json'),out/'jobs'/(name+'.json'))

def deployment():
    src=current/'deploy-final/records'
    dst=out/'deployment'
    result=status('deployment',read(src/'server.json'))
    assert len(result['committed'])==1
    summary={}
    for name,expected in [('preview','PREVIEW'),('plan','PLANNED'),('unshared-2','FORBIDDEN'),('unshared-5','FORBIDDEN'),
      ('denied-2','FORBIDDEN'),('denied-5','FORBIDDEN'),('view-only','FORBIDDEN'),('revoked','SESSION_REVOKED'),
      ('wrong-candidateId','CANDIDATE_MISMATCH'),('wrong-planRevision','STALE_REVISION'),
      ('worker-cli','READY'),('worker-java','READY'),('worker-sdk','READY'),('worker-mcp','READY'),
      ('step','APPLIED'),('progress','READY'),('after','READY')]:
        item=read(src/(name+'.json'))
        assert item['status']==expected
        summary[name]=fields(item,'status code placementId candidateId deploymentId planRevision phase next observationGt')
    v=summary['worker-mcp']
    for caller in ('cli','java','sdk','mcp'):
        row=summary['worker-'+caller]
        assert row['candidateId']==result['candidate'] and row['deploymentId']==result['deployment'] and row['planRevision']==v['planRevision']
    write(dst/'verification.json',dict(status='PASS',transport=result['transport'],candidate=result['candidate'],
       deployment=result['deployment'],committed=list(result['committed']),calls=summary,observations=read(src/'observations.json')))

def lesson():
    src=current/'lesson-final'
    result=status('lesson',read(src/'verification.json'))
    assert [(t['finishGt'],t['status']) for t in result['cases']]==[(8,'PASS'),(10,'FAIL')]
    write(out/'lesson/verification.json',result)
def replace():
    result=status('replace',read(current/'replace-final/verification.json'))
    assert result['sourcePreserved'] and result['sameSpec']
    write(out/'replace/verification.json',result)
def original():
    src=lab/'original-final'
    result=status('original',read(src/'verification.json'))
    assert result['distinctMemberRuns']==20 and len(result['groups'])==10 and len(result['callers'])==4
    assert result['mixedSelectorsRejected'] and result['splicingRejected'] and result['duplicateIgnored']
    take('original-final',out/'original','verification.json before.rsl after.rsl')
    for f in src.glob('*.json'):
        if f.name.endswith('.request.json'):continue
        v=read(f)
        if 'supplemental' in v and 'originalRuns' in v:write(out/'original'/f.name,v)
def bindings():
    res=status('bindings',read(lab/'bnd-06/verification.json'))
    assert res['initial']!=res['new'] and res['runId']
    write(out/'bindings/verification.json',res)


def syntax():
    data=read(lab/'writes-final/normalized.json')
    assert len(data)==5 and len({e['write'] for e in data})==5
    write(out/'writes/normalized.json',data)
    v=status('pause',read(lab/'pause-final/verification.json'))
    assert len(v['preserved'])==2 and 'NO_SOLUTION' in v['conflict']
    write(out/'pause/verification.json',v)
    export(lab/'pause-final/responses/blocked-layout.json',out/'pause/layout.json')
    export(lab/'pause-final/responses/clear-physical.json',out/'pause/physical.json')
def inputs():
    inp=status('inputs',read(lab/'inputs-final/verification.json'))
    assert len(inp['cases'])==3 and len(inp['rejected'])==4
    write(out/'inputs/verification.json',inp)
def shared():
    pairs=read(lab/'shared-final/matrix.json')
    assert len(pairs)==len({v['run'] for v in pairs})==4
    assert len({v['spec'] for v in pairs})==len({v['candidate'] for v in pairs})==2
    assert {v['label']:v['status'] for v in pairs}=={'C1-S0':'FAIL','C0-S1':'FAIL','C0-S0':'PASS','C1-S1':'PASS'}
    assert all((v['actual']==v['expected'])==(v['status']=='PASS') for v in pairs)
    write(out/'shared/matrix.json',pairs)
def roles():
    rows=read(lab/'roles-final/roles.json')
    assert [(v['name'],v['status'])for v in rows]==[('same','FAIL'),('same','FAIL'),('split','PASS'),('either','PASS'),('nested','PASS')]
    assert len({v['runId'] for v in rows})==5 and rows[0]['specId']==rows[1]['specId']
    write(out/'roles/roles.json',rows)
def protocol():
    p=current/'stdio_flow-final'
    dest=out/'stdio'
    v=status('stdio',read(p/'verification.json'))
    assert v['tools']==54 and len(set(v['processes']))==2 and v['sourcePreserved'] and v['readOnly']
    assert v['wrongCandidate']=='CANDIDATE_MISMATCH' and len(v['physicalChanges'])==1
    a,b,c=[v[k] for k in ['initial','reproduction','fresh']]
    assert len({z['runId'] for z in [a,b,c]})==3 and a['specId']==b['specId']==c['specId']
    assert a['status']==b['status']=='FAIL' and c['status']=='PASS'
    for n in ['verification','project','catalog','diagnosed','draft','mismatch']:
        export(p/(n+'.json'),dest/(n+'.json'))
    export(p/'夜航信号/rsl.toml',dest/'rsl.toml')
    export(p/'夜航信号/src/night.rsl',dest/'src/night.rsl')
    result=read(p/'submitted.json')['result']
    write(dest/'attempts.json',result['attempts'])


def budget():
    for slug in ['budget','reads']:
        result=status(slug,read(current/(slug+'-final')/'verification.json'))
        write(out/slug/'verification.json',result)
    for sub in ['channel/src/cascade.rsl','sdk.json','mcp.json']:
        export(current/'reads-final'/sub,out/'reads'/sub)

def calibration():
    d=lab/'calibration-final'
    result=status('probe comparison',read(d/'comparison.json'))
    assert len(result['cases'])==5
    for key,row in result['cases'].items():
        status(key,row)
        assert set(row['runs'])=={'reference-on','reference-off','runner-on','runner-off'}
        for q in row['runs'].values():
            assert q['boundaries']==50 and q['events']['drive']==4
        for test in row['comparisons'].values():
            assert test['firstDifference'] is None and test['firstBoundaryDifference'] is None
    t=out/'calibration'
    write(t/'comparison.json',result)
    with zipfile.ZipFile(t/'readback.zip','w',compression=zipfile.ZIP_DEFLATED) as z:
        for source in sorted(d.rglob('*')):
            if not source.is_file() or '.engine' in source.parts:continue
            if source.suffix not in {'.json','.xml','.tsv','.rsbp','.rsev'}:continue
            z.write(source,source.relative_to(d).as_posix())

def tutorial():
    d=current/'tutorial-final'
    data=status('tutorial',read(d/'verification.json'))
    assert len(data['runs'])==5 and data['blocks']==7 and data['connections']==8
    assert data['sourcePreserved'] and data['reopenedRunId']==data['runs'][-1]['runId']
    for name in ['verification','diagnosis','draft','fixed','plan','patched']:
        export(d/(name+'.json'),out/'tutorial'/(name+'.json'))

def rejudge():
    from collections import Counter
    t=current/'timing-review'
    v=read(t/'replayed.json')
    assert v['replayed']==len(v['records'])==21 and all(not q['differences'] for q in v['records'])
    checked=sorted(p.name for p in t.glob('*.json'))
    for name in checked:
        assert read(t/name)==read(here/'timing'/name),name
    replay=read(current/'native-review/results.json')
    meta=read(here/'native/terminal.json')['native']
    assert len(replay)==meta['total']==62 and all(r['matches'] for r in replay.values())
    site=meta['siteRejections']
    assert len(site)==2 and all(replay[k]['actual']=='FAIL' for k in site)
    actual=Counter(row['actual'] or 'measurement' for k,row in replay.items() if k not in site)
    assert actual==meta['conclusions']
    results=dict(status='PASS',source='RSL-0.1.0-v1.2-stage8',mode='offline',timing=checked,
      timingJudgments=v['replayed'],timingDifferences=0,completed=meta['completedWithObservations'],
      siteRejections=site,nativeJudgments=len(replay),nativeOutcomes=dict(actual),native=replay)
    write(out/'release/rejudge.json',results)

if __name__=='__main__':
    for action in sys.argv[1:]:
        print(action,flush=True)
        globals()[action]()
        print('PASS',action)
