"""Rebind the unmodified release's candidate to a closed save and run its frozen trial in a new copy."""
import argparse,json,os,shutil,subprocess,sys
from pathlib import Path

def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))

def write(path,value):
    path.write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n',encoding='utf8')

def main():
    p=argparse.ArgumentParser()
    p.add_argument('case',choices=('portal','freight'))
    p.add_argument('--kit',type=Path,required=True)
    p.add_argument('--source',type=Path,required=True)
    p.add_argument('--out',type=Path,required=True)
    a=p.parse_args()
    src=a.source.resolve()
    root=a.out.resolve()
    root.mkdir(parents=True)
    kit=a.kit.resolve()
    project=root/'trial'
    tmp=root/'tmp'
    tmp.mkdir()
    jdk=Path(os.environ.get('JAVA_HOME',''))
    if not (jdk/'release').is_file() or 'JAVA_VERSION="25' not in (jdk/'release').read_text():
        jdk=next(Path('C:/Program Files/Eclipse Adoptium').glob('jdk-25*'))
    os.environ.update(JAVA_HOME=str(jdk),RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),
                      RSL_STATE_HOME=str(root/'state'),TEMP=str(tmp),TMP=str(tmp))
    commands=[]
    def invoke(name,*args,expected=('STATIC_OK',)):
        cmd=[jdk/'bin/java.exe','-Dfile.encoding=UTF-8','-cp',kit/'tools/lib/*','dev.rsl.tools.Main',*args,'--json']
        commands.append(list(map(str,cmd)))
        write(root/'commands.json',commands)
        f=root/(name+'.json')
        with f.open('wb') as log,(root/(name+'.log')).open('wb') as err:
            run=subprocess.run(commands[-1],stdout=log,stderr=err,cwd=root)
        answer=read(f)
        if answer.get('status') not in expected:
            raise RuntimeError((name,run.returncode,answer.get('status'),answer.get('message'),answer.get('diagnostics')))
        return answer
    if a.case=='portal':
        deployment=read(src/'result/revised.json')
        original=src/'config/rsl/Relay.rsbp'
        name='demo.relay.DeployTransfer'
        shutil.copytree(src/'relay',project,ignore=shutil.ignore_patterns('out','.rsl'))
        with (project/'src/relay.rsl').open('a',encoding='utf8') as f:
            f.write('\n'+Path(__file__).with_name('DeploymentTrial.rsl').read_text(encoding='utf8'))
    else:
        deployment=read(src/'result/worksite.json')['moved']
        original=src/'config/rsl/Pair.rsbp'
        name='verification.freight.Accounts'
        shutil.copytree(src/'freight',project,ignore=shutil.ignore_patterns('out','.rsl'))
    archived_profile=Path(str(original)+'.files')/'profile.json'
    if archived_profile.exists():
        shutil.copy2(archived_profile,project/'profiles/lab-fabric.json')
    assert read(project/'profiles/lab-fabric.json')['profileId']==deployment['compiledProfile']
    world=src/'world'
    id=deployment['deploymentId']
    before=world/'rsl/build'/id/'plan.json'
    archived=world/'rsl/build'/deployment['parentDeploymentId']/'plan.json'
    raw=before.read_bytes()
    old=read(archived)
    assert id!=old['deploymentId'] and old['archived'] and old['worldId']==deployment['worldId']
    assert old['design']['candidateId']==deployment['candidateId'] and old['design']['mounts']!=deployment['mounts']
    bp=root/'deployment.rsbp'
    command=['deployment-view',original,'--world',world,'--deployment-id',id,'--project',project,'--test',name]
    wrong=invoke('wrong',*command,'--plan-revision',str(deployment['planRevision']+1),'--out',root/'stale.rsbp',expected=('ERROR',))
    assert 'STALE_PLAN' in str(wrong) and not (root/'stale.rsbp').exists(),wrong
    view=invoke('view',*command,'--plan-revision',str(deployment['planRevision']),'--out',bp)
    source=view['source']
    assert source['sourceCandidateId']==deployment['candidateId'] and view['candidateId']!=deployment['candidateId']
    assert source['profileId']==deployment['deploymentProfileId'] and source['worldId']==deployment['worldId']
    assert source['mounts']==deployment['mounts'] and source['parentDeploymentId']==old['deploymentId']
    assert all(view['installation']['parts'][k]['target']==m['target'] for k,m in deployment['mounts'].items())
    result=invoke('test','test','--blueprint',bp,'--results',root/'runs',expected=('PASS',))
    run=Path(result['report']).parent
    observed=read(run/'observations.json')
    actual=read(run/'installation.json')
    assert raw==before.read_bytes() and original.read_bytes()==(before.parent/'candidate.rsbp').read_bytes()
    assert result['specId']==view['specId']!=view['sourceSpecId'] and result['worldRevision']==view['worldRevision']
    assert observed['candidateId']==view['candidateId'] and observed['profileId']==view['profileId']
    assert actual['parts']==view['installation']['parts'] and actual['deploymentSnapshot']==source
    for part,m in source['mounts'].items():
        step=actual['parts'][part]
        assert step['target']==m['target'] and step['dimension']==m['dimension'] and set(step['offset'].values())=={0}
    report={'case':a.case,'status':result['status'],'source':source,'candidateId':view['candidateId'],
            'sourceSpecId':view['sourceSpecId'],'specId':view['specId'],'worldRevision':view['worldRevision'],
            'observedProfileId':observed['profileCheck']['running'],'runId':result['runId'],'site':observed['site']['status'],
            'before':old['design']['mounts'],'after':source['mounts'],'observed':observed['mounts'],
            'installation':actual['parts'],'unmodifiedPlan':True,'stalePlan':wrong['code'],'checks':result['checks']}
    if a.case=='portal':
        rows=observed['portalLinks']
        events={r['event']:r for r in rows if r.get('item')=='minecraft:amethyst_shard'}
        assert {'pairing','entered','left','arrived'}.issubset(events),events
        assert len({r['uuid'] for r in events.values()})==1 and {r['count'] for r in events.values()}=={7}
        assert events['pairing']['status']=='PASS' and events['arrived']['status']=='PASS'
        assert events['arrived']['sourceAbsent'] and events['arrived']['insideDestination']
        contacts=next(row for row in rows if row['event']=='installed')
        originalPair=read(src/'result/arrival.json')['pairs'][0]
        for side in ('from','to'):
            assert originalPair[side]['port']['position']==contacts[side]['contact']
        report['transfers']=rows
    else:
        items=observed['initialContentsByTrial'][0]
        assert len([item for item in items if item['id']=='minecraft:hopper_minecart'])==2
        assert len([item for item in items if item['id']=='minecraft:barrel'])==2
        assert all(not item['resident'] for item in items)
        report['contents']=items
    write(root/'retest.json',report)
    print('PASS',a.case,view['candidateId'],result['runId'],flush=True)

if __name__=='__main__':
    sys.stdout.reconfigure(encoding='utf8',errors='replace')
    main()
