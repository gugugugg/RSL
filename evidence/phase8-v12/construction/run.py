"""Run inside the shared local lane. Every invocation has its own Fabric working directory."""
import argparse, json, os, pathlib, shutil, subprocess, sys, time
from pathlib import Path
sys.stdout.reconfigure(encoding='utf-8',errors='replace')
root=Path(__file__).resolve().parents[3]
work=root/'.lab/phase8-v12/construction'
parser=argparse.ArgumentParser()
parser.add_argument('case')
parser.add_argument('--kit',type=Path,required=True,help='Unpacked RSL release')
parser.add_argument('--overlay',type=Path,help='Local development mod directory')
parser.add_argument('--load',type=Path,help='Saved world to copy into this run')
parser.add_argument('--rehearsal',action='store_true')
parser.add_argument('--receipts',type=Path)
parser.add_argument('--out',type=Path)
parser.add_argument('--blueprints',type=Path)
parser.add_argument('--choices',type=Path,help='Choice outputs for preview and deployment in the yard')
parser.add_argument('--devices',type=Path,help='Independent workshop device fixture')
parser.add_argument('--phase',choices=['warm','original','copy','changed'])
parser.add_argument('--blueprint',type=Path,help='MCP, freight or yard reopen candidate .rsbp')
parser.add_argument('--grid',type=Path,help='Four-part PulseRack .rsbp also passed to the native grid trial')
args=parser.parse_args()
engine=Path(os.environ['RSL_ENGINE_HOME']).resolve()
kit=args.kit.resolve()
cfg=json.loads((engine/'engine.json').read_text(encoding='utf-8-sig'))
pathgroup=lambda key:[str(engine/i['file']) for i in cfg[key]]
jdk=Path(os.environ['JAVA_HOME']) if os.environ.get('JAVA_HOME') else None
if not jdk or not (jdk/'release').is_file() or 'JAVA_VERSION="25' not in (jdk/'release').read_text():
 jdk=next(Path('C:/Program Files/Eclipse Adoptium').glob('jdk-25*'))
java=str(jdk/'bin/java.exe')
run=(args.out or work/(args.case+'-'+str(time.time_ns()))).resolve()
run.mkdir(parents=True)
print('working',run,flush=True)
local=run/'config/rsl';local.mkdir(parents=True)
tmp=run/'tmp';tmp.mkdir()
os.environ.update(RSL_STATE_HOME=str(run/'state'),RSL_HOME=str(kit),RSL_LIBRARY=str(kit/'library'),TEMP=str(tmp),TMP=str(tmp))
commands=[]
def start(command,log):
 commands.append(list(map(str,command)))
 (run/'commands.json').write_text(json.dumps(commands,indent=2,ensure_ascii=False),encoding='utf8')
 with (run/log).open('wb') as f:
  p=subprocess.run(command,stdout=f,stderr=subprocess.STDOUT,cwd=run)
 if p.returncode:
  print((run/log).read_text(encoding='utf8',errors='replace')[-3700:])
  sys.exit(p.returncode)
tools=[java,'-Dfile.encoding=UTF-8','-cp',str(kit/'tools/lib/*')]
def stage(bp,target):
 bp=bp.resolve()
 shutil.copy2(bp,local/target)
 sidecar=bp.with_name(bp.name+'.files')
 if sidecar.is_dir():shutil.copytree(sidecar,local/(target+'.files'))
 elif (bp.parent/'profile.json').is_file():
  dest=local/(target+'.files')
  dest.mkdir()
  shutil.copy2(bp.parent/'profile.json',dest/'profile.json')
if args.case=='mcp':
 stage(args.blueprint or (args.blueprints or kit/'preview')/'twin-fail.rsbp','twin-fail.rsbp')
if args.case=='modded' and args.phase!='warm':
 stage(args.blueprint,'Bench.rsbp')
if args.case=='portal':
 shutil.copytree(kit/'examples/relay',run/'relay',ignore=shutil.ignore_patterns('out','.rsl'))
 start(tools+['dev.rsl.tools.Main','compile','demo.relay.Relay','--project','relay','--out',str(local/'Relay.rsbp'),'--json'],'Relay.json')
if args.case=='yard':
 if args.blueprint:stage(args.blueprint,'reopen.rsbp')
 if args.choices:
  for name in ('CableA.rsbp','CableB.rsbp'):
   shutil.copy2(args.choices/name,local/name)
 site=run/'rack'
 (site/'src').mkdir(parents=True)
 shutil.copy2(root/'evidence/phase8-v12/space/project/rsl.toml',site/'rsl.toml')
 shutil.copy2(root/'evidence/phase8-v12/space/cases/worldmulti.rsl',site/'src/worldmulti.rsl')
 with (site/'src/worldmulti.rsl').open('a',encoding='utf8') as rsl:
  rsl.write('\n'+Path(__file__).with_name('CheckPlan.rsl').read_text(encoding='utf8'))
 shutil.copytree(kit/'examples/logic/profiles',site/'profiles')
 if args.grid:stage(args.grid,'PulseRack.rsbp')
 else:start(tools+['dev.rsl.tools.Main','compile','verification.rig.PulseRack','--project','rack','--out',str(local/'PulseRack.rsbp'),'--json'],'PulseRack.json')
 start(tools+['dev.rsl.tools.Main','compile','verification.rig.Switch','--project','rack','--out',str(local/'on.rsbp'),'--json'],'on.json')
if args.case=='freight':
 shutil.copytree(root/'evidence/phase8-v12/space/native',run/'freight',ignore=shutil.ignore_patterns('out','.rsl','profiles'))
 shutil.copytree(kit/'examples/logic/profiles',run/'freight/profiles')
 if args.blueprint:stage(args.blueprint,'Pair.rsbp')
 else:start(tools+['dev.rsl.tools.Main','compile','verification.freight.Pair','--project','freight','--out',str(local/'Pair.rsbp'),'--json'],'Pair.json')
if args.case=='circuits':
 if args.blueprints:
  for name in ('HalfAdder','Counter'):
   shutil.copy2(args.blueprints/(name+'.rsbp'),local)
   shutil.copytree(args.blueprints/(name+'.rsbp.files'),local/(name+'.rsbp.files'))
 else:
  shutil.copytree(kit/'examples/logic',run/'logic',ignore=shutil.ignore_patterns('out','.rsl'))
  for name in ('HalfAdder','Counter'):
   start(tools+['dev.rsl.tools.Main','compile','demo.logic.'+name,'--project','logic','--out',str(local/(name+'.rsbp')),'--json'],name+'.json')
if args.receipts:shutil.copytree(args.receipts,local/'rehearsals')
if args.load:
 src=args.load.resolve()
 (run/'source.json').write_text(json.dumps({'kind':'copy','source':str(src)},ensure_ascii=False),encoding='utf8')
 (run/'result').mkdir()
 start(tools+['dev.rsl.history.WorldCopy',str(run/'source.json'),str(run/'world'),str(run/'result/world.json')],'copy.log')
mods=(args.overlay or kit/'mods').resolve()
rsls=list(mods.glob('rsl-fabric-*.jar'))
assert len(rsls)==1,rsls
files=[str(rsls[0])]+pathgroup('mods')
if args.devices:files.append(str(args.devices.resolve()))
cp=os.pathsep.join(pathgroup('loader')+pathgroup('server')+pathgroup('fabricLibraries')+pathgroup('gameLibraries'))
(run/'server.properties').write_text('server-ip=127.0.0.1\nserver-port=0\nlevel-name=world\n',encoding='ascii')
cmd=[java,'-Xmx2200m','-XX:ActiveProcessorCount=4','-Dfile.encoding=UTF-8','-Djava.io.tmpdir='+str(tmp),
 '-Drsl.mode='+('profile' if args.case=='modded' else 'construction-mp'),'-Drsl.runId=result','-Drsl.root='+str(run),'-Drsl.input='+args.case,
 '-Dfabric.defaultModDistributionNamespace=official','-Dfabric.defaultMixinRemapType=static',
 '-Dfabric.gameJarPath='+pathgroup('server')[0],'-Dfabric.addMods='+os.pathsep.join(files),
 '-Dfabric-api.gametest','-Dfabric-api.gametest.report-file='+str(run/'gametest.xml')]
if args.load:cmd.append('-Drsl.world='+str(run/'result/world.json'))
if args.case=='modded':
 cmd+=['-DrslYard.phase='+args.phase,
       '-DrslYard.reverse='+str(args.phase in ('copy','changed')).lower(),
       '-DrslYard.capacity='+('32' if args.phase=='changed' else '24')]
if args.rehearsal:cmd.append('-Drsl.rehearsal=true')
cmd.extend(['-cp',cp,cfg['mainClass'],'nogui'])
start(cmd,'launch.log')
assert (run/'result/execution.json').is_file(),run/'launch.log'
print('finished',run,flush=True)
