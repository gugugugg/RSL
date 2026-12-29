"""Run the seven Python excerpts in the distributed MCP guide in a separate kit."""
import contextlib, json, os, re, shutil, sys
from pathlib import Path
kit,out=[Path(n).resolve() for n in sys.argv[1:3]]
copy=out/'工具包 副本'
shutil.copytree(kit,copy,ignore=shutil.ignore_patterns('out','.rsl','__pycache__'))
os.chdir(copy)
os.environ.update(RSL_HOME=str(copy),RSL_LIBRARY=str(copy/'library'),RSL_STATE_HOME=str(out/'state'),RSL_JOBS=str(out/'state/jobs'))
sys.path.insert(0,str(copy/'sdk/python'))
text=Path('docs/mcp.md').read_text('utf8')
blocks=re.findall(r'```python\n([\s\S]+?)\n```',text)
assert len(blocks)==7
context={'__name__':'__main__'}
def write(k,data):
    (out/(k+'.json')).write_text(json.dumps(data,ensure_ascii=False,indent=2,default=os.fspath),'utf8')
def summary(record):
    return {k:record[k] for k in ('status','runId','specId','candidateId','observedEdges','advancedGt','stage') if k in record}
original=Path('examples/twin/src/twin.rsl').read_bytes()
pids=[]
for index,program in enumerate(blocks):
    with (out/f'output-{index}.txt').open('w',encoding='utf8') as log,contextlib.redirect_stdout(log):
        exec(compile(program,f'docs/mcp.md block {index+1}','exec'),context)
    pids.append(context['c'].pid)
    print(index+1,pids[-1],flush=True)
    for key in ('cards','checked','built','old','diagnosis','draft','fixed','again','plan','patched','verified'):
        if key in context and not (out/(key+'.json')).exists():write(key,context[key])
assert original==Path('examples/twin/src/twin.rsl').read_bytes()
code=context['built']
spec=code['specId']
runs=[context['old'],*context['fixed']['attempts'],context['again'],context['verified']]
assert len({q['runId'] for q in runs})==len(runs)==5
assert {q['specId'] for q in runs}=={spec}
assert [q['status']for q in runs]==['FAIL','FAIL','PASS','PASS','PASS']
assert code['candidateId']==runs[0]['candidateId']==runs[1]['candidateId']!=runs[2]['candidateId']
assert runs[2]['candidateId']==runs[3]['candidateId']
assert context['draft']['physicalChanges']==context['fixed']['physicalChanges']==context['plan']['physicalChanges']
assert len(context['draft']['physicalChanges'])==1
assert context['draft']['physicalChanges'][0]['sourcePath']=='b.tail'
assert context['cards']['results']
with context['Client'](mcp=True) as c:
    saved=c.job_result(code['rootJobId'],project=context['p'])
    assert saved['result']['runId']==runs[-1]['runId']
    verdict=c.design_diagnose(context['p'],runs[0]['runId'])
    assert verdict['status']=='FAIL' and verdict['diagnostics'][0]['source']['path']=='b.tail'
    pids.append(c.pid)
write('verification',dict(status='PASS',blocks=len(blocks),connections=len(pids),
   processes=pids,found=len(context['cards']['results']),rootJobId=code['rootJobId'],reopenedRunId=saved['result']['runId'],
   runs=[summary(v) for v in runs],physicalChanges=context['fixed']['physicalChanges'],
   sourcePreserved=True,budget=saved['budget']))
print('PASS',spec,flush=True)
