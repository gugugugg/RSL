"""Stop and resume the four public IR stages, including a deliberately unsatisfiable placement."""
import sys, shutil, os
from pathlib import Path
here=Path(__file__).resolve().parent
sys.path.insert(0,str(here.parents[1]/'phase2-v12'))
from verify_stage2 import save,read,run,copy_project
kit,x=map(lambda p:Path(p).resolve(),sys.argv[1:])
os.environ.update(RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'),RSL_JOBS=str(x/'state/jobs'))
p=copy_project(kit/'examples/quay',x/'blank',kit)
for f in (p/'src').glob('*.rsl'):f.unlink()
manifest=p/'rsl.toml'
manifest.write_text(manifest.read_text('utf8').split('[edit]')[0].replace('atelier.quay.Warehouse','overpass.pier.Overpass').replace('atelier.quay','overpass.pier'),'utf8')
s=p/'src/pier.rsl'
original=(here/'pier.rsl').read_text('utf8')
for variant,source in [('blocked',original),('clear',original.replace('box((8,0,-3),(8,0,-3))','box((8,0,-6),(8,0,-4))'))]:
    s.write_text(source,'utf8')
    cursor=['--project',p]
    for stage in ['structure','logic','layout','physical']:
        tag=f'{variant}-{stage}'
        dest=x/(tag+'.json')
        reject=(stage=='layout' and variant=='blocked')
        opts=['--blueprint',x/'pier.rsbp'] if stage=='physical' else []
        result=run(kit,x,tag,'ir',*cursor,'--stage',stage,'--out',dest,*opts,code=None)
        if reject:
            assert result['status']=='NO_SOLUTION' and 'mainPost' in result['message'] and 'spare' in result['message']
            assert '8,0,-3' in result['message'] and not dest.exists()
            break
        assert result['status']=='IR_OK' and read(dest)['stage']==stage
        cursor=['--from',dest]

steps=['structure','logic','layout','physical']
stages=[read(x/f'clear-{s}.json') for s in steps]
for i, data in enumerate(stages):
    assert data['designId']==stages[0]['designId']
    assert [row['irId'] for row in data.get('lineage',[])]==[prior['irId'] for prior in stages[:i]]
head=read(x/'blocked-structure.json')
logic=read(x/'blocked-logic.json')
assert logic['previous']['irId']==head['irId']
assert [c['path'] for c in head['instances']]==[c['path'] for c in logic['instances']]
physical=stages[-1]
mod=next(t for t in stages[0]['operations'] if t['kind']=='override')
net=next(t for t in stages[1]['networks'] if t.get('from')=='approach.relay')
gold,=[c for c in physical['cells'] if c['block']=='minecraft:gold_block']
buffer,=[c for c in physical['cells'] if c['block']=='minecraft:repeater' and c['owner'].startswith('connect[')]
assert gold['sources']['block']['line']==mod['source']['line']==8 and mod['path']==gold['owner']=='approach'
assert buffer['sources']['delay']['line']==net['source']['line']==26 and net['to']=='exit.entry'
assert any(n['path']=='approach' and n['definition']=='overpass.pier.MainSwitch' for n in stages[0]['instances'])
assert 'restore strength' in buffer['sources']['delay']['reason']
save(x/'verification.json',dict(status='PASS',conflict=read(x/'responses/blocked-layout.json')['message'],
    preserved=[{k:t[k] for k in ('stage','irId','designId')} for t in (head,logic)],
    candidateId=physical['candidateId'],profileId=physical['profileId'],designId=physical['designId'],
    lineage=physical['lineage'],irId=physical['irId'],cells=len(physical['cells']),override=mod,gold=gold,
    generated=buffer,net=net))
print('PASS',physical['candidateId'])
