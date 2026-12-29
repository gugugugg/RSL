"""Exercise patch isolation on arrays and call sites across modules; exercise frozen physical inputs."""
import json,os,sys,shutil,subprocess,argparse
from pathlib import Path
here=Path(__file__).resolve().parent
ap=argparse.ArgumentParser()
ap.add_argument('kit',type=Path)
ap.add_argument('out',type=Path)
opts=ap.parse_args()
kit=opts.kit.resolve()
x=opts.out.resolve()
x.mkdir(parents=True)
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client,RslError
os.environ.update(RSL_LIBRARY=str(kit/'library'),RSL_HOME=str(kit))
def save(name,data):
    (x/(name+'.json')).write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
def project(name,scope):
    p=x/name
    shutil.copytree(kit/'examples/twin',p,ignore=shutil.ignore_patterns('out','.rsl'))
    f=p/'rsl.toml'
    f.write_text(f.read_text('utf8').replace('b.tail',scope),'utf8')
    return p
def change(label,endpoint,op,expected=None,**args):
    try:r=endpoint.call(op,**args)
    except RslError as e:r=e.error
    save(label,r)
    print(label,r.get('status'),r.get('code',''),flush=True)
    if expected:assert r.get('status')==expected or r.get('code')==expected,str(r)[:480]
    return r
tool=[str(kit/'rsl.bat')]
with Client(tool,cwd=x,mcp=True,journal=x/'mcp.jsonl') as machine,Client(tool,cwd=x) as direct:
    tools={a['name']:a for a in machine.tools()}
    # An external caller is allowed to select either a stable ID or a local path.
    schema=tools['design_patch_preview']['inputSchema']
    assert 'candidateId' in schema['properties'] and 'blueprint' not in schema['required'] and schema['allOf']
    p=project('single','rows[7].tail')
    f=p/'src/twin.rsl'
    text=(here/'array.rsl').read_text('utf8')
    f.write_text(text,'utf8')
    r=change('base',machine,'design_compile','STATIC_OK',project=p)
    req=dict(project=p,candidateId=r['candidateId'],baseRevision=r['revision'],changes=[dict(path='rows[7].tail',value='3rt')],actor='field-team')
    original=Path(r['blueprint']).read_bytes()
    pre=change('single-preview',machine,'design_patch_preview','PREVIEW',**req)
    assert len(pre['physicalChanges'])==1 and pre['physicalChanges'][0]['pos']==dict(x=2,y=1,z=14)
    assert all(x['path'].startswith('rows[7].') for x in pre['instanceChanges'])
    apply={**req,'rootJobId':pre['rootJobId'],'proposalId':pre['proposalId']}
    change('sibling',direct,'design_patch','OUT_OF_SCOPE',**{**apply,'changes':[dict(path='rows[8].tail',value='3rt')]})
    change('other-actor',machine,'design_patch','OUT_OF_SCOPE',**{**apply,'actor':'supplier'})
    change('other-root',direct,'design_patch','PROPOSAL_MISMATCH',**{k:v for k,v in apply.items() if k!='rootJobId'})
    change('changed-value',direct,'design_patch','PROPOSAL_MISMATCH',**{**apply,'changes':[dict(path='rows[7].tail',value='4rt')]})
    child=change('single-apply',direct,'design_patch','STATIC_OK',**apply)
    assert child['proposalId']==pre['proposalId'] and child['physicalChanges']==pre['physicalChanges']
    assert child['candidateId']!=r['candidateId'] and child['parentCandidateId']==r['candidateId']
    assert Path(r['blueprint']).read_bytes()==original and f.read_text('utf8')==text
    for key,delay in [('base',2),('child',3)]:
        a=change('installation-'+key,machine,'installation_read','PROJECTION_ONLY',project=p,candidateId=(r if key=='base' else child)['candidateId'])
        cells=next(iter(a['projections'].values()))['cells']
        for index in range(12):
            c=next(c for c in cells if c['pos']==dict(x=2,y=1,z=index*2))
            assert int(c['state']['delay'])==(delay if index==7 else 2)
    commission=change('limited',machine,'design_patch_preview','OUT_OF_SCOPE',
                      **req,authorization={'actor':'field-team','paths':[]})
    change('retained-grant',direct,'design_patch_preview','OUT_OF_SCOPE',
           **req,rootJobId=commission['rootJobId'])
    f.write_text(text.replace('0..<12','0..<11'),'utf8')
    stale=change('moved-index',direct,'design_patch','STALE_REVISION',**apply)
    assert 'src/twin.rsl' in stale['changedFiles']
    f.write_text(text,'utf8')
    for name in ('siblings','other-entry'):
        p=project(name,'first.rows[7].tail')
        src=p/'src/twin.rsl'
        src.write_text(text.replace('machine TwinDelay','pub component Lanes')+
            '\nmachine TwinDelay {\n    place Lanes() as first at (0, 0, 0)\n'+
            ('    place Lanes() as second at (18, 0, 0)\n' if name=='siblings' else '')+'}\n','utf8')
        if name=='other-entry':
            (p/'src/elsewhere.rsl').write_text('module demo.twin.remote\nimport demo.twin as exterior\n\nmachine Other {\n    place exterior.Lanes() as bank at (-5, 0, -2)\n}\n','utf8')
        start=change(name+'-base',direct,'design_compile','STATIC_OK',project=p)
        selection=dict(project=p,candidateId=start['candidateId'],baseRevision=start['revision'],
                       changes=[dict(path='first.rows[7].tail',value='3rt')])
        only=change(name+'-preview',machine,'design_patch_preview','PROPOSAL_ONLY',**selection)
        assert only['applicable'] is False and only['unapproved']
        if name=='other-entry':assert 'demo.twin.remote.Other' in only['affectedEntries']
        denied=change(name+'-apply',direct,'design_patch','OUT_OF_SCOPE',rootJobId=only['rootJobId'],**selection)
        assert 'blueprint' not in denied and len(list((p/'out/candidates').glob('*/candidate.rsbp')))==1
    p=project('installation','b.tail')
    start=change('frozen-base',machine,'design_compile','STATIC_OK',project=p,test='Timing')
    args=dict(project=p,candidateId=start['candidateId'],specId=start['specId'])
    selection=change('frozen-before',machine,'installation_read','BOUND',**args)
    f=p/'src/twin.rsl'
    f.write_text(f.read_text('utf8').replace('return 8gt','return 14gt').replace('mc.stone','mc.glass').replace('3rt','4rt'),'utf8')
    current=change('frozen-after',direct,'installation_read','BOUND',**args)
    assert selection==current and not current.get('jobId')
    installed=current['runs'][0]
    view=current['projections'][start['candidateId']]
    assert len(installed['fixtures'])==2 and len(view['cells'])==16 and 'fixtures' not in view
    assert not any(cell['block']=='minecraft:glass' for cell in view['cells'])
    assert all(cell['block']!='minecraft:redstone_block' for cell in view['cells'])
    assert installed['ports'] and installed['parts'] and installed['trials'][0]['actions']
    assert not (p/'out/runs').is_dir() or not list((p/'out/runs').glob('*/report.json'))
    save('verified',dict(status='PASS',root=pre['rootJobId'],index=7,lanes=12,changes=pre['physicalChanges'],
            candidateId=start['candidateId'],specId=start['specId'],fixtures=2,projection=len(view['cells'])))
