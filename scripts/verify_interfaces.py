"""Compare the four transports and the raw reference, including in-tick order."""
import csv
import json
import pathlib
import subprocess
import sys

root = pathlib.Path(__file__).resolve().parents[1]
evidence = root/'evidence'
tools = evidence/'07/interfaces'
def write(file, data):
    file.parent.mkdir(exist_ok=True, parents=True)
    file.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
def read(file):
    return json.loads(file.read_text(encoding='utf-8-sig'))
def cli(*args, expected=0, human=False):
    result = subprocess.run([str(root/'rsl.bat'),*args,*([] if human else ['--json'])],cwd=root,capture_output=True)
    assert result.returncode==expected, (args,result.returncode,result.stdout[:240],result.stderr[:240])
    text = result.stdout.decode('utf-8')
    return text if human else json.loads(text)
def tsv(path):
    return list(csv.DictReader(path.read_text(encoding='utf8').splitlines(),delimiter='\t'))
def compare_reference():
    ref=evidence/'01/reference'
    trial=read(evidence/'02/twin/observations.json')['trials'][0]
    items=tsv(ref/'events.rsev')
    assert len(items)==len(trial['events'])==16
    for event,row in zip(trial['events'],items):
        assert all(str(event[k])==row[k] for k in ('seq','gt','phase','kind')), (event,row)
        assert all(event['world'][k]==int(row[k]) for k in 'xyz')
        if row['kind']=='dispatch': assert event['block']=='minecraft:'+row['old']
        else:
            level={'false':0,'true':15,'0':0,'15':15}
            assert event['before']==level[row['old']] and event['after']==level[row['new']], (event,row)
    states=tsv(ref/'states.tsv')
    recorded=[x for x in trial['samples'] if x['gt']>=0]
    assert len(states)==len(recorded)==26
    for sample,row in zip(recorded,states):
        assert row['phase']==sample['phase'] and int(row['gt'])==sample['gt']
        assert all(sample['values'][port]==int(row[port]) for port in ('inA','inB','outA','outB'))
        for letter in ('A','B'):
            assert sample['drivers']['in'+letter]==15*int(row['drive'+letter])
    return dict(events=len(items),boundaries=len(states),inputs=2,outputs=2,firstDifference=None)
def interfaces(name, build):
    base=pathlib.Path('evidence/02')/name
    bp=base/'candidate.rsbp'
    rep=base/'report.json'
    if build:
        dest=tools/'java'/name/'java-results.json'
        subprocess.run(['java','-cp',str(root/'rsl-tools/build/install/rsl/lib/*'),str(root/'scripts/ReadCandidate.java'),
                        str(base),str(dest)],cwd=root,check=True)
        args=['test','--blueprint',str(bp),'--spec',str(base/'scenario.json'),'--report',str(rep)]
        expected=0 if name=='repair' else 1
        cdata=dict(transport='cli',
                   design_query=cli('query',str(bp),'--report',str(rep),'--port','outB',expected=expected),
                   trace_read=cli('trace',str(rep),'--port','outB','--from','0gt','--to','12gt'),
                   source_locate=cli('locate',str(bp),'--instance','b.path.bed','--pos','2,1,0'),
                   verified=cli(*args,expected=expected))
        write(tools/'cli'/name/'cli-results.json', cdata)
        (tools/'cli'/name/'output.txt').write_text(cli(*args,expected=expected,human=True),encoding='utf8')
    records=[read(tools/k/name/(k+'-results.json')) for k in ['java','cli','sdk','mcp']]
    for op in ('design_query','trace_read','source_locate'):
        assert all(v[op]==records[0][op] for v in records), (name,op)
    report=read(root/rep)
    assert records[0]['verified']==records[1]['verified']==report
    query=records[0]['design_query']
    edges=query['observedEdges']
    assert query['ports']['outA']=='PASS' and query['status']==('PASS' if name=='repair' else 'FAIL')
    assert edges.get('default/outA/firstRise',edges.get('default.outA.firstRise'))==8
    assert edges.get('default/outB/firstRise',edges.get('default.outB.firstRise'))==(8 if name=='repair' else 10)
    if name!='repair':
        fail=query['diagnostics'][0]
        assert [fail[k] for k in ['firstViolationGt','observedGt','evaluatedGt']]==[8,10,12]
        assert fail['probeWorld']==dict(x=3,y=81,z=2) and fail['upstreamWorld']==dict(x=2,y=81,z=2)
    source=records[0]['source_locate']['sources']['delay']
    assert source['path']=='b.tail' and (source['line'],source['column'])==(27,23)
    return {k:query[k] for k in ['candidateId','specId','designId','runId','status','observedEdges']} | dict(source=source)
def main():
    build='--read' not in sys.argv
    data={n:interfaces(n,build) for n in ['twin','tamper','repair']}
    assert len({x['specId'] for x in data.values()})==1
    assert len({x['candidateId'] for x in data.values()})==3
    if build:
        def diff(name):return cli('diff','evidence/02/twin/candidate.rsbp',f'evidence/02/{name}/candidate.rsbp')['changes']
        changes={'tamper':diff('tamper'),'repair':diff('repair')}
        write(evidence/'02/changes.json',changes)
    changes=read(evidence/'02/changes.json')
    assert not changes['tamper'] and len(changes['repair'])==1
    d=changes['repair'][0]
    assert d['property']=='delay' and d['before']=='3' and d['after']=='2' and d['sourcePath']=='b.tail'
    ui=read(evidence/'02/ui/projection.json')
    assert ui['candidateId']==data['twin']['candidateId'] and ui['revisedCandidateId']==data['repair']['candidateId']
    result=dict(status='PASS',interfaces=['java','cli','sdk','mcp'],cases=data,
                reference=compare_reference(),changes=changes,ui=ui['world'])
    if build:write(tools/'comparison.json',result)
    else:assert result==read(tools/'comparison.json')
    print('Four transports, three candidates, one frozen spec, independent native reference and UI all matched.')
if __name__=='__main__':
    main()
