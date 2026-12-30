"""Compute paired statistics from whole session rows, including both edit attempts."""
import json,statistics,math,sys,collections
from pathlib import Path
def read(p):return json.loads(Path(p).read_bytes())
def rows(p):return [json.loads(x)for x in Path(p).read_text('utf8').splitlines()if x]
def nearest(a,p=.95):return sorted(a)[math.ceil(p*len(a))-1]
def sums(root,series):
 result={}
 for row in rows(root/(series+'.jsonl')):
  mode,key,pair,side=row['name'].split('-')
  assert mode==series and row['work']==key
  slot=result.setdefault(key,{}).setdefault(int(pair),{}).setdefault(side,[])
  assert row['round']==len(slot)+1
  slot.append(row)
 return result
def totals(key,data,series):
 ab=[];steps=[]
 for i,items in data[key].items():
  if len(items)!=2:continue
  n=2 if key=='edit'else 1
  if any(len(x)!=n for x in items.values()):continue
  order='AA' if series=='noise' else 'AB'if i%2 else 'BA'
  names=['1'+order[0],'2'+order[1]]
  assert sorted(items)==names
  if order=='BA':names.reverse()
  cost='editToFactsMs' if key=='edit' else 'submitToSealMs'
  a,b=[sum(x[cost]for x in items[name])for name in names]
  ab.append([round(a,4),round(b,4)])
  steps.append(dict(pair=i,order=order,oldMs=round(a,4),otherMs=round(b,4),differenceMs=round(a-b,4)))
 return ab,steps
def score(root,tag):
 plan=read(root/'plan.json');noise=sums(root,'noise');other=sums(root,tag)
 table={}
 for k,counts in plan['measure'].items():
  if k not in other:continue
  aa,nu=totals(k,noise,'noise');ab,bi=totals(k,other,tag)
  if not ab:continue
  assert len(aa)==counts[0]
  B=nearest([abs(l-r)for l,r in aa])
  D=statistics.median([l-r for l,r in ab])
  left,right=zip(*ab)
  sign='D>B'if k in ('edit','dense')else ('distribution'if k in ('green','tower')else 'D>=-B')
  status='INCOMPLETE'if len(ab)!=counts[1]else 'DISTRIBUTION'if sign=='distribution'else 'MET'if (D>B if sign=='D>B'else D>=-B)else 'NOT_MET'
  round4=lambda x:round(x,4)
  table[k]=dict(n=len(ab),measuredPairCount=counts[1],B=round4(B),D=round4(D),criterion=sign,numericResult=status,medianMs=list(map(round4,[statistics.median(left),statistics.median(right)])),maxMs=[max(left),max(right)],control=nu,pairs=bi)
 return table
if __name__=='__main__':
 root=Path(sys.argv[1]);tag=sys.argv[2]
 report=score(root,tag)
 print('work  n    B ms     D ms   median A / B     slowest A / B   numerical check')
 for key,data in report.items():
  print(key,data['n'],round(data['B']),round(data['D']),[round(n)for n in data['medianMs']],[round(n)for n in data['maxMs']],data['numericResult'])
 (root/(tag+'-stats.json')).write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n','utf8')
