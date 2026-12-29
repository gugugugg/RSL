"""Rebind a public 3-bit terminal, with an explicit constructor parameter locked by the test head."""
from pathlib import Path
import sys,os,shutil,json
kit,x=(Path(v).resolve() for v in sys.argv[1:3])
p=x/'transfer'
os.environ.update(RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),RSL_STATE_HOME=str(x/'state'),RSL_JOBS=str(x/'jobs'))
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client,RslError
def save(name,data):
    (x/(name+'.json')).write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n','utf8')
    return data
def read(name):
    return json.loads((x/(name+'.json')).read_text('utf8'))
if not p.exists():
    shutil.copytree(kit/'examples/relay',p,ignore=shutil.ignore_patterns('src','out','.rsl'))
    (p/'src').mkdir()
    f=p/'rsl.toml'
    f.write_text(f.read_text('utf8').replace('demo.relay.Relay','transfer.wharf.Hoist').replace('demo.relay','transfer.wharf')+'\n[edit]\nparameters = "offset"\n','utf8')
path=p/'src/wharf.rsl'
src=Path(__file__).with_name('wharf.rsl').read_text('utf8')
path.write_text(src,'utf8')
with Client([kit/'rsl.bat'],mcp=True,cwd=x) as c:
    if 'native' not in sys.argv:
        primary=save('fixed',c.design_compile(project=p,test='SignalTest'))
        ordinary=save('default',c.design_compile(project=p))
        assert primary['parameters']['grade']['value']=='4' and ordinary['parameters']['grade']['value']=='1'
        free=save('free',c.design_compile(project=p,spec_id=primary['specId'],parameters={'offset':-7}))
        assert primary['specId']==free['specId'] and primary['designId']!=free['designId']
        assert free['parameters']['grade']==primary['parameters']['grade']
        assert {v['pos']['x'] for v in primary['ports']}=={3}
        assert {v['pos']['x'] for v in free['ports']}=={-7}
        answers={}
        for key,body,params,required in [
            ('fixedArg',src,{'grade':2},'FIXED_PARAMETER'),
            ('noLed',src.replace('expose board.leds as panel',''),{},'MISSING_PORT'),
            ('swapped',src.replace('board.leds as panel','board.leds[2..=0 step -1] as panel'),{},'PORT_ORDER')]:
            path.write_text(body,'utf8')
            try:
                row=c.design_compile(project=p,spec_id=primary['specId'],parameters=params)
            except RslError as e:row=e.error
            save(key,row)
            print(key,row.get('code'),str(row.get('message'))[:160])
            assert required in str(row) and row['status']=='ERROR' and not row.get('runId')
            answers[key]=row['code']
        path.write_text(src,'utf8')
        save('controls',dict(status='PASS',specId=primary['specId'],initial=primary['candidateId'],new=free['candidateId'],
            oldPorts=primary['ports'],newPorts=free['ports'],fixed=primary['parameters'],moved=free['parameters'],refused=answers))
    else:
        import time
        data=read('controls')
        free=read('free')
        row=c.sim_run(free['blueprint'],project=p,spec_id=data['specId'],offline=True)
        if row.get('jobId') and not row.get('runId'):
            while not c.job_status(row['jobId'],project=p)['done']:time.sleep(1)
            row=c.job_result(row['jobId'],project=p)['result']
        save('run',row)
        assert row['status']=='PASS' and row['candidateId']==data['new'] and row['specId']==data['specId'],str(row)[:463]
        sample=json.loads(Path(row['report']).with_name('observations.json').read_text('utf8'))
        contact=sample['ports']['word[0]']
        assert contact['world']=={'x':18,'y':81,'z':16}
        output=next(c for c in sample['cells'] if c['block']=='minecraft:repeater')
        assert 'delay=4' in output['actualState']
        assert all(v['status']=='PASS' for v in row['checks']) and len(row['checks'])==2
        data.update(runId=row['runId'],checks=row['checks'],samples=sample['trials'][0]['samples'],contact=contact,grade=output)
        save('verification',data)
        print(row['status'],row['runId'])
