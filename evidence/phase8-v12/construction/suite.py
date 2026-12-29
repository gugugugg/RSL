"""Run the construction review serially in one engine lane. Every server gets a separate working directory."""
from pathlib import Path
import argparse,json,os,subprocess,sys,time

HERE=Path(__file__).resolve().parent
CASES=['modded','choices','connections','interrupt','reconnect','restore','yard','spill','spill-live','freight',
       'freight-view','portal','portal-view','circuits','vanilla']

def get(path):
    return json.loads(path.read_text(encoding='utf-8-sig'))

def save(path,data):
    path.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--kit',type=Path,required=True)
    parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--only',nargs='+',choices=CASES)
    parser.add_argument('--reuse',type=Path,help='Reuse completed input saves from a previous directory for selected steps')
    parser.add_argument('--reopen',type=Path,help='S31 trial candidate .rsbp, mounted in the Nether as part of the yard review')
    parser.add_argument('--grid',type=Path,help='S25 and D05 trial candidate .rsbp for the four-part yard review')
    parser.add_argument('--freight',type=Path,help='P19 and S05 trial candidate .rsbp for the freight review')
    parser.add_argument('--overlay',type=Path,help='Development-only mod directory, ignored by deployment-view and vanilla checks')
    args=parser.parse_args()
    kit=args.kit.resolve()
    work=args.out.resolve()
    work.mkdir(parents=True)
    reuse=args.reuse.resolve() if args.reuse else None
    print('RSL',kit,'outputs',work,flush=True)
    log={'kit':str(kit),'results':{}}
    def source(name):
        return reuse/name if reuse and not (work/name).exists() else work/name
    def check(name,directory):
        if name=='choices':
            record=get(directory/'choices.json')
            assert record['physicalUnchanged'] and 'measured' in record
            return {'runId':record['measured']['runId'],'candidates':[r['candidateId'] for r in record['routes']]}
        if name=='vanilla':
            s=get(directory/'summary.json')
            assert s['result']=='PASS' and s['readSavedInstallation']
            assert get(directory/'handoff.json')['after']==[]
            return {key:s[key] for key in ('machineCells','checks','clicks','restoredStates')}
        if name=='modded':
            records=get(directory/'modded.json')
            assert records['original']['profileId']==records['copy']['profileId']!=records['changed']['profileId']
            assert records['changed']['existing']['status']=='RECOMPILE_REQUIRED'
            return {k:r['profileId'] for k,r in records.items()}
        if name.endswith('-view'):
            result=get(directory/'retest.json')
            assert result['status']=='PASS'
            return {key:result[key] for key in ('runId','specId','candidateId')}
        result=directory/'result'
        answer=get(result/'execution.json')
        if name=='connections':
            report=get(result/'connections.json')
            assert report['status']=='PASS' and report['connections']==3 and (result/'tuning.json').is_file()
        if name in ('interrupt','reconnect','restore'):
            rec=get(result/'recovery.json')
            assert len(rec['cases'])==5
            if name=='restore':
                assert len({get(source(i)/'result/recovery.json')['pid'] for i in ('interrupt','reconnect','restore')})==3
                assert all(r['afterRevision']==0 for r in rec['cases'])
        if name=='yard':
            audit=get(result/'site-audit.json')
            site=get(result/'worksite.json')
            assert audit['keepSignal']['diamonds']==64 and audit['keepSignal']['power']==1
            assert site['delivery']['startup']['status']=='OBSERVED_FAILURE'
            assert site['delivery']['function']['status']=='OBSERVED_MATCH'
        if name=='spill':
            actual=get(result/'worksite.json')
            assert actual['safeObserved']['status']==actual['crossedObserved']['status']=='VERIFIED'
            assert actual['leakObserved']['reason']=='FLUID_LEAK'
            assert actual['prematureObserved']['reason']=='EARLY_EXTENSION'
        if name=='spill-live':
            actual=get(result/'worksite.json')
            assert actual['crossed']['away']['status']=='PART_COMPLETE'
            assert actual['crossed']['home']['status']=='COMPLETE'
            assert actual['sourceRecovered']['status']=='UNDONE'
        if name=='portal':
            assert get(result/'arrival.json')['transfer']=='VERIFIED'
        if name=='freight':
            actual=get(result/'worksite.json')
            assert actual['completed']['status']=='COMPLETE'
            assert actual['team']['scopeComplete']['status']=='PART_COMPLETE'
            assert actual['team']['whole']['status']=='COMPLETE'
            mixed=actual['team']['survival']
            assert mixed['inventoryEmpty'] and mixed['supplyEmpty'] and mixed['temporaryRemoved']
            assert mixed['initial']+sum(mixed['fromInventory'])+mixed['fromSupply']==mixed['final']==16
        return answer

    for case in args.only or CASES:
        dest=work/case
        required={'reconnect':['interrupt'],'restore':['reconnect'],'spill':['yard'],'spill-live':['yard','spill'],
                  'portal-view':['portal'],'freight-view':['freight'],'vanilla':['circuits']}.get(case,[])
        blocked=[k for k in required if k in log['results'] and log['results'][k]['state']!='PASS']
        if blocked:
            log['results'][case]={'state':'BLOCKED','missing':blocked}
            save(work/'suite.json',log)
            continue
        if case=='choices':
            call=[HERE/'choices.py','--kit',kit,'--out',dest]
        elif case=='modded':
            call=[HERE/'modded.py','--kit',kit,'--out',dest]
            if args.overlay:
                call+=['--overlay',args.overlay.resolve()]
        elif case=='vanilla':
            call=[HERE/'vanilla.py',source('circuits'),'--out',dest]
        elif case.endswith('-view'):
            original=case.removesuffix('-view')
            call=[HERE/'deployment.py',original,'--kit',kit,'--source',source(original),'--out',dest]
        else:
            call=[HERE/'run.py',case,'--kit',kit,'--out',dest]
            if args.overlay:
                call+=['--overlay',args.overlay.resolve()]
            if case=='yard' and args.reopen:
                call+=['--blueprint',args.reopen.resolve()]
            if case=='yard' and args.grid:
                call+=['--grid',args.grid.resolve()]
            if case=='freight' and args.freight:
                call+=['--blueprint',args.freight.resolve()]
            if case=='yard' and (source('choices')/'choices.json').is_file():
                call+=['--choices',source('choices')]
            if case in ('reconnect','restore'):
                prior='interrupt' if case=='reconnect' else 'reconnect'
                call+=['--load',source(prior)/'world']
            if case in ('spill','spill-live'):
                call+=['--load',source('yard')/'world']
                if case=='spill':call+=['--rehearsal']
                else:call+=['--receipts',source('spill')/'config/rsl/rehearsals']
        row=log['results'][case]={'command':list(map(str,call))}
        start=time.monotonic()
        try:
            subprocess.run([sys.executable,'-B','-u',*map(str,call)],cwd=work,check=True)
            row['evidence']=check(case,dest)
            row['state']='PASS'
        except Exception as error:
            row.update(state='ERROR',detail=str(error))
        row['seconds']=round(time.monotonic()-start,2)
        save(work/'suite.json',log)
        print(case,row['state'],row['seconds'],row.get('detail',''),flush=True)
    if any(row['state']!='PASS' for row in log['results'].values()):return 1
    return 0

if __name__=='__main__':
    sys.stdout.reconfigure(encoding='utf8',errors='replace')
    sys.exit(main())
