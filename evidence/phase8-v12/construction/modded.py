"""Build an independent Fabric device JAR. Compare a saved machine across registry order and stack-limit changes."""
from pathlib import Path
import argparse,json,os,shutil,subprocess,sys,zipfile

HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[2]

def read(p):
    return json.loads(p.read_text(encoding='utf-8-sig'))

def save(p,value):
    p.write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n',encoding='utf8')

def main():
    p=argparse.ArgumentParser()
    p.add_argument('--kit',type=Path,required=True)
    p.add_argument('--out',type=Path,required=True)
    p.add_argument('--overlay',type=Path)
    p.add_argument('--classpath',type=Path,help='Optional Fabric server compile classpath')
    p.add_argument('--compile-only',action='store_true')
    p.add_argument('--reuse',type=Path,help='Reuse checked inputs from an earlier development run')
    p.add_argument('--only',nargs='+',choices=['warm','original','copy','changed'])
    args=p.parse_args()
    kit=args.kit.resolve()
    work=args.out.resolve()
    reuse=args.reuse.resolve() if args.reuse else None
    work.mkdir(parents=True)
    (work/'tmp').mkdir()
    jdk=Path(os.environ.get('JAVA_HOME',''))
    if not (jdk/'release').is_file() or 'JAVA_VERSION="25' not in (jdk/'release').read_text():
        jdk=next(Path('C:/Program Files/Eclipse Adoptium').glob('jdk-25*'))
    os.environ.update(JAVA_HOME=str(jdk),RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),
                      RSL_STATE_HOME=str(work/'state'),TEMP=str(work/'tmp'),TMP=str(work/'tmp'))
    mods=(args.overlay or kit/'mods').resolve()
    engine=Path(os.environ['RSL_ENGINE_HOME']).resolve()
    config=read(engine/'engine.json')
    provider=next(mods.glob('rsl-fabric-*.jar'))
    cp=[str(provider),*map(str,(kit/'tools/lib').glob('*.jar'))]
    if args.classpath:
        cp.append(args.classpath.read_text(encoding='utf-8-sig').strip())
    else:
        for key in ('server','loader','fabricLibraries','gameLibraries','mods'):
            cp.extend(str(engine/e['file']) for e in config[key])
        for jar in (engine/e['file'] for e in config['mods']):
            with zipfile.ZipFile(jar) as archive:
                for path in archive.namelist():
                    if path.startswith('META-INF/jars/fabric-gametest-api-') and path.endswith('.jar'):
                        dep=work/Path(path).name
                        dep.write_bytes(archive.read(path))
                        cp.append(str(dep))
    command=[jdk/'bin/javac.exe','-J-XX:ActiveProcessorCount=2','-encoding','UTF-8','-proc:none','-cp',os.pathsep.join(cp),
             '-d',work/'classes',*sorted((HERE/'modded').glob('*.java'))]
    options=work/'compile.args'
    options.write_text('\n'.join(json.dumps(str(arg).replace('\\','/'),ensure_ascii=False) for arg in command[2:]),
                       encoding='utf8')
    subprocess.run([command[0],command[1],'@'+str(options)],cwd=work,check=True)
    device=work/'rsl-yard.jar'
    with zipfile.ZipFile(device,'w',compression=zipfile.ZIP_DEFLATED) as z:
        for base,pattern in ((HERE/'modded','*.json'),(work/'classes','*.class')):
            for file in sorted(base.rglob(pattern)):
                z.write(file,file.relative_to(base).as_posix())
    if args.compile_only:
        print(device)
        return
    def source(phase):
        return reuse/phase if reuse and not (work/phase).exists() else work/phase
    def compile_project():
        project=work/'project'
        (project/'src').mkdir(parents=True)
        (project/'profiles').mkdir()
        shutil.copy2(HERE.parent/'space/project/rsl.toml',project/'rsl.toml')
        shutil.copy2(HERE/'modded/Bench.rsl',project/'src/Bench.rsl')
        shutil.copy2(source('warm')/'result/profile.json',project/'profiles/lab-fabric.json')
        args=[jdk/'bin/java.exe','-Dfile.encoding=UTF-8','-XX:ActiveProcessorCount=2','-cp',kit/'tools/lib/*',
              'dev.rsl.tools.Main','compile','verification.yard.Bench','--project',project,'--out',work/'Bench.rsbp','--json']
        with (work/'compile.json').open('wb') as out:
            run=subprocess.run(args,stdout=out,cwd=work)
        result=read(work/'compile.json')
        assert run.returncode==0 and result['status']=='STATIC_OK',(result.get('message'),result.get('diagnostics'))
    for phase in args.only or ['warm','original','copy','changed']:
        call=[sys.executable,'-u','-B',HERE/'run.py','modded','--kit',kit,'--devices',device,'--phase',phase,'--out',work/phase]
        if args.overlay:
            call+=['--overlay',mods]
        if phase=='original':
            compile_project()
        if phase!='warm':
            call+=['--blueprint',source('Bench.rsbp')]
        if phase in ('copy','changed'):
            call+=['--load',source('original')/'world']
        subprocess.run(call,cwd=work,check=True)
        folder=work/phase/'result'
        profile=read(folder/'profile.json')
        catalog=profile['catalog']
        numbers=read(folder/'registry.json')
        assert catalog['items']['rsl_yard:gauge']['maxStackSize']==numbers['stackLimit']
        assert set(catalog['tags']['minecraft:block']['rsl_yard:bench'])=={'rsl_yard:emitter','rsl_yard:spacer'}
        assert set(catalog['tags']['minecraft:item']['rsl_yard:bench'])=={'rsl_yard:emitter','rsl_yard:gauge'}
        assert 'enabled' in str(catalog['blocks']['rsl_yard:emitter'])
        print(phase,profile['profileId'],numbers['rawRegistrationNumbers'],numbers['stackLimit'],flush=True)
    records={k:read(source(k)/'result/retained.json') for k in ('original','copy','changed')}
    a,b,c=records.values()
    assert a['installed']['deploymentId']==b['readback']['deploymentId']==c['existing']['deploymentId']
    assert a['profileId']==b['profileId']!=c['profileId']
    assert a['rawRegistrationNumbers']!=b['rawRegistrationNumbers']==c['rawRegistrationNumbers']
    assert [v['power'] for v in b['clicks']]==[0,12]
    assert all(v['stockBefore']==v['stockAfter']==12 for v in records.values())
    assert all(c[k]['status']=='RECOMPILE_REQUIRED' for k in ('existing','new','preview'))
    save(work/'modded.json',records)
    print('PASS',a['profileId'],b['profileId'],c['profileId'],flush=True)

if __name__=='__main__':
    sys.stdout.reconfigure(encoding='utf8',errors='replace')
    main()

