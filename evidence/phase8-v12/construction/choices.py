"""Exercise different routes of the same machine through the public compiler and test commands."""
import argparse,json,os,shutil,subprocess,sys,zipfile
from pathlib import Path

HERE=Path(__file__).resolve().parent

def read(p):return json.loads(p.read_text(encoding='utf-8-sig'))
def save(p,obj):p.write_text(json.dumps(obj,indent=2,ensure_ascii=False)+'\n',encoding='utf8')

def main():
    p=argparse.ArgumentParser()
    p.add_argument('--kit',type=Path,required=True)
    p.add_argument('--out',type=Path,required=True)
    p.add_argument('--static',action='store_true')
    args=p.parse_args()
    kit=args.kit.resolve()
    work=args.out.resolve()
    project=work/'cable'
    (project/'src').mkdir(parents=True)
    (work/'tmp').mkdir()
    shutil.copy2(HERE.parent/'space/project/rsl.toml',project/'rsl.toml')
    shutil.copytree(kit/'examples/logic/profiles',project/'profiles')
    source=(HERE/'Choice.rsl').read_text(encoding='utf8')
    (project/'src/cable.rsl').write_text(source,encoding='utf8')
    jdk=Path(os.environ.get('JAVA_HOME',''))
    if not (jdk/'release').is_file() or 'JAVA_VERSION="25' not in (jdk/'release').read_text():
        jdk=next(Path('C:/Program Files/Eclipse Adoptium').glob('jdk-25*'))
    os.environ.update(JAVA_HOME=str(jdk),RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),
                      RSL_STATE_HOME=str(work/'state'),TEMP=str(work/'tmp'),TMP=str(work/'tmp'))
    commands=[]
    def cli(key,*args,project=project):
        cmd=[jdk/'bin/java.exe','-Dfile.encoding=UTF-8','-XX:ActiveProcessorCount=2','-cp',kit/'tools/lib/*',
             'dev.rsl.tools.Main',*args,'--project',project,'--json']
        commands.append(list(map(str,cmd)))
        save(work/'commands.json',commands)
        f=work/(key+'.json')
        with f.open('wb') as out,(work/(key+'.log')).open('wb') as err:
            run=subprocess.run(commands[-1],cwd=work,stdout=out,stderr=err)
        result=read(f)
        assert run.returncode==0 and result.get('status') in (None,'STATIC_OK','PASS'),(key,result.get('status'),result.get('message'),result.get('diagnostics'))
        return result
    cmd=['compile','verification.rig.Cable','--test','verification.rig.CheckA']
    a=cli('plain',*cmd)
    alt=cli('survey',*cmd,'--site',json.dumps({'id':'Survey','occupied':[[3,1,0],[3,0,0]]}))
    order=cli('order',*cmd,'--searchOrder','distance')
    fork=work/'lighter'
    shutil.copytree(project,fork,ignore=shutil.ignore_patterns('out','.rsl'))
    (fork/'src/cable.rsl').write_text(source.replace('maximize volume()','minimize volume()'),encoding='utf8')
    changed=cli('changed',*cmd,project=fork)
    assert a['designId']==alt['designId']==order['designId']!=changed['designId']
    assert a['candidateId']!=alt['candidateId'] and a['parts']!=alt['parts']
    path=Path(a['blueprint'])
    baseline=path.read_bytes()
    trial=read(path.parent/'scenario.json')
    b=cli('frozen','freeze','verification.rig.CheckB','--blueprint',path)
    repeat=b['members'][0]['scenario']
    assert b['specId']!=a['specId'] and trial['mounts']!=repeat['mounts']
    assert 'player.inspector' in trial['conditions'] and 'diamond' in str(trial) and 'minecart' in str(trial)
    fields=['candidateId','profileId','designId','counts','tests','cells','parts']
    summary={'routes':[], 'search':{'designId':order['designId'],'order':order['generation']['searchOrder']},
             'preference':{'designId':changed['designId']},
             'trial':{'specId':a['specId'],'mount':trial['mounts'],'player':trial['conditions']['player.inspector']},
             'second':{'specId':b['specId'],'mount':repeat['mounts']}}
    for name,data in [('CableA',a),('CableB',alt)]:
        bp=Path(data['blueprint'])
        manifest=json.loads(zipfile.ZipFile(bp).read('manifest.json'))
        assert manifest['candidateId']==data['candidateId'] and manifest['entityCount']==0 and manifest['blockEntityCount']==1
        assert len(manifest['metadata']['tests'])==2
        summary['routes'].append({key:data[key] for key in fields})
        shutil.copyfile(bp,work/(name+'.rsbp'))
    if not args.static:
        actual=cli('test','test','verification.rig.CheckA','--blueprint',path,'--offline','--checkpoints','[2]','--results',work/'runs')
        run=Path(actual['report']).parent
        state=read(run/'history/0/pre-2.rssp')
        seen=read(run/'observations.json')
        assert actual['candidateId']==a['candidateId'] and actual['status']=='PASS' and len(seen['injections'])>=2
        summary['measured']={'runId':actual['runId'],'candidateId':actual['candidateId'],'initial':seen['initialContentsByTrial'][0],
                             'injected':seen['injections'],'snapshot':{'file':'pre-2.rssp','sections':list(state)}}
    assert baseline==path.read_bytes()==(work/'CableA.rsbp').read_bytes()
    summary['physicalUnchanged']=True
    save(work/'choices.json',summary)
    print('PASS',a['designId'],a['candidateId'],alt['candidateId'],flush=True)

if __name__=='__main__':
    sys.stdout.reconfigure(encoding='utf8',errors='replace')
    main()

