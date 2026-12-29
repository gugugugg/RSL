"""Run the same RSL machine with a connected player, a virtual actor, and loading alone."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

from kit import ROOT, Kit, parser, read, save

def main():
    options = parser()
    options.add_argument('--runtime', type=Path, default=ROOT/'.lab/client-preview/results/final-release02/runtime.json', help='Run-Preview.ps1 runtime.json from the local cache')
    options.add_argument('--client', type=Path, default=ROOT / '.lab/client.jar', help='Existing Minecraft 26.4.1 client JAR')
    args = options.parse_args()
    return launch(args)


def launch(args):
    kit = Kit(args)
    base = kit.root
    armed = kit.compile('marsh', 'NightWatch')
    loaded = kit.compile('marsh', 'Loaded')
    game = base / 'game'
    mods = game / 'mods'
    out = base / 'results'
    for p in (mods, out, base / 'lib', base / 'tmp', base / 'home', base / 'assets/indexes'):
        p.mkdir(parents=True, exist_ok=True)
    jobs = []
    for kind in ('connected', 'virtual', 'loaded'):
        candidate = (loaded if kind == 'loaded' else armed).parent
        target = out / ('run-' + args.id + '-' + kind)
        target.mkdir()
        for name in ('candidate.rsbp', 'scenario.json', 'profile.json', 'acceptance.json'):
            shutil.copy2(candidate/name, target/name)
        row = {'directory':str(target), 'levelSeed':0}
        if kind == 'connected':
            row['actor'] = 'witness'
        jobs.append(row)
    save(base/'jobs.json', {'runs':jobs})
    plan = {'frozen':[{'id':x, 'windowGt':260, 'worldSeed':0, 'trialSeed':851, 'arm':'natural'}
                     for x in ('connected', 'virtual', 'loaded')],
            'metric':'naturalSpawns', 'observer':'witness', 'entity':'minecraft:slime'}
    save(base/'plan.json', plan)
    data = json.loads(args.runtime.read_text(encoding='utf8'))
    cp_old = [Path(p) for p in data['classpath']]
    fabric = next(p for p in cp_old if p.name.startswith('fabric-api-0.170.') and p.suffix == '.jar')
    shutil.copy2(fabric, mods / fabric.name)
    test_api = next(p for p in cp_old if p.name.startswith('fabric-client-gametest-api-v1-') and p.suffix == '.jar')
    shutil.copy2(test_api, mods / test_api.name)
    shutil.copy2((kit.release/'mods') / 'rsl-fabric-0.1.0.jar', mods / 'rsl-fabric-0.1.0.jar')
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
    (game/'options.txt').write_text('soundCategory_master:0.0\nrenderDistance:6\nsimulationDistance:6\npauseOnLostFocus:false\nskipMultiplayerWarning:true\nonboardAccessibility:false\nenableVsync:false\n',encoding='utf8')
    java=kit.java
    vm=['-XX:ActiveProcessorCount=6','-Xmx2500m','--sun-misc-unsafe-memory-access=allow','--enable-native-access=ALL-UNNAMED',
        '-Dfile.encoding=UTF-8','-Duser.language=zh','-Duser.country=CN',f'-Duser.home={base / "home"}',f'-Djava.io.tmpdir={base / "tmp"}',
        '-Djava.net.useSystemProxies=false','-Dhttp.proxyHost=127.0.0.1','-Dhttp.proxyPort=9','-Dhttps.proxyHost=127.0.0.1','-Dhttps.proxyPort=9',
        '-Dfabric.client.gametest','-Dfabric.client.gametest.modid=rsl_probe','-Drsl.mode=execute',f'-Drsl.clientTrials={base / "jobs.json"}',
        f'-Drsl.root={out}']
    command=[str(java),*vm,'-cp',os.pathsep.join(cp),'net.fabricmc.loader.impl.launch.knot.KnotClient',
             '--username','RSLTest','--version','26.4.1','--gameDir',str(game),'--assetsDir',str(base/'assets'),
             '--assetIndex',index_name,'--uuid','00000000000000000000000000000001','--accessToken','0','--clientId','0','--xuid','0','--versionType','rsl-offline-probe']
    env=os.environ.copy(); env.update(RSL_STATE_HOME=str(base/'state')); env['TMP']=env['TEMP']=str(base/'tmp')
    manifest={'entrypoint':'net.fabricmc.loader.impl.launch.knot.KnotClient','developmentProperty':False,
              'gameJar':str(base/'lib/minecraft-client.jar'),'mods':[str(mods/'rsl-fabric-0.1.0.jar'),str(mods/fabric.name),str(mods/test_api.name)],
              'classpath':cp,'gameDir':str(game),'input':str(base/'jobs.json'),'assetIndex':index_name}
    (base/'runtime.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
    with (base/'client.log').open('wb') as log:
        proc=subprocess.run(command,cwd=game,env=env,stdout=log,stderr=subprocess.STDOUT,creationflags=subprocess.CREATE_NO_WINDOW)
    print('exit',proc.returncode,'output',base)
    first=Path(jobs[0]['directory'])
    active=first/'active-profile.json'
    if not args.profile and active.is_file() and not (first/'client.json').exists() and (
            read(first/'profile-check.json').get('status')=='RECOMPILE_REQUIRED'):
        args.profile=active
        args.id+='-active'
        print('Recompiling with the integrated server profile',active,flush=True)
        return launch(args)
    if proc.returncode:
        return proc.returncode
    samples = []
    rows = []
    for job, slot in zip(jobs, plan['frozen']):
        folder = Path(job['directory'])
        receipt = read(folder/'client.json')
        assert receipt['connected'] and receipt['attached'] == ('actor' in job), receipt
        record = read(folder/'observations.json')
        assert receipt['runId'] == record['runId'] == folder.name
        report = kit.command('judge-'+slot['id'], 'test', '--report', folder, project='marsh')
        assert report.get('measurementOnly') and report.get('status') not in ('FAIL', 'ERROR'), report
        save(folder/'report.json', report)
        samples.append({'id':slot['id'], 'report':str(folder)})
        rows.append(record)
    assert rows[0]['candidateId'] == rows[1]['candidateId']
    assert all(r['cells'] == rows[0]['cells'] and r['mounts'] == rows[0]['mounts'] for r in rows)
    stats = kit.api('participation', 'farm_statistics', {'plan':plan, 'samples':samples})
    assert stats['valid'] == 3, stats
    for slot in stats['samples']:
        row = slot['raw']
        print(slot['id'], row['afkGt'], row['participatedGt'], row['naturalSpawns'])
        if slot['id'] == 'loaded':
            assert row['afkGt'] == row['participatedGt'] == row['naturalSpawns'] == 0
        else:
            assert row['participants']['witness'] == slot['id']
            assert row['afkGt'] == 260 and row['participatedGt'] > 0
    return 0


if __name__ == '__main__':
    marker = ROOT/'.lab/phase8-v12/client-running'
    token = str(os.getpid())
    mark = 'RSL_ENGINE_QUEUE_PARENT' in os.environ and not marker.exists()
    if mark:
        marker.write_text(token, encoding='ascii')
    try:
        sys.exit(main())
    finally:
        if mark and marker.is_file() and marker.read_text(encoding='ascii') == token:
            marker.unlink()
