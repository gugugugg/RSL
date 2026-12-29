"""Compile public RSL projects for signal, match, timing and coverage boundaries."""
from pathlib import Path
import argparse
import shutil
from run_timing import HERE, read, save, run


def sources():
    board=(HERE/'projects/negative/src/rack.rsl').read_text(encoding='utf-8')
    board=board[:board.index('testbench')]
    def test(body,source=board):
        return source+'testbench Arrival for PulseRack() in Court() {\n    timeline {\n        '+body.replace('\n','\n        ')+'\n    }\n}\n'
    source='drive dut.start = 7\nwait 12gt\nexpect dut.arrival.value'
    yield 'boolean-7',test(source),False
    yield 'strength-7',test(source,board.replace('input touch: Signal<Bool>','input touch: Signal<Power>')),True
    for name,target,legal in [('untyped','',False),('typed',': Result<Int,String>',True)]:
        yield 'ok-'+name,test('let value'+target+' = Ok(1)\nexpect match value { Ok(n) => n == 1, Err(gap) => false }'),legal
    prefix='enum Gate { Close, Open }\nenum Other { Shut, Opened }\n'
    for name,arms,legal in [('all','Gate.Close => true, Gate.Open => false',True),
                            ('missing','Gate.Close => true',False),
                            ('duplicate','Gate.Close => true, Gate.Open => false, Gate.Close => false',False),
                            ('unrelated','Gate.Close => true, Other.Opened => false',False)]:
        yield 'match-'+name,test('let value: Gate = Gate.Close\nexpect match value { '+arms+' }',board+prefix),legal
    for name,minimum in [('twice',2),('zero',0)]:
        yield 'coverage-'+name,test('wait 1gt\nif dut.start.value {\n    expect dut.arrival.value\n} else {\n    uncovered("relay", minimum = '+str(minimum)+')\n}'),minimum>0
    real=(HERE/'projects/tighter/src/rack.rsl').read_text(encoding='utf-8')
    yield 'omitted-edge',real.replace(', from = rising',''),False
    yield 'unknown-edge',real.replace('from = rising','from = sideways'),False
    tagged=(HERE/'checks/keyed.rsl').read_text(encoding='utf-8')
    yield 'pairing-missing',tagged.replace(', responseKey = reply',''),False
    yield 'pairing-bool',tagged.replace('requestKey = ticket','requestKey = start'),False
    yield 'pairing-unknown',tagged.replace('pairing = keyed','pairing = whichever'),False
    for mode in ('fifo','merge','broadcast'):
        yield 'pairing-'+mode,real.replace('to = rising)','to = rising, pairing = '+mode+')'),True
    register=(HERE/'checks/register.rsl').read_text(encoding='utf-8')
    yield 'register',register,True
    for label,field in [('duplicate','minHigh = 8gt\n            minHigh = 8gt'),('zero','minHigh = 0gt'),('fraction','minHigh = 1.5gt')]:
        yield 'window-'+label,register.replace('minHigh = 8gt',field,1),False


def prepare(kit,root,name,source):
    home=root/name
    project=home/'project'
    shutil.copytree(HERE/'projects/negative',project)
    shutil.copytree(kit/'examples/twin/profiles',project/'profiles')
    shutil.copyfile(kit/'examples/twin/rsl.lock',project/'rsl.lock')
    # Preserve the original line endings when comparing different playback rates.
    (project/'src/rack.rsl').write_bytes(source.encode('utf-8'))
    if 'machine Cascade' in source:
        manifest=project/'rsl.toml'
        manifest.write_text(manifest.read_text().replace('PulseRack','Cascade').split('[edit]')[0],encoding='utf-8')
    return home,project


def acquire(kit,root,case,source):
    home,project=prepare(kit,root,case,source)
    compiled=run(kit,home,'compile',['compile','--project',project,'--test','Arrival','--out',home/'built'])
    return home,project,compiled


def verify(kit,root,names):
    summary=[]
    for label,source,accepted in sources():
        if names and label not in names:continue
        home,project,data=acquire(kit,root,label,source)
        row=dict(case=label,expected=accepted,result=data.get('status'),code=data.get('code'),
                 source=data.get('diagnostics',[{}])[0].get('source') if data.get('diagnostics') else None)
        if accepted and data.get('specId'):
            if label.startswith('pairing-'):
                spec=read(Path(data['spec']))
                row['pairing']=[o['pairing'] for o in spec['dependencies']['obligations'] if o['operation']=='latency']
                assert row['pairing']==[label.removeprefix('pairing-').upper()]
            if label=='register':
                row['windows']={item['clock']:item['windowGt'] for item in data['obligations'] if item['operation']=='timing'}
                assert {k:w['minPeriod'] for k,w in row['windows'].items()}=={'send.beat':250,'take.beat':260}
            if label=='coverage-twice':
                spec=read(Path(data['spec']))
                row['frozen']=[a for a in spec['trials'][0]['actions'] if a['kind']=='uncovered']
                assert row['frozen'][0]['data']['minimum']==2
        row['ok']=bool(data.get('specId')) if accepted else bool(data.get('code') and row['source'])
        summary.append(row)
        save(root/'declarations.json',summary)
    assert summary and all(item['ok'] for item in summary), [item['case'] for item in summary if not item['ok']]


if __name__=='__main__':
    args=argparse.ArgumentParser(description=__doc__)
    args.add_argument('--kit',required=True,type=Path)
    args.add_argument('--out',required=True,type=Path)
    args.add_argument('--only',nargs='+')
    options=args.parse_args()
    verify(options.kit.resolve(),options.out.resolve(),options.only)
