"""Read a closed construction-world copy with the stock Minecraft GameTest server."""
from pathlib import Path
import argparse,json,os,shutil,subprocess,time,zipfile,sys
sys.stdout.reconfigure(encoding='utf-8',errors='replace')
root=Path(__file__).resolve().parents[3]
parser=argparse.ArgumentParser()
parser.add_argument('construction',type=Path)
parser.add_argument('--out',type=Path)
args=parser.parse_args()
built=args.construction.resolve()
result=built/'result'
world=built/'world'
handoff=json.loads((result/'handoff.json').read_text(encoding='utf8'))
assert world.samefile(handoff['path'])
circuits=json.loads((result/'circuits.json').read_text(encoding='utf8'))
for name in ('adder','counter'):
 bp=circuits[name]
 plan=json.loads((world/'rsl/build'/bp['deploymentId']/'plan.json').read_text(encoding='utf8'))
 assert (plan['design']['candidateId'],plan['worldId'],plan['planRevision'])==(bp['candidateId'],bp['worldId'],bp['planRevision'])
 assert plan['design']['mounts']['main']['target']==bp['mount']
 assert bp['firstBatch']+bp['secondBatch']==len(bp['cells'])
cfgdir=Path(os.environ['RSL_ENGINE_HOME']).resolve()
cfg=json.loads((cfgdir/'engine.json').read_text(encoding='utf-8-sig'))
cp=os.pathsep.join(str(cfgdir/row['file']) for key in ('server','gameLibraries') for row in cfg[key])
jdk=Path(os.environ.get('JAVA_HOME',''))
if not (jdk/'release').is_file() or 'JAVA_VERSION="25' not in (jdk/'release').read_text():
 jdk=next(Path('C:/Program Files/Eclipse Adoptium').glob('jdk-25*'))
run=(args.out or built/('standalone-'+str(time.time_ns()))).resolve()
run.mkdir(parents=True)
print('standalone',run,flush=True)
shutil.copyfile(result/'circuits.json',run/'circuits.json')
(run/'tmp').mkdir()
os.environ.update(TEMP=str(run/'tmp'),TMP=str(run/'tmp'))
subprocess.run([jdk/'bin/javac.exe','--release','25','-proc:none','-encoding','UTF-8','-cp',cp,'-d','test',root/'scripts/vanilla/VanillaAcceptance.java'],cwd=run,check=True)
cmd=[str(jdk/'bin/java.exe'),'-Djava.awt.headless=true','-Dfile.encoding=UTF-8','-Xmx2200m','-XX:ActiveProcessorCount=4','-cp','test'+os.pathsep+cp,'VanillaAcceptance',str(world)]
(run/'command.json').write_text(json.dumps(cmd,indent=2,ensure_ascii=False),encoding='utf8')
with (run/'launch.log').open('wb') as log:
 p=subprocess.run(cmd,cwd=run,stdout=log,stderr=subprocess.STDOUT)
if p.returncode:print((run/'launch.log').read_text(encoding='utf8',errors='replace')[-3400:]);raise SystemExit(p.returncode)
summary=json.loads((run/'summary.json').read_text(encoding='utf8'))
assert summary['result']=='PASS' and summary['readSavedInstallation'] and summary['worldId']==circuits['adder']['worldId']
assert not any('rsl-fabric' in c or 'fabric-loader' in c for c in summary['classpath'])
copy=json.loads((run/'world-copy.json').read_text(encoding='utf8'))
assert not copy['mods'] and not copy['newMachineBlocks']
before=json.loads((result/'loaded-mods.json').read_text(encoding='utf8'))
assert 'rsl_probe' in before and 'fabricloader' in before
transfer={'source':str(world),'worldId':handoff.get('worldId',summary['worldId']),
          'before':before,'after':copy['mods'],'vanillaPacks':summary['packs'],
          'deployments':summary['deployments'],'levers':summary['leverPositions'],
          'verifiedRegions':copy['verifiedRegions'],'machineBlocksPlacedDuringCopy':copy['newMachineBlocks']}
# Package the exact closed terrain that the vanilla process compared byte-for-byte on input.
for name,carries_tool in [('RSL-construction',True),('Vanilla-circuits',False)]:
 with zipfile.ZipFile(run/(name+'.zip'),'w',compression=zipfile.ZIP_DEFLATED) as z:
  for source in sorted(world.rglob('*')):
   if not source.is_file():continue
   relative=source.relative_to(world)
   if relative.as_posix()=='session.lock' or not carries_tool and relative.parts[0] in ('rsl','datapacks'):continue
   z.write(source,name+'/'+relative.as_posix())
 with zipfile.ZipFile(run/(name+'.zip')) as z:
  assert z.testzip() is None and name+'/level.dat' in z.namelist()
  assert all(name+'/'+Path(f).as_posix() in z.namelist() for f in copy['verifiedRegions'])
  if not carries_tool:assert not any(p.startswith(name+'/rsl/') for p in z.namelist())
 transfer[name]=name+'.zip'
(run/'handoff.json').write_text(json.dumps(transfer,ensure_ascii=False,indent=2),encoding='utf8')
print('PASS',summary['machineCells'],summary['checks'],summary['clicks'],summary['restoredStates'])
