"""Use the shipped JARs, not a compiler rebuilt from the workspace, for phase 1's source cases."""
from pathlib import Path
import sys, os, json, subprocess, shutil, zipfile, re
root=Path(__file__).resolve().parents[3]
base=root/'evidence/phase1-v12'
kit,x=(Path(p).resolve() for p in sys.argv[1:3])
x.mkdir(parents=True,exist_ok=True)
active=sys.argv[3:] or ['syntax','semantics','numbers','eval','instances','packages']
env=dict(os.environ,RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'),RSL_LIBRARY=str(kit/'library'))
cp=str(kit/'tools/lib/*')
profile=kit/'examples/twin/profiles/lab-fabric.json'
results={}
def call(label,*cmd):
    p=subprocess.run(cmd,env=env,cwd=root,capture_output=True)
    (out/(label+'.txt')).write_bytes(p.stdout)
    if p.stderr:(out/(label+'.err')).write_bytes(p.stderr)
    print(folder,label,p.returncode,p.stdout.decode('utf8','replace').splitlines()[-1:][0][:104] if p.stdout.strip() else '',flush=True)
    if p.returncode!=0:
        print(p.stderr.decode('utf8','replace')[:432])
    return p.returncode
for folder in active:
    home=base/folder
    out=x/folder
    classes=out/'classes'
    classes.mkdir(parents=True)
    results[folder]={}
    status=results[folder]
    if folder=='packages':
        # Package v2 stores the selected scenario in its original acceptance group.
        script=(home/'replay.py').read_text('utf8').replace('Path(__file__).resolve().parents[3]',f'Path({str(root)!r})')
        script=script.replace('lab = ROOT / ".lab/phase1-v12/packages"',f'lab = Path({str(out)!r})')
        script=script.replace('library = ROOT / "library"',f'library = Path({str(kit/"library")!r})')
        script=script.replace('archive.read(summary["spec"]))["dependencies"]','archive.read(summary["spec"]))["members"][0]["scenario"]["dependencies"]')
        (out/'packages.py').write_text(script,'utf8')
        status['run']=call('packages',sys.executable,'-B',out/'packages.py','--classpath',cp)
        continue
    sources=list(home.glob('*.java'))
    if folder=='syntax':
        # Named connector arguments and partial player overrides now parse. Retain
        # malformed versions as syntax errors and check the two additions positively.
        boundary=(home/'Boundary.java').read_text('utf8')
        boundary=boundary.replace('"connect a -> b using x()"','"connect a -> b using x(,)"').replace('"player x at p"','"player x at"')
        boundary=boundary.replace('"use Site(p)")) accept','"use Site(p)", "connect a -> b using x()", "player x at p")) accept')
        (out/'Boundary.java').write_text(boundary,'utf8')
        replay=(home/'Replay.java').read_text('utf8')
        # The former unimplemented map and expect-all cases now have positive contracts.
        replay=replay[:replay.index('        if (name.equals("map"))')] + replay[replay.index('        var cells = c.compile'):]
        replay=replay.replace('project(cases, "map", 0);','project(cases, "map", 2);')
        head=replay.index('            try {',replay.index('if (name.equals("together"))'))
        end=replay.index('        }\n    }',head)
        replay=replay[:head]+"""            var compiled=c.compileTest(bench, p.entry(), Map.of(), new WorkBudget(), Map.of(), Map.of());
            require(compiled != null, "expect all");
"""+replay[end:]
        (out/'Replay.java').write_text(replay,'utf8')
        sources=[out/'Boundary.java',out/'Replay.java']
    status['javac']=call('compile','javac','--release','25','-encoding','UTF-8','-proc:none','-d',classes,'-cp',cp,*sources)
    if status['javac']:continue
    java=['java','-Dfile.encoding=UTF-8','-Dstdout.encoding=UTF-8',f"-Drsl.library={kit/'library'}",'-cp',str(classes)+os.pathsep+cp]
    if folder in ('syntax','numbers'):
        with zipfile.ZipFile(root/'evidence/gap-v12/复核材料.zip') as archive:
            for path in archive.namelist():
                if re.fullmatch(r"cases/[\w-]+/(?:src/[\w-]+\.rsl|rsl\.(?:lock|toml))",path):
                    archive.extract(path,out)
        for case in (out/'cases').iterdir():
            if case.is_dir():
                (case/'profiles').mkdir()
                shutil.copyfile(profile,case/'profiles/lab-fabric.json')
    if folder=='syntax':
        status['run']=call('results',*java,'Replay',out/'cases')
    elif folder=='semantics':
        status['run']=call('results',*java,'dev.rsl.compiler.Verify',profile,home/'inputs.txt')
    elif folder=='numbers':
        status['numeric']=call('NumericCases',*java,'NumericCases')
        candidates=[]
        for case in ('int8','widen','widenBoth'):
            code=call(case,*java,'dev.rsl.tools.Main','compile','--project',out/'cases'/case,'--json')
            r=json.loads((out/(case+'.txt')).read_bytes())
            if case=='int8':
                s=r['diagnostics'][0]['source']
                assert code==2 and (s['file'],s['line'],s['column'])==('src/rack.rsl',3,35)
                assert '200 outside Int8' in r['diagnostics'][0]['message']
            else:
                assert code==0 and r['counts']=={'minecraft:glass':1}
                candidates.append(r['blueprint'])
        status['generation']=call('GenerationCases',*java,'GenerationCases',profile,*candidates)
        status['static']=call('StaticCases',*java,'StaticCases',profile,base/'calibration/profile/profile.json')
    elif folder=='eval':
        status['run']=call('eval',*java,'dev.rsl.compiler.Replay',home,out)
    elif folder=='instances':
        with zipfile.ZipFile(root/'evidence/gap-v12/复核材料.zip') as archive:
            for name in 'uniform newrows dup unbound private exposed pair policy impl used map skip holder limit slack head'.split():
                (out/(name+'.rsl')).write_bytes(archive.read('cases/'+name+'/src/rack.rsl'))
        status['run']=call('instances',*java,'Replay',home,out,profile)
    else:raise ValueError(folder)
    for name in ['results.tsv','review.tsv','bindings.txt','boundaries.txt','results.txt','NumericCases.txt','GenerationCases.txt','StaticCases.txt']:
        if (home/name).is_file() and (out/name).is_file():
            a,b=[(directory/name).read_text('utf-8-sig').splitlines() for directory in (home,out)]
            changes=[i+1 for i in range(max(len(a),len(b))) if a[i:i+1]!=b[i:i+1]]
            print(folder,name,len(a),len(b),'changed',len(changes),changes[:7])
            status[name]=dict(previous=len(a),current=len(b),differences=changes)
(x/('check-'+'-'.join(active)+'.json')).write_text(json.dumps(results,indent=2),'utf8')
assert not [(k,v) for k,r in results.items() for v in r.values() if type(v)==int and v]
