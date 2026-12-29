"""Rejudge the two external projects using only the exported observations and the release MCP server."""
from pathlib import Path
from collections import Counter
import argparse,json,os,sys,zipfile

root=Path(__file__).resolve().parent
args=argparse.ArgumentParser()
args.add_argument("kit",type=Path)
args.add_argument("work",type=Path)
opts=args.parse_args()
kit=opts.kit.resolve()
work=opts.work.resolve()
work.mkdir(parents=True)
os.environ.update(RSL_STATE_HOME=str(work/'state'),RSL_JOBS=str(work/'jobs'),RSL_LIBRARY=str(kit/'library'),RSL_HOME=str(kit))
sys.path.insert(0,str(kit/'sdk/python'))
from rsl import Client

def read(path):
    return json.loads(path.read_text('utf-8-sig'))

release=read(kit/'manifest.json')
project_profile=kit/'examples/bank/profiles/lab-fabric.json'
report={'build':release['build'],'minecraft':release['minecraft'],'mode':'MCP sim_run with existing report','runs':{}}
with Client([kit/('rsl.bat' if os.name=='nt' else 'rsl')],cwd=work,mcp=True) as client:
    for project,bundle,count in [('quay','final/quay-observations.zip',5),('salt','supplement/mcp/records.zip',14)]:
        with zipfile.ZipFile(root/bundle) as archive:
            names=[p for p in archive.namelist() if p.endswith('/candidate.rsbp')]
            assert len(names)==count
            for name in names:
                src=name.rsplit('/',1)[0]
                rid=src.split('/')[-1]
                target=work/rid
                target.mkdir()
                for file in ['report.json','candidate.rsbp','scenario.json','observations.json','history.rsev','installation.json','acceptance.json']:
                    (target/file).write_bytes(archive.read(src+'/'+file))
                (target/'profile.json').write_bytes(project_profile.read_bytes())
                source=read(target/'report.json')
                judged=client.sim_run(target/'candidate.rsbp',report=target/'report.json')
                assert rid not in report['runs'] and rid==source['runId']==judged['runId']
                for key in ['candidateId','specId','status','checks','observedEdges']:
                    assert source.get(key)==judged.get(key),(project,rid,key,source.get('status'),judged.get('status'),judged.get('code'))
                report['runs'][rid]=dict(project=project,status=judged['status'],candidateId=judged['candidateId'],
                    specId=judged['specId'],checks=len(judged.get('checks',[])),edges=judged.get('observedEdges',{}))
                print(project,rid,judged['status'],flush=True)
report['counts']=dict(Counter(v['status']for v in report['runs'].values()))
report['status']='PASS'
(work/'verification.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n','utf8')
