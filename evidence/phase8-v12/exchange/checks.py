"""A10 fresh-workspace tests. No writes to the installed library."""
import json
import atexit
import os
import shutil
import subprocess
import sys
import zipfile
import gzip
import math
import re
from pathlib import Path
import foreign

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
WORK = Path(sys.argv[1]).resolve()
KIT = Path(os.environ.get('RSL_HOME', ROOT)).resolve()
JAVA = os.environ.get('RSL_JAVA', 'java')
LIB = WORK / 'library'
PROFILE = Path(os.environ.get('RSL_TEST_PROFILE', KIT / 'examples/bank/profiles/lab-fabric.json'))
LIBRARY = Path(os.environ.get('RSL_TEST_LIBRARY', KIT / 'library'))
WORK.mkdir(parents=True, exist_ok=True)
OUT = WORK / 'results'
OUT.mkdir(exist_ok=True)
if not (LIB / 'official').exists():
    shutil.copytree(LIBRARY / 'official', LIB / 'official')
ENV = dict(os.environ, RSL_HOME=str(KIT), RSL_STATE_HOME=str(WORK / 'state'), RSL_LIBRARY=str(LIB))
SERVICE = None

def close():
    global SERVICE
    if SERVICE:
        SERVICE.stdin.close()
        SERVICE.wait()
        SERVICE = None

atexit.register(close)

def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    if not isinstance(data, str):
        data = json.dumps(data, ensure_ascii=False, indent=2, default=str) + '\n'
    path.write_text(data, encoding='utf-8')
    return path

def api(label, operation, project=None, *, error=None, **options):
    global SERVICE
    if project:
        options['project'] = project
    args = write(WORK / 'args' / (label + '.json'), options)
    cmd = [JAVA, '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8',
           '-Drsl.home=' + str(KIT), '-cp', os.environ.get('RSL_TEST_CP', str(KIT / 'tools/lib/*')), 'dev.rsl.tools.Main']
    if operation == 'sim_run' and 'report' not in options:
        proc = subprocess.run(cmd + ['api', operation, '@' + str(args), '--json'], cwd=WORK, env=ENV,
                              capture_output=True, encoding='utf-8', errors='replace')
        if proc.stderr:
            write(WORK / 'logs' / (label + '.txt'), proc.stderr)
        raw = proc.stdout
        result = json.loads(raw)
    else:
        if SERVICE is None:
            SERVICE = subprocess.Popen(cmd + ['serve'], cwd=WORK, env=ENV, stdin=subprocess.PIPE,
                stdout=subprocess.PIPE, stderr=(WORK / 'serve.log').open('w'), encoding='utf-8')
        payload = dict(id=label, op=operation, args=options, schema=1)
        SERVICE.stdin.write(json.dumps(payload, default=str, ensure_ascii=False) + '\n')
        SERVICE.stdin.flush()
        response = json.loads(SERVICE.stdout.readline())
        assert response.get('id') == label, response
        result = response['result'] if response['ok'] else {'status':'ERROR', **response['error']}
        raw = json.dumps(result, ensure_ascii=False)
    write(OUT / (label + '.json'), result)
    if error is not None:
        assert error in raw, (label, raw[:600])
    elif result.get('status') == 'ERROR':
        raise RuntimeError(label, raw[:800])
    return result

def project(folder, entry, source, dependencies=''):
    project_dir = WORK / folder
    write(project_dir / 'rsl.toml', f'''[project]
name = "{entry.rsplit('.', 1)[0]}"
version = "1.3.2"
language = "1.0"
entry = "{entry}"
[target]
minecraft = "26.4.1"
loader = "fabric"
profile = "profiles/target.json"
[dependencies]
{dependencies}
''')
    write(project_dir / 'src' / 'proving.rsl', source)
    (project_dir / 'profiles').mkdir(exist_ok=True)
    shutil.copyfile(PROFILE, project_dir / 'profiles' / 'target.json')
    if dependencies:
        api(folder + '-lock', 'lock_update', project_dir)
    return project_dir

def exchange():
    p = project('yard', 'parcel.yard.Waystation', (HERE / 'yard.rsl').read_text(encoding='utf8'))
    bp = WORK / 'yard.rsbp'
    api('yard-compile', 'design_compile', p, parameters={'amount': 11}, out=bp)
    initial = api('yard-read', 'blueprint_read', blueprint=bp, full=True)
    def physical(doc, field):
        return sorted((row['part'], tuple(row['pos'][c] for c in 'xyz'), row.get('block', row.get('id')),
                       row.get('state'), row.get('inventory'), row.get('nbt')) for row in doc[field]
                      if row.get('block') != 'rsl:reserve')
    summary = {}
    for fmt in ('nbt', 'litematic'):
        raw = WORK / ('docks.' + fmt)
        exported = api(fmt + '-export', 'structure_export', p, blueprint=bp, out=raw)
        recovered = WORK / (fmt + '.rsbp')
        imported = api(fmt + '-import', 'structure_import', p, source=exported['manifest'], out=recovered)
        actual = api(fmt + '-read', 'blueprint_read', blueprint=recovered, full=True)
        assert imported['canDeploy'] and not imported['canRetest'] and actual['parts'] == initial['parts']
        for key in ['entities', 'cells', 'blockEntities']:
            assert physical(initial, key) == physical(actual, key), (key, fmt)
        assert len(exported['files']) == 2 and len(actual['cells']) == 28
        losses = [r['kind'] for r in exported['report']['losses']]
        assert losses.count('RESERVED_SPACE') == 2 and 'ENTITY_FIELD' in losses
        for i, file in enumerate(exported['files']):
            doc = foreign.read(Path(file))
            records = {item['id']: item for item in foreign.objects(doc)}
            assert [s['Slot'] for s in records['minecraft:barrel']['Items']] == [4, 26]
            assert records['minecraft:barrel']['Items'][0]['count'] == [11, 13][i]
            assert records['minecraft:barrel']['Items'][0]['components']['minecraft:max_stack_size'] == 16
            velocity = [v['nbt']['velocity'] for v in initial['entities'] if v['part'] == ['dawn','dusk'][i]][0]
            assert records['minecraft:hopper_minecart']['Motion'] == [velocity[k] for k in 'xyz']
            if fmt == 'litematic':
                assert len(doc['Regions']) > 1
                assert sum(1 for r in doc['Regions'].values() for _ in foreign.unpack(r)) == 14
        api(fmt + '-split', 'structure_import', p, source=exported['files'][1], out=WORK / ('split-' + fmt + '.rsbp'))
        split = api(fmt + '-split-read', 'blueprint_read', blueprint=WORK / ('split-' + fmt + '.rsbp'), full=True)
        assert split['parts'] == [initial['parts'][1]] and len(split['cells']) == 14
        external = WORK / ('foreign.' + fmt)
        foreign.fixture(external)
        foreign_bp = WORK / ('foreign-' + fmt + '.rsbp')
        loaded = api(fmt + '-foreign', 'structure_import', p, source=external, out=foreign_bp,
                     offset=[-13, -8, 6], dimension='minecraft:the_nether')
        parsed = api(fmt + '-foreign-read', 'blueprint_read', blueprint=foreign_bp, full=True)
        assert loaded['canDeploy'] and all(part['dimension'] == 'minecraft:the_nether' for part in parsed['parts'])
        assert all(b['inventory'][0]['slot'] == 22 for b in parsed['blockEntities'])
        assert all(e['inventory'][0]['count'] == 12 and e['nbt']['velocity']['x'] == -0.375 for e in parsed['entities'])
        assert all(e['nbtTypes']['/nbt/Rotation/0'] == 5 for e in parsed['entities'])
        if fmt == 'nbt':
            assert parsed['blockEntities'][0]['pos'] == {'x': -12, 'y': -8, 'z': 8}
            assert parsed['entities'][0]['pos'] == {'x': -12.125, 'y': -7.0, 'z': 6.25}
        else:
            assert len(parsed['cells']) == 72 and len(parsed['entities']) == 2
            assert [r['kind'] for r in loaded['report']['losses']].count('PendingBlockTicks') == 2
            assert {tuple(row['pos'][c] for c in 'xyz') for row in parsed['cells'] if row['block'] == 'minecraft:barrel'} == {
                (-27, -11, 3), (-4, -6, -8)}
        output = api(fmt + '-back', 'structure_export', p, blueprint=foreign_bp, out=WORK / ('back.' + fmt))
        back = foreign.read(Path(output['files'][0]))
        if fmt == 'litematic':
            for name, before in foreign.read(external)['Regions'].items():
                after = back['Regions'][name]
                assert before['Size'] == after['Size'] and list(foreign.unpack(before)) == list(foreign.unpack(after))
                assert after['Position'] == {c: before['Position'][c] + d for c, d in zip('xyz', [-13, -8, 6])}
        for record in foreign.objects(back):
            if record['id'] == 'minecraft:barrel':
                assert record['Items'][0]['Slot'] == 22 and record['CustomName'] == '"Forecourt"'
            else:
                assert record['Items'][0]['count'] == 12 and record['Motion'] == [-0.375, 0.0, 0.125]
                assert record['Rotation'] == [90.0, 0.0]
        summary[fmt] = dict(files=len(exported['files']), regions=len(exported['report']['regions']),
                            restoredCells=len(actual['cells']), entities=len(actual['entities']),
                            inventories=len(actual['blockEntities']), reservedLosses=losses.count('RESERVED_SPACE'),
                            externalCells=len(parsed['cells']), externalRegions=len(parsed['parts']))
        print(fmt, summary[fmt])
    write(WORK / 'exchange.json', summary)

def signal():
    p = project('pulse', 'pulse.pier.Interlock', (HERE / 'signal.rsl').read_text(encoding='utf8'),
                '"rsl/std" = "0.1.0"')
    target = api('signal-design', 'design_compile', p, test='pulse.pier.Passage', out=WORK / 'signal')
    print('signal', target['candidateId'], target.get('specId'), target['cells'], flush=True)
    run = api('signal-run', 'sim_run', p, blueprint=target['blueprint'])
    print('verdict', run['runId'], run['status'], flush=True)
    assert run['status'] == 'PASS', run.get('diagnostics')

def record(label):
    return json.loads((OUT / (label + '.json')).read_text(encoding='utf8'))

def package():
    p = WORK / 'pulse'
    built = record('signal-design')
    run = record('signal-run')
    marker = 'FICTIONAL_SESSION_9707843'
    selected = WORK / 'with-private-files' / run['runId']
    shutil.copytree(Path(run['report']).parent, selected)
    for extra in ['world/level.dat', 'saves/test/big.mca', 'private.json', 'notes.json', 'snapshot.rssp', 'alternate.rsev']:
        write(selected / extra, {'testField':marker})
    for file in ['report.json', 'site.json', 'execution.json', 'acceptance.json', 'scenario.json']:
        data = json.loads((selected / file).read_text(encoding='utf8'))
        data['provider'] = dict(authorization=marker)
        data['session_token'] = marker
        write(selected / file, data)
    history = selected / 'history.rsev'
    events = json.loads(gzip.decompress(history.read_bytes()))
    events['private'] = marker
    events['observations']['credentials'] = marker
    history.write_bytes(gzip.compress(json.dumps(events).encode(), mtime=0))
    bundle = WORK / 'interlock.rsproj'
    export = api('interlock-pack', 'project_export', p, blueprint=built['blueprint'], runs=[selected],
                 out=bundle, spec=built['specId'], revision=built['revision'])
    prefix = 'out/runs/' + run['runId'] + '/'
    with zipfile.ZipFile(bundle) as archive:
        for key in archive.namelist():
            assert '/world/' not in key and '/saves/' not in key and not key.endswith('.rssp')
            payload = archive.read(key)
            if key.endswith('.rsev'):
                payload = gzip.decompress(payload)
                assert json.loads(payload)['index']['runId'] == run['runId']
            assert marker.encode() not in payload, key
            assert str(WORK).replace('\\', '/').encode() not in payload.replace(b'\\\\', b'/'), key
        assert prefix + 'history.rsev' in archive.namelist()
        assert prefix + 'private.json' not in archive.namelist()
        restored = json.loads(archive.read(prefix+'report.json'))
        assert restored['status'] == run['status'] and restored['history'] == run['history']
    received = WORK / 'fresh'
    imported = api('interlock-receive', 'project_import', archive=bundle, out=received)
    assert all(imported[k] for k in ['canRead','canCompile','canRetest','canDeploy'])
    assert imported['indexedRuns'] == [run['runId']]
    prior = api('history-check', 'sim_run', received, blueprint=built['candidateId'], report=run['runId'], spec=run['specId'])
    assert prior['status'] == 'PASS' and prior['runId'] == run['runId']
    saved = api('interlock-save', 'candidate_save', p, name='depot/interlock', version='2.0.1',
                report=run['runId'], blueprint=built['blueprint'], source='pulse.pier.Passage')
    coverage = saved['card']['coverage'][0]
    assert coverage['status'] == 'PASS' and coverage['runId'] == run['runId']
    query = dict(id='depot/interlock', tier='candidates', specId=run['specId'], environment='pulse.pier.Apron',
                 includeCandidates=True, orientation='identity', parameters={'lines':7})
    exact = api('coverage', 'library_search', p, **query)['results'][0]
    assert exact['coverageReview']['status'] == 'PASS'
    for field, value in dict(profileId='other', orientation='forward +X', specId='other',
                             environment='other', parameters={'lines':6}).items():
        alt = api('uncovered-'+field, 'library_search', p, **dict(query, **{field:value}))['results'][0]
        assert alt['coverageReview']['status'] == 'UNVERIFIED', (field, alt['coverageReview'])
    write(WORK / 'offline.json', dict(candidateId=built['candidateId'], specId=run['specId'], runId=run['runId'],
            revision=built['revision'], verdict=prior['status'], redactions=export['redactions'],
            history=restored['history'], coverage=coverage))
    print('offline', bundle, prior['runId'], prior['status'])

def failed():
    p = WORK / 'pulse'
    built = record('signal-design')
    original = record('signal-run')
    run = api('signal-too-early', 'sim_run', p, blueprint=built['blueprint'],
              test='pulse.pier.Passage', testParameters={'expected':'8gt'})
    assert run['status'] == 'FAIL' and run['candidateId'] == original['candidateId']
    assert run['specId'] != original['specId'] and run['runId'] != original['runId']
    print('negative', run['runId'], run['status'], run['specId'])

def failures():
    p = WORK / 'pulse'
    built, run = record('signal-design'), record('signal-too-early')
    api('reject-unrelated-spec', 'candidate_save', p, name='depot/wrong', version='2.0.1',
        report=run['runId'], blueprint=built['blueprint'], spec=built['specId'], error='SPEC_ID_MISMATCH')
    other = api('different-candidate', 'design_compile', p, test='pulse.pier.Passage', out=WORK / 'different-candidate')
    assert other['candidateId'] != built['candidateId']
    api('reject-unrelated-candidate', 'candidate_save', p, name='depot/wrong', version='2.0.1',
        report=run['runId'], blueprint=other['blueprint'], spec=run['specId'], error='candidateId')
    saved = api('failure-save', 'candidate_save', p, name='depot/interlock', version='2.0.0',
                report=run['runId'], blueprint=built['blueprint'], spec=run['specId'])
    assert saved['card']['coverage'][0]['status'] == 'FAIL'
    exact = api('failure-lookup', 'library_search', p, id='depot/interlock', tier='candidates',
                packageVersion='2.0.0', includeCandidates=True, specId=run['specId'])['results']
    assert len(exact)==1 and exact[0]['coverageReview']['status']=='FAIL'
    verdict = api('check-negative', 'sim_run', p, blueprint=built['blueprint'], report=run['runId'], spec=run['specId'])
    assert verdict['status']=='FAIL'
    print('failure history', verdict['runId'], verdict['status'])

def failed_bundle():
    p = WORK / 'pulse'
    built, run = record('signal-design'), record('signal-too-early')
    archive=WORK / 'early.rsproj'
    api('failure-export','project_export',p,blueprint=built['blueprint'],runs=[run['runId']],out=archive,
        **{'spec-from-run':run['runId']})
    received = WORK / 'early'
    restored=api('failure-import','project_import',archive=archive,out=received)
    assert restored['indexedRuns']==[run['runId']] and restored['specId']==run['specId']
    review=api('failure-restored','sim_run',received,blueprint=built['candidateId'],report=run['runId'],spec=run['specId'])
    assert review['status']=='FAIL' and review['diagnostics'][0]['observedGt']==10
    print('offline failure',review['runId'],review['status'])

def replay():
    outcomes = []
    for label, status in [('interlock','PASS'),('early','FAIL'),('compound','PASS')]:
        source=HERE/(label+'.rsproj')
        to=WORK/('archived-'+label)
        imported=api(label+'-offline','project_import',archive=source,out=to)
        assert imported['canRead'] and imported['canRetest']
        runId=imported['runs'][0]
        checked=api(label+'-rejudge','sim_run',to,blueprint=imported['candidateId'],
                    report=runId,spec=imported['specId'])
        assert checked['runId']==runId and checked['status']==status
        item=dict(bundle=source.name, candidateId=imported['candidateId'],specId=imported['specId'],
                  runId=runId,indexedRuns=imported['indexedRuns'],status=status)
        outcomes.append(item)
        print('replay',label,item['status'],item['runId'])
    write(WORK/'replay.json',outcomes)

def retest():
    to=WORK/'retest'
    imported=api('retest-import','project_import',archive=HERE/'interlock.rsproj',out=to)
    archived=imported['runs'][0]
    runs=[]
    for option, ref in [('spec', imported['specId']), ('spec-from-run', archived)]:
        tested=api('retest-'+option,'sim_run',to,blueprint=imported['candidateId'],**{option:ref})
        assert tested['candidateId']==imported['candidateId'] and tested['specId']==imported['specId']
        assert tested['status']=='PASS' and tested['runId'] not in [archived]+[r['runId'] for r in runs]
        runs.append(dict(option=option,original=archived,candidateId=tested['candidateId'],
                         specId=tested['specId'],runId=tested['runId'],status=tested['status']))
        print('retest',option,tested['runId'],tested['status'])
    write(WORK/'retest.json',runs)

def incomplete():
    bundle = WORK / 'interlock.rsproj'
    missing = {}
    for case, remove in [('root-source','src/proving.rsl'),
                         ('nested-source','.rsl/packages/official/rsl/std/0.1.0/src/timing.rsl')]:
        damaged = WORK / (case+'.rsproj')
        with zipfile.ZipFile(bundle) as original, zipfile.ZipFile(damaged,'w',zipfile.ZIP_DEFLATED) as subset:
            assert remove in original.namelist()
            for info in original.infolist():
                if info.filename != remove:
                    subset.writestr(info.filename, original.read(info.filename))
        imported=api(case+'-missing','project_import',archive=damaged,out=WORK / case)
        assert imported['canRead'] and not imported['canCompile']
        assert remove in imported['missingDependencySources']
        missing[case]=dict(missing=imported['missingDependencySources'], canRead=imported['canRead'],
                           canCompile=imported['canCompile'],canRetest=imported['canRetest'])
    write(WORK / 'missing.json', missing)
    print('missing', missing)

def workshop():
    p = project('workshop', 'laboratory.tools.RelayBench', (HERE / 'workshop.rsl').read_text(encoding='utf8'),
                '"rsl/std" = "0.1.0"')
    for case in ['Workshop', 'Collection', 'Shuttle']:
        options = {'entry':'laboratory.tools.Shuttle'} if case == 'Shuttle' else {'test':'laboratory.tools.'+case}
        built = api(case, 'design_compile', p, out=WORK / case, **options)
        read = api(case + '-bp', 'blueprint_read', blueprint=built['blueprint'], full=True)
        if case == 'Shuttle':
            assert {part['dimension'] for part in read['parts']} == {'minecraft:overworld','minecraft:the_nether'}
        else:
            assert read['blockEntities'][0]['inventory'][0]['slot'] == 22
            assert read['blockEntities'][0]['inventory'][0]['count'] == 37
            assert built['counts']['minecraft:glass'] == {'Workshop':10,'Collection':4}[case]
            assert built['counts']['minecraft:rail'] == 13
        print('workshop', case, built['cells'], built['candidateId'])

def catalog():
    p = project('catalog', 'pulse.pier.Interlock', (HERE / 'signal.rsl').read_text(encoding='utf8'),
                '"rsl/std" = "0.1.0"')
    cards = api('cards', 'library_search', p, package='rsl/std', tier='official')['results']
    index = {c['entry']:c for c in cards}
    src = LIB / 'official/rsl/std/0.1.0/src'
    declarations = {
        'std.'+f.stem+'.'+name: kind for f in src.glob('*.rsl') for kind, name in re.findall(
            r'^pub (structure|component|redstone|machine|fn|environment) (\w+)', f.read_text(encoding='utf8'), re.M)
    }
    assert set(index) == set(declarations)
    compiled = []
    for name, kind in sorted(declarations.items()):
        card = index[name]
        assert card['kind'] == kind and card['source'] == 'src/'+name.split('.')[1]+'.rsl'
        if kind in ['fn','environment']:
            continue
        args = {'parameters':{'length':4}} if name=='std.timing.Bed' else {}
        built = api('card-'+name, 'design_compile', p, entry=name, out=WORK / 'published' / name, **args)
        assert built['status']=='STATIC_OK' and card['materials']==built['counts'], name
        volume = sum(math.prod(part['max'][k]-part['min'][k]+1 for k in 'xyz') for part in built['parts'])
        assert card['volume']==volume, name
        assert card['ports'] == [v['direction']+' '+v['name'] for v in built['ports']], name
        compiled.append(dict(entry=name,status=built['status'],designId=built['designId'],candidateId=built['candidateId'],
                             profileId=built['profileId'],parameters=built['parameters'],cells=built['cells'],
                             semanticRevision=built['semanticRevision'],entryKind=kind,volume=volume))
    filters = dict(entry='std.routing.SignalArray', tier='official', package='rsl/std', kind='component',
                   category='routing', orientationSupported='forward -X', parameters={'lanes':6,'tail':'2rt'},
                   query='延时', maxDelayGt=8)
    hits=api('hard-search','library_search',p,**filters)['results']
    assert len(hits)==1 and hits[0]['entry']=='std.routing.SignalArray'
    assert hits[0]['coverageReview']['status']=='STATIC_OK' and hits[0]['coverageReview']['needsRetest']
    assert not api('hard-reject','library_search',p,**dict(filters,maxDelayGt=7))['results']
    missing=api('scope-gap','library_search',p,**dict(filters, parameters={'lanes':8}))['results']
    assert missing[0]['coverageReview']['status']=='UNVERIFIED'
    examples = [row for row in index['std.routing.SignalArray']['coverage'] if row['kind']=='integration-test']
    assert sorted(row['status'] for row in examples)==['FAIL','PASS']
    for row in examples:
        sample = api('scope-'+row['status'],'library_search',p,**dict(filters,orientation='identity',maxDelayGt=10,
                profileId=row['profileId'],specId=row['specId'],environment='pulse.pier.Apron',
                parameters={'lanes':7,'pitch':4,'tail':'6gt'}))['results'][0]
        assert sample['coverageReview']['status']==row['status']
        assert sample['coverageReview']['matching']==[row]
    write(WORK / 'catalog.json', dict(count=len(cards), compiled=compiled, hardFilters=True, untestedScope=True, integration=examples))
    print('catalog', len(compiled), len(cards), flush=True)

def external():
    secret = 'FICTIONAL_KEY_w3i_YARD_951'
    world = 'PRIVATE_LEVEL_951_NO_ARCHIVE'
    source = (HERE / 'signal.rsl').read_text(encoding='utf8').replace('empty(mc.overworld)', 'copy("seat")')
    source += '''
pub component Forwarder {
    place routes.Restore() as gate at (0, 0, 0)
    expose gate.src as upstream
    expose gate.dst as downstream
}
'''
    deps = '''"rsl/std" = "0.1.0"
[connectors]
Amplify = "pulse.pier.Forwarder(upstream, downstream)"
Relay = {entry="pulse.pier.Forwarder", input="upstream", output="downstream"}
[provider]
api_key = "''' + secret + '"'
    p = project('external', 'pulse.pier.Interlock', source, deps)
    write(p / 'seat/level.dat', world)
    write(p / 'seat/dimensions/minecraft/overworld/region/r.0.0.mca', world)
    write(p / 'api-key.json', {'token':secret})
    built = api('world-design', 'design_compile', p, test='pulse.pier.Passage', out=WORK / 'world-design')
    bundle = WORK / 'external.rsproj'
    exported = api('world-export', 'project_export', p, blueprint=built['blueprint'], out=bundle,
                   revision=built['revision'], extras=[p / 'seat', p / 'api-key.json'])
    with zipfile.ZipFile(bundle) as archive:
        lock = json.loads(archive.read('rsl.lock'))
        assert lock['connectors']['Amplify'] == lock['connectors']['Relay'] == dict(
            entry='pulse.pier.Forwarder', input='upstream', output='downstream', version='1.3.2')
        for key in archive.namelist():
            content = archive.read(key)
            assert secret.encode() not in content and world.encode() not in content, key
            assert 'seat/' not in key and 'api-key' not in key
            assert str(WORK).replace('\\', '/').encode() not in content.replace(b'\\\\', b'/'), key
    out = WORK / 'external-received'
    received = api('world-import', 'project_import', archive=bundle, out=out)
    assert received['canRead'] and received['canCompile'] and not received['canRetest']
    assert received['specId'] == exported['specId'] == built['specId']
    attached = exported['externalBaselines'][0]
    missing = received['compatibility']['missing']
    assert attached['revision'] in str(missing['retest'])
    shutil.copytree(p / 'seat', out / attached['attachments'][0])
    restored = api('world-lock', 'lock_preview', out)
    assert restored['before'] == restored['after'] == lock
    reopened = api('world-verify', 'design_compile', out, spec=built['specId'], out=WORK / 'reopened')
    assert reopened['specId'] == built['specId']
    write(WORK / 'world.json', dict(specId=exported['specId'], revision=attached['revision'],
          missing=missing, canRead=received['canRead'], canRetest=received['canRetest'],
          restoredSpecId=reopened['specId'], connectors=lock['connectors']))
    print('world', attached, reopened['specId'])

def isolation():
    def package(root, name, source, deps=''):
        package_dir = root / 'lib' / name / '2.4.1'
        write(package_dir / 'rsl.toml', f'''[package]
name = "{name}"
version = "2.4.1"
language = "1.0"
[target]
minecraft = "26.4.1"
loader = "fabric"
[dependencies]
{deps}
''')
        write(package_dir / 'src/unit.rsl', source)
        return package_dir
    material = '''module floor
pub structure Slab(length: PositiveInt) {
    self[0..<length, 0, 0] = mc.prismarine
}
'''
    rail = '''module steps
import finish.floor as shelf
pub structure Steps(length: PositiveInt) {
    place shelf.Slab(length) as top at (0, 1, 0)
    place shelf.Slab(length + 2) as bottom at (-1, 0, 0)
}
'''
    client = '''module stall.stand
import cabinet.steps as parts
component Countertop(span: PositiveInt = 3) {
    place parts.Steps(span) as slab at (0, 0, 0)
}
structure PrivateBin { self[0, 0, 0] = mc.stone }
'''
    consumer = '''module lobby.inlet
import desks.stall.stand as furniture
machine Lobby(span: PositiveInt = 9) {
    place furniture.Countertop(span) as kiosk at (-14, -6, -32) forward -X mirror X
}
'''
    private = '"maker/finish" = {version="2.4.1", source="project"}'
    package(WORK / 'maker', 'maker/finish', material)
    package(WORK / 'maker', 'maker/cabinet', rail, private)
    maker = project('maker', 'stall.stand.Countertop', client,
                    '"maker/cabinet" = {version="2.4.1", source="project"}')
    target = api('maker-compile', 'design_compile', maker, parameters={'span': 5}, out=WORK / 'generated')
    assert target['counts'] == {'minecraft:prismarine':12}
    package_name = 'bench/stand'
    save = api('candidate', 'candidate_save', maker, name=package_name, version='3.1.0',
               source='warehouse design review', blueprint=target['blueprint'])
    assert save['card']['coverage'] == []
    assert not api('hidden', 'library_search', maker, id=package_name)['results']
    visible = api('visible', 'library_search', maker, id=package_name, includeCandidates=True)['results']
    assert len(visible) == 1 and visible[0]['coverageReview']['status'] == 'UNVERIFIED'
    buyer = project('buyer', 'lobby.inlet.Lobby', consumer)
    dependency = 'desks = {package="bench/stand", version="3.1.0", source="personal"}'
    with (buyer / 'rsl.toml').open('a', encoding='utf8') as stream:
        stream.write(dependency + '\n')
    api('hidden-lock', 'lock_update', buyer, error='bench/stand')
    promoted = api('promote', 'library_promote', maker, id=package_name, version='3.1.0')
    origin = Path(save['path'])
    assert origin.is_dir() and 'pub component Countertop' not in (origin / 'src/proving.rsl').read_text(encoding='utf8')
    reusable = Path(promoted['path'])
    exported = (reusable / 'src/proving.rsl').read_text(encoding='utf8')
    assert 'pub component Countertop' in exported and 'pub structure PrivateBin' not in exported
    assert len(promoted['promotion']['dependencies']) == 2
    package(buyer, 'maker/finish', material.replace('prismarine', 'dirt'))
    lock = api('buyer-lock', 'lock_update', buyer)
    assert len(lock['packages']) == 3
    for n in (2, 11):
        desk = api('buyer-' + str(n), 'design_compile', buyer, parameters={'span': n}, out=WORK / f'kiosk-{n}')
        assert desk['counts'] == {'minecraft:prismarine': 2 * n + 2}
    assert len(api('discovered', 'library_search', buyer, id=package_name, tier='personal')['results']) == 1
    clean = project('buyer-clean', 'lobby.inlet.Lobby', consumer)
    with (clean / 'rsl.toml').open('a', encoding='utf8') as stream:
        stream.write(dependency + '\n')
    copied = WORK / 'empty-library' / 'personal' / package_name / '3.1.0'
    shutil.copytree(reusable, copied)
    close()
    ENV['RSL_LIBRARY'] = str(WORK / 'empty-library')
    api('clean-lock', 'lock_update', clean)
    fresh = api('empty-consumer', 'design_compile', clean, parameters={'span':6}, out=WORK / 'fresh-desk')
    assert fresh['counts']=={'minecraft:prismarine':14}
    close()
    ENV['RSL_LIBRARY'] = str(LIB)
    conflict = project('conflict', 'lobby.inlet.Lobby', consumer)
    package(conflict, 'maker/finish', material.replace('prismarine', 'dirt'))
    with (conflict / 'rsl.toml').open('a', encoding='utf8') as stream:
        stream.write(dependency + '\n' + private + '\n')
    api('collision', 'lock_update', conflict, error='PACKAGE_CONTENT_CONFLICT')
    summary=dict(tiers=['candidates','personal','project'], noDefaultCandidate=True, published=['stall.stand.Countertop'],
                 pinnedPackages=len(lock['packages']), freshLengths=[2,11], emptyLibraryLength=6,
                 conflict='PACKAGE_CONTENT_CONFLICT')
    write(WORK / 'isolation.json', summary)
    print('isolation', summary)

if __name__ == '__main__':
    for stage in sys.argv[2:] or ['exchange']:
        {'exchange': exchange, 'signal': signal, 'isolation': isolation, 'workshop':workshop, 'external':external,
         'package':package, 'failed':failed, 'failures':failures, 'catalog':catalog, 'incomplete':incomplete,
         'failed-bundle':failed_bundle, 'replay':replay, 'retest':retest}[stage]()
