"""Verify the actual extracted Windows kit in place, writing only to a separate review directory."""
from pathlib import Path
import json, re, subprocess, sys, os
from zipfile import ZipFile

def read(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))
def save(path, obj):
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(json.dumps(obj,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
def invoke(root,args,code=0):
    env=dict(os.environ,PYTHONUTF8='1',PYTHONDONTWRITEBYTECODE='1',RSL_LIBRARY=str(root/'library'))
    r=subprocess.run(list(map(str,args)),env=env,cwd=root,capture_output=True)
    text=r.stdout.decode('utf-8-sig','replace').strip()
    if r.returncode!=code:raise RuntimeError((r.returncode,args[:3],text[:420],r.stderr[-350:]))
    return text

def inspect_kit(kit):
    manifest=read(kit/'manifest.json')
    actual={f.relative_to(kit).as_posix():f.stat().st_size for f in kit.rglob('*') if f.is_file()}
    expected={i['name']:i['bytes'] for i in manifest['files']}
    actual.pop('manifest.json')
    assert actual==expected, (set(actual)^set(expected))
    assert manifest['version']=='0.1.0'
    assert not any(set(i.lower().split('/'))&{'world','worlds','saves','playerdata','.lab','out','__pycache__','credentials'} for i in actual)
    jars=[x for x in actual if x.endswith('.jar')]
    assert len(jars)==7 and all(Path(x).name.startswith(('rsl-','gson-','error_prone_annotations-')) for x in jars)
    mod=kit/'mods/rsl-fabric-0.1.0.jar'
    with ZipFile(mod) as z:
        desc=json.loads(z.read('fabric.mod.json'))
        assert desc['version']=='0.1.0' and desc['depends']['minecraft']=='26.4.1'
        assert 'META-INF/jars/rsl-core-0.1.0.jar' in z.namelist()
        assert not any(x.startswith(('net/minecraft/','assets/minecraft/')) for x in z.namelist())
    with ZipFile(kit/'examples/twin-pass.rsproj') as z:
        b=json.loads(z.read('bundle.json'))
        assert 'tail = 2rt' in z.read('src/twin.rsl').decode()
        assert z.read(b['blueprint'])==(kit/'preview/twin-pass.rsbp').read_bytes()
        assert all(x.endswith(('.rsl','.toml','.lock','.json','.rsbp','.rsev')) for x in z.namelist())
    links=0
    for doc in kit.rglob('*.md'):
        text=doc.read_text(encoding='utf-8-sig')
        for url in re.findall(r'\]\(([^)]+)\)',text):
            if not url.startswith(('http:','https:','#')):
                assert (doc.parent/url.split('#')[0]).exists(), (doc.name,url)
                links+=1
    return dict(files=len(actual)+1,links=links,mod=mod.name,version=desc['version'],nestedCore=True,dependencies=jars)

def review(kit,output):
    def cli(*args,code=0):
        return json.loads(invoke(kit,[kit/'rsl.bat',*args,'--json'],code))
    os.environ['RSL_STATE_HOME']=str(output/'state')
    before=inspect_kit(kit)
    build=read(kit/'manifest.json').get('build')
    records=[]
    for label,verdict,delay,rc in [('twin-fail','FAIL',10,1),('twin-pass','PASS',8,0)]:
        d=output/label
        d.mkdir(parents=True)
        bp=Path('preview')/(label+'.rsbp')
        base=bp.with_suffix('.rsbp.files')
        report=base/'report.json'
        log=read(kit/report)
        data=dict(transport='cli',design_query=cli('query',bp,'--report',report,'--port','outB',code=rc),
            trace_read=cli('trace',report,'--port','outB','--from','0gt','--to','12gt'),
            trace_page=cli('trace',report,'--port','outB','--from','0gt','--to','12gt','--offset','5','--limit','7'),
            source_locate=cli('locate',bp,'--instance','b.path.bed','--pos','2,1,0'),
            verified=cli('test','--blueprint',bp,'--report',report,code=rc))
        save(d/'cli-results.json',data)
        java=Path(os.environ['JAVA_HOME'])/'bin/java.exe' if os.name=='nt' and 'JAVA_HOME' in os.environ else 'java'
        assert json.loads(invoke(kit,[java,'-cp','tools/lib/*','scripts/ReadCandidate.java',bp,d/'java-results.json']))==verdict
        result=json.loads(invoke(kit,[sys.executable,'sdk/python/verify_a02.py','--blueprint',bp,'--report',report,
                                          '--out',d,'--command',kit/'rsl.bat']))
        assert result['matched'] and result['status']==verdict
        records4=[read(d/(k+'-results.json')) for k in ('cli','java','sdk','mcp')]
        for op in ('design_query','source_locate','trace_read','trace_page'):
            assert all(item[op]==data[op] for item in records4),(label,op)
        assert records4[1]['verified']==data['verified']==log
        assert len({entry['pid'] for entry in records4[1:]})==3
        assert log['status']==verdict and log['observedEdges'].get('default/outB/firstRise',log['observedEdges'].get('default.outB.firstRise'))==delay
        source=data['source_locate']['sources']['delay']
        assert source['path']=='b.tail' and source['line']==27 and source['column']==23
        assert len(data['trace_read']['samples'])==26
        assert data['trace_page']['samples']==data['trace_read']['samples'][5:12]
        assert data['trace_page']['next']==12
        records.append({k:log[k] for k in ('candidateId','designId','profileId','runId','specId','planId','status','observedEdges')}
                       |dict(source=source['path'],samples=26,matched=['cli','java','sdk','mcp']))
        print(label,log['status'],log['candidateId'],flush=True)
    assert len({r['specId'] for r in records})==1
    sys.dont_write_bytecode=True
    sys.path.insert(0,str(kit/'sdk/python'))
    from rsl import Client
    projects=[]
    with Client([kit/'rsl.bat'],cwd=kit,mcp=True) as client:
        tools=client.tools()
        names={tool['name'] for tool in tools}
        assert {'design_impl_repair','design_route_repair','design_repair','sim_branch','sim_batch','job_pause','trace_read'}<=names
        assert len(names)==len(tools)
        if build in ('v1.2-stage8','v1.3','v1.4-preview.1','v1.5-preview.1'):
            assert {'installation_read','spec_freeze','space_resolve','history_restore','design_patch_preview',
                    'design_diagnose','design_repair_preview','farm_statistics','logistics_review','build_status','job_resume'}<=names
        if build in ('v1.3','v1.4-preview.1','v1.5-preview.1'):
            for name,view in [('job_result','summary'),('design_diagnose','explain'),('trace_read','evidence')]:
                props=next(t for t in tools if t['name']==name)['inputSchema']['properties']
                assert view in props['view']['enum'] and {'pageRef','offset','limit'}<=props.keys()
            run='preview/twin-fail.rsbp.files/report.json'
            finding=client.design_diagnose('.',run,view='explain',limit=1)['problems'][0]
            page=client.trace_read(run,project='.',view='evidence',evidence_ref=finding['evidenceRef'],start=10,end=10)
            assert any(row['gt']==10 and row['values']['outB']>0 for row in page['records'])
        if build == 'v1.5-preview.1':
            schema={t['name']:t['inputSchema'] for t in tools}
            assert set(schema['circuit_preview']['required']) == {'project','candidateId','specId'}
            assert 'circuit' in schema['job_result']['properties']['view']['enum']
            assert schema['project_export']['properties']['compact']['type']=='boolean'
        save(output/'tools.json',tools)
        for toml in sorted(kit.glob('examples/*/rsl.toml')):
            project=toml.parent
            row=client.project_inspect(project)
            target=output/'compiled'/project.name
            trial=client.design_compile(project=project,out=target,budget={'work':1_000_000_000})
            assert trial['status']=='STATIC_OK' and trial['profileId']==records[0]['profileId'], (project.name, trial.get('status'), trial.get('message'))
            assert (target/'candidate.rsbp').is_file()
            assert trial['cells']==client.design_query(target/'candidate.rsbp')['cells']
            projects.append({k:row[k] for k in ['name','entry','profileId','tests']}|
                            {k:trial[k] for k in ['cells','candidateId','designId','status']})
            print(row['name'],trial['cells'],flush=True)
    expected_projects = {'v1.2-stage1':11,'v1.2-stage2':13,'v1.2-stage8':14,'v1.3':15,'v1.4-prototype':15}
    if build in ('v1.4-preview.1','v1.5-preview.1'):
        examples = Path(__file__).resolve().parents[1]/'examples'
        assert {p.parent.name for p in examples.glob('*/rsl.toml')} == {
            p.parent.name for p in kit.glob('examples/*/rsl.toml')}
    else:
        assert len(projects) == expected_projects.get(build,10)
    assert inspect_kit(kit)==before
    save(output/'verification.json',dict(status='PASS',kit=before,projects=projects,samples=records,
        mcpTools=len(tools),unchanged=True))
    print('Verified',len(projects),'projects',len(tools),'MCP tools and both previews.')

if __name__=='__main__':review(Path(sys.argv[1]).resolve(),Path(sys.argv[2]).resolve())

