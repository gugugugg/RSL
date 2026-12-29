"""Run a local-only, non-development Fabric Loader probe using cached files."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[3]

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--id', required=True)
    parser.add_argument('--runtime', type=Path, default=ROOT/'.lab/client-preview/results/final-release02/runtime.json', help='Run-Preview.ps1 runtime.json from the local cache')
    parser.add_argument('--release', type=Path, default=ROOT/'dist/RSL-0.1.0-v1.2-stage8')
    parser.add_argument('--client', type=Path, default=ROOT / '.lab/client.jar', help='Existing Minecraft 26.4.1 client JAR')
    parser.add_argument('--overlay',type=Path,help='Development-only mod directory')
    parser.add_argument('--choices',type=Path,help='Review the same route alternatives used by the yard checks')
    parser.add_argument('--absent-module',type=Path,help='Project Bench.rsbp without its external provider')
    args = parser.parse_args()
    if Path(args.id).name != args.id or args.id in ('', '.', '..'):
        raise ValueError('id must be a single directory name')
    base = ROOT / '.lab/phase8-v12/construction' / args.id
    if base.exists():
        raise FileExistsError(base)
    game = base / 'game'
    mods = game / 'mods'
    inp = base / 'input'
    out = base / 'results'
    for p in (mods, inp, out, base / 'lib', base / 'tmp', base / 'home', base / 'assets/indexes'):
        p.mkdir(parents=True, exist_ok=True)
    if args.choices:
        folder=game/'config/rsl'
        folder.mkdir(parents=True,exist_ok=True)
        for name in ('CableA.rsbp','CableB.rsbp'):
            shutil.copy2(args.choices/name,folder/name)
    if args.absent_module:
        folder=game/'config/rsl'
        folder.mkdir(parents=True,exist_ok=True)
        shutil.copy2(args.absent_module,folder/'omitted.rsbp')
    data = json.loads(args.runtime.read_text(encoding='utf8'))
    cp_old = [Path(p) for p in data['classpath']]
    fabric = next(p for p in cp_old if p.name.startswith('fabric-api-0.170.') and p.suffix == '.jar')
    shutil.copy2(fabric, mods / fabric.name)
    test_api = next(p for p in cp_old if p.name.startswith('fabric-client-gametest-api-v1-') and p.suffix == '.jar')
    shutil.copy2(test_api, mods / test_api.name)
    shutil.copy2((args.overlay or args.release/'mods') / 'rsl-fabric-0.1.0.jar', mods / 'rsl-fabric-0.1.0.jar')
    shutil.copy2(args.client, base / 'lib/minecraft-client.jar')
    cfg = Path(data['launchConfig']).read_text(encoding='utf8').splitlines()
    i = cfg.index('\t--assetsDir'); j = cfg.index('\t--assetIndex')
    isolated_previous = Path(cfg[i+1].strip())
    original_assets = isolated_previous / 'objects'
    index_name = cfg[j+1].strip()
    filtered = json.loads((isolated_previous / 'indexes' / (index_name + '.json')).read_text(encoding='utf8'))
    (base / 'assets/indexes' / (index_name + '.json')).write_text(json.dumps(filtered,ensure_ascii=False),encoding='utf8')
    # A directory junction gives the isolated client read access to the existing cache.
    subprocess.run(['cmd.exe','/d','/c','mklink','/J',str(base/'assets/objects'),str(original_assets)],check=True,stdout=subprocess.DEVNULL,creationflags=subprocess.CREATE_NO_WINDOW)
    cp=[]
    for p in cp_old:
        low=str(p).lower().replace('\\','/')
        if 'fabricmc.fabric-api/' in low or 'fabric-api-' in p.name.lower(): continue
        if 'dev-launch-injector' in low or 'loom-cache' in low: continue
        if str(p).lower().startswith(str(ROOT).lower()): continue
        if p.exists(): cp.append(str(p))
    cp.append(str(base / 'lib/minecraft-client.jar'))
    assert not any('dev-launch-injector' in x.lower() or 'loom-cache' in x.lower() or 'rsl-fabric\\build' in x.lower() or 'rsl-core\\build' in x.lower() for x in cp)
    assert any('fabric-loader' in x.lower() for x in cp)
    homes=[Path(os.environ.get('JAVA_HOME',''))]
    homes.extend(sorted((Path(os.environ.get('ProgramFiles',r'C:\Program Files'))/'Eclipse Adoptium').glob('jdk-25*')))
    jdk=next((p for p in homes if (p/'release').is_file() and 'JAVA_VERSION="25' in (p/'release').read_text(errors='replace')),None)
    if jdk is None: raise RuntimeError('JDK 25 not found')
    (game/'options.txt').write_text('soundCategory_master:0.0\nrenderDistance:6\nsimulationDistance:6\npauseOnLostFocus:false\nskipMultiplayerWarning:true\nonboardAccessibility:false\nenableVsync:false\n',encoding='utf8')
    java=jdk/'bin/java.exe'
    vm=['-XX:ActiveProcessorCount=6','-Xmx2500m','--sun-misc-unsafe-memory-access=allow','--enable-native-access=ALL-UNNAMED',
        '-Dfile.encoding=UTF-8','-Duser.language=zh','-Duser.country=CN',f'-Duser.home={base / "home"}',f'-Djava.io.tmpdir={base / "tmp"}',
        '-Djava.net.useSystemProxies=false','-Dhttp.proxyHost=127.0.0.1','-Dhttp.proxyPort=9','-Dhttps.proxyHost=127.0.0.1','-Dhttps.proxyPort=9',
        '-Dfabric.client.gametest','-Dfabric.client.gametest.modid=rsl_probe','-Drsl.mode=construction-preview',f'-Drsl.input={game / "config/rsl/placement.rsbp"}',
        f'-Drsl.root={out}','-Drsl.runId=probe','-Drsl.placementReview=true']
    command=[str(java),*vm,'-cp',os.pathsep.join(cp),'net.fabricmc.loader.impl.launch.knot.KnotClient',
             '--username','RSLTest','--version','26.4.1','--gameDir',str(game),'--assetsDir',str(base/'assets'),
             '--assetIndex',index_name,'--uuid','00000000000000000000000000000001','--accessToken','0','--clientId','0','--xuid','0','--versionType','rsl-offline-probe']
    env=os.environ.copy(); env.update(RSL_STATE_HOME=str(base/'state')); env['TMP']=env['TEMP']=str(base/'tmp')
    manifest={'entrypoint':'net.fabricmc.loader.impl.launch.knot.KnotClient','developmentProperty':False,
              'gameJar':str(base/'lib/minecraft-client.jar'),'mods':[str(mods/'rsl-fabric-0.1.0.jar'),str(mods/fabric.name),str(mods/test_api.name)],
              'classpath':cp,'gameDir':str(game),'input':str(game/'config/rsl/placement.rsbp'),'assetIndex':index_name}
    (base/'runtime.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
    with (base/'client.log').open('wb') as log:
        proc=subprocess.run(command,cwd=game,env=env,stdout=log,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW)
    print('exit',proc.returncode,'output',base)
    if proc.returncode:
        return proc.returncode
    probe = out / 'probe'
    read = lambda f: json.loads(f.read_text(encoding='utf-8-sig'))

    status=read(probe/'placement-review.json')
    assert status['status']=='PASS' and status['pages']>=2, status
    print('Checked',status['deploymentId'],'in',probe)
    return 0

if __name__=='__main__':
    sys.exit(main())
