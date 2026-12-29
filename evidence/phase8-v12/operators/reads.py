"""Query a fresh, lengthened single route through the shipped Python SDK and MCP bridge."""
from pathlib import Path
import argparse, os, json, sys, shutil, time
p=argparse.ArgumentParser()
p.add_argument('kit',type=Path)
p.add_argument('out',type=Path)
p.add_argument('--run',action='store_true')
p.add_argument('--compare',action='store_true')
a=p.parse_args()
kit,x=a.kit.resolve(),a.out.resolve()
project=x/'channel'
sys.path.insert(0,str(kit/'sdk/python'))
os.environ.update(RSL_HOME=str(kit),RSL_STATE_HOME=str(x/'state'),RSL_LIBRARY=str(kit/'library'))
from rsl import Client
def save(label,value):
    (x/(label+'.json')).write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n','utf8')
    return value
def read(label):
    return json.loads((x/(label+'.json')).read_text('utf8'))
if a.run or not a.compare:
    shutil.copytree(kit/'examples/cascade',project,ignore=shutil.ignore_patterns('.rsl','out'))
    source=project/'src/cascade.rsl'
    old='(6, 0, 0) flexible within box((4, 0, 0), (12, 0, 0))'
    body=source.read_text('utf8')
    assert body.count(old)==1
    source.write_text(body.replace(old,'(9, 0, 0) fixed'),'utf8')
    with Client([kit/'rsl.bat'],cwd=x,mcp=True) as api:
        comp=save('compiled',api.design_compile(project=project,test='CascadeTiming'))
        assert comp['status']=='STATIC_OK',str(comp)[:317]
        bp=comp['blueprint']
        who=save('machine',api.design_query(bp,project=project))
        print(list(comp),who['networkNames'])
        result=save('response',api.sim_run(bp,project=project,spec=comp['spec'],offline=True))
        if result.get('jobId') and not result.get('runId'):
            while not api.job_status(result['jobId'],project=project)['done']:time.sleep(1)
            result=api.job_result(result['jobId'],project=project)['result']
        save('run',result)
        assert result['status']=='PASS',str(result)[:355]
        print(result['runId'],result['status'])

def compare(api):
    comp,run=read('compiled'),read('run')
    kw=dict(blueprint=comp['blueprint'],project=project,report=run['report'])
    window=dict(start=3,end=17)
    region=dict(minimum=[5,1,0],maximum=[10,1,0])
    machine=api.design_query(**kw)
    assert machine['candidateId']==run['candidateId']==comp['candidateId']
    assert machine['cells']==26 and {v['name'] for v in machine['interfaces']}=={'src','dst'}
    first=api.design_query(**kw,instance='left')
    assert first['cells']==8 and [v['name'] for v in first['interfaces']]==['src']
    name,=[n for n in machine['networkNames'] if n.startswith('connect[')]
    net=dict(network=name)
    line=api.design_query(**kw,**net)
    assert sorted(n['name'] for n in line['contacts'])==['left.dst','right.src']
    assert len(line['items'])==12 and not line['interfaces']
    segment=api.design_query(**kw,**region,**net)
    assert sorted(c['pos']['x'] for c in segment['items'])==[5,6,7,8,9]
    assert [c['name'] for c in segment['contacts']]==['right.src']
    at=[6,1,0]
    one=api.design_query(**kw,pos=at)
    assert one['cells']==1 and one['items'][0]['owner']==name
    pages={}
    def parts(label,call,fields,step,**args):
        whole=call(**kw,**args)
        items={field:[] for field in fields}
        offsets=[]
        offset=0
        while True:
            row=call(**kw,**args,offset=offset,limit=step)
            offsets.append(offset)
            assert row['offset']==offset and row['total']==whole['total']
            assert row['runId']==run['runId'] and row['specId']==run['specId']
            for f in fields:items[f].extend(row[f])
            if 'next' not in row:break
            assert row['next']==offset+step and row['next']<row['total']
            offset=row['next']
        for f in fields:assert whole[f]==items[f],(label,f,len(whole[f]),len(items[f]))
        pages[label]=dict(total=whole['total'],offsets=offsets,events=[r['seq'] for r in items.get('events',[])])
        return whole
    parts('cross',api.design_query,['items'],2,**region,**net)
    all_data=parts('both',api.trace_read,['samples','events'],3,**window)
    trace=parts('segment',api.trace_read,['samples','events'],7,**window,**region,**net)
    events=parts('events',api.trace_read,['events'],2,view='events',**window,**region,**net)
    assert len(all_data['samples'])==30
    power=[r for r in all_data['events'] if r.get('machinePos',{}).get('x') in range(5,10)]
    assert trace['events']==power and [r['machinePos']['x'] for r in power]==[5,6,7,8,9]
    assert pages['segment']['events']==pages['events']['events']
    single=api.trace_read(**kw,pos=at,**window)
    change,=single['events']
    assert change==power[1]
    location=api.source_locate(**kw,**net,pos=at,event=change['seq'])
    assert location['source']['file']=='src/cascade.rsl'
    assert location['upstreamStatus']=='OBSERVED' and location['upstreamSource']['path']=='left.tail'
    assert location['event']['gt']==8 and location['event']['before']==0 and location['event']['after']==12
    upstream=[r.get('machinePos',{}).get('x') for r in location['upstreamPath']]
    assert upstream[:5]==[6,5,4,3,2]
    switch=parts('source',api.source_locate,['events'],1,pos=[10,1,0],**window)
    dispatched,changed=switch['events']
    assert [r['kind'] for r in switch['events']]==['dispatch','repeater']
    assert changed['gt']==dispatched['gt']==12 and changed['after']==15
    return dict(status='PASS',runId=run['runId'],candidateId=run['candidateId'],specId=run['specId'],
                window=window,network=name,cells=machine['cells'],endpoints=[n['name'] for n in line['contacts']],
                intersection=[r['machinePos'] for r in power],pages=pages,point=location['machinePos'],
                event=location['event'],source=location['source'],upstream=location['upstreamSource'],
                path=upstream,receiverEvents=switch['events'])
if a.compare or not a.run:
    data=[]
    for mcp in (False,True):
        with Client([kit/'rsl.bat'],cwd=x,mcp=mcp) as api:
            data.append(save('mcp' if mcp else 'sdk',compare(api)))
    assert data[0]==data[1]
    save('verification',dict(data[0],interfaces=['sdk','mcp']))
    print('PASS',data[0]['network'],data[0]['pages'])
