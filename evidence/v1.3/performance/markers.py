"""Take second-resolution markers from each primary workload's original game log."""
from pathlib import Path
import json,re,sys
def inspect(row,base):
 d=(base/row['report']).parent
 src=d/'server.log'
 if row['label']=='A':
  header=src.read_text('utf8').splitlines()[0]
  engine=Path(header.split(' execute ')[-1]).name
  assert header.startswith(row['runId']+' execute ') and re.fullmatch('[a-fA-F0-9]+',engine)
  src=d.parent/'.engine'/engine/'launch.log'
 content=src.read_text('utf8',errors='replace').splitlines()
 points={}
 for key,string in [('loading','Loading Minecraft'),('starting','Starting test server'),('ready','Started game test server'),('complete','GAME TESTS COMPLETE'),('end','Game test server shutting down')]:
  stamps=[m.group(1) for line in content if string in line and (m:=re.search(r'^\[(\d\d:\d\d:\d\d)\]',line))]
  assert len(stamps)==1,(row['runId'],key,len(stamps))
  points[key]=stamps[0]
 def moment(key):
  h,m,s=map(int,points[key].split(':'));return h*3600+m*60+s
 def span(a,b):return (moment(b)-moment(a))%86400
 return dict(name=row['name'],round=row['round'],runId=row['runId'],localSeconds=points,loadingToReady=span('loading','ready'),gameTest=span('ready','complete'),saveToExit=span('complete','end'),loadingToShutdown=span('loading','end'))
base=Path(sys.argv[1])
out=[]
for series in ['noise','pair','confirm']:
 if series=='pair' and not (base/'pair.jsonl').exists():continue
 for l in (base/(series+'.jsonl')).read_text('utf8').splitlines():
  row=json.loads(l)
  if row['work']in ['edit','dense']:out.append(inspect(row,base))
(base/'game-log-points.json').write_text(json.dumps(out,indent=2)+'\n','utf8')
print(len(out),'game processes')