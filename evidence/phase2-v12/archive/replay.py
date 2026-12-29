"""Replay the R207 archive evidence using Java 25 and Python 3.11+ standard library."""
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
import io, json, struct, subprocess, sys, tempfile

if not __debug__:
    raise RuntimeError("Run with Python assertions enabled")
base = Path(__file__).resolve().parent
project = base / 'seam.rsbp'
java, classpath, directory = sys.argv[1:]
out = Path(tempfile.mkdtemp(dir=directory, prefix='r207-')).resolve()
launcher = [java, '-Dfile.encoding=UTF-8', '-cp', classpath]
main = launcher + ['dev.rsl.tools.Main']

# Existing binary palette and template reader from evidence/07/archive/check_archive.py.

def section(payload):
    buf = io.BytesIO(payload)

    def u16():
        return struct.unpack(">H", buf.read(2))[0]

    def text():
        # The material identifiers and property names/values of this fixture are ASCII.
        return buf.read(u16()).decode("ascii")

    palette = []
    for _ in range(u16()):
        name = text()
        palette.append((name, {text(): text() for _ in range(u16())}))
    bits = (len(palette) - 1).bit_length()
    shapes = []
    for _ in range(u16()):
        offsets = [u16() for _ in range(u16())]
        stream = int.from_bytes(buf.read((bits * len(offsets) + 7) // 8), "little")
        values = [(stream >> (i * bits)) & ((1 << bits) - 1) for i in range(len(offsets))]
        shapes.append((offsets, values))
    cells = {}
    for _ in range(u16()):
        corner = u16()
        offsets, values = shapes[u16()]
        values = values.copy()
        for _ in range(u16()):
            index, replacement = u16(), u16()
            values[index] = replacement
        for offset, index in zip(offsets, values, strict=True):
            cells[corner + offset] = palette[index]
    assert buf.read() == b""
    return cells

def ordinals(ranges):
    for span in ranges:
        yield from range(span['start'], span['start'] + span['count'])

def table(data, target, zipfile):
    for i, row in zip(ordinals(data['order']), json.loads(zipfile.read(data['file'])), strict=True):
        assert target[i] is None
        target[i] = row

def physical(path):
    with ZipFile(path) as z:
        m = json.loads(z.read('manifest.json'))
        result = {k:m[k] for k in ('designId','candidateId','profileId','parts')}
        result['cells'] = [None]*m['cellCount']
        result['ports'] = [None]*m['portCount']
        result['entities'] = [None]*m['entityCount']
        result['blockEntities'] = [None]*m['blockEntityCount']
        result['traceData'] = {k:[None]*n for k,n in m['traceCounts'].items()}
        for s in m['sections']:
            if s['blocks']:
                origins = json.loads(z.read(s['origins']))
                states = section(z.read(s['blocks']))
                order = list(ordinals(s['cellOrder']))
                assert len(order) == len(origins['cells']) == len(states)
                for cell in origins['cells']:
                    i = order[cell['ordinal']]
                    p = cell['position']
                    xyz = [p & 15, (p>>8)&15, (p>>4)&15]
                    pos = {k:16*s['section'][k] + v for k,v in zip('xyz',xyz)}
                    block, state = states.pop(p)
                    sources = {k:origins['dictionary'][v] for k,v in cell['refs'].items()}
                    assert result['cells'][i] is None
                    result['cells'][i] = dict(part=s['partId'],pos=pos,block=block,state=state,owner=cell['owner'],sources=sources)
            for key in ('entities','ports','blockEntities'):
                if s[key]: table(s[key], result[key], z)
            for key, values in s['traceTables'].items(): table(values, result['traceData'][key], z)
        return result

def nonnull(value):
    if isinstance(value, dict): return {k:nonnull(v) for k,v in value.items() if v is not None}
    if isinstance(value, list): return [nonnull(v) for v in value]
    return value

expected = json.loads((base/'physical-extract.json').read_text(encoding='utf-8'))
assert nonnull(physical(project)) == expected
subprocess.run(launcher + [base/'CheckArchive.java', out, project, base/'hold-v1.rsbp',base/'relocate-v1.rsbp',
    base/'hold-v2.rsbp',base/'relocate-v2.rsbp',base/'space-v1.rsbp',base/'tail.rsbp'],check=True)
checks = json.loads((out/'checks.json').read_text(encoding='utf-8'))
assert checks == json.loads((base/'checks.json').read_text(encoding='utf-8'))

def encoded(z, name):
    az=z.getinfo(name)
    assert az.compress_type==ZIP_DEFLATED
    reader=z.fp
    reader.seek(az.header_offset)
    header=reader.read(30)
    assert header[:4]==b'PK\x03\x04'
    reader.seek(sum(struct.unpack('<HH',header[26:30])),1)
    return reader.read(az.compress_size)

def sections(z):
    header=json.loads(z.read('manifest.json'))
    assert header['formatVersion']==2
    result={}
    for s in header['sections']:
        key=s['partId']+'/'+','.join(str(s['section'][axis]) for axis in 'xyz')
        names=[s.get(k) for k in ('blocks','origins')]
        names.extend(s[k]['file'] for k in ('ports','entities','blockEntities') if s.get(k))
        names.extend(t['file'] for t in s.get('traceTables',{}).values())
        result[key]=[n for n in names if n]
    return result

changes={}
for mode, kind in [('state','blocks'), ('insert','blocks'), ('source','origins'), ('entity','entities'), ('blockEntity','block_entities'), ('port','ports'), ('swap','block_entities'), ('metadata',None), ('slotOrigin','traces'), ('entityOrigin','traces'), ('portOrigin','traces'), ('compiledTail','blocks')]:
    current=base/'tail.rsbp' if mode=='compiledTail' else out/(mode+'.rsbp')
    assert b'PK\x06\x06' in current.read_bytes()
    with ZipFile(project) as archive,ZipFile(current) as updated:
        assert archive.testzip() is None and updated.testzip() is None
        left=sections(archive);right=sections(updated)
        assert left.keys()==right.keys()
        unchanged, changed=[], []
        for key in left:
            assert len(left[key])==len(right[key])
            for x,y in zip(left[key],right[key],strict=True):
                if x==y and encoded(archive,x)==encoded(updated,y):
                    unchanged.append((key,x))
                else:
                    changed.append([key,x,y])
        assert all(k=='west/-2,-1,-2' for k,_,_ in changed), changed
        categories=[] if not kind else [kind]+(['origins'] if mode=='insert' else [])
        assert [y.split('/')[0] for k,x,y in changed]==categories,changed
        reachable={name for values in right.values() for name in values}
        assert reachable=={n.filename for n in updated.infolist() if not n.is_dir() and n.filename!='manifest.json'}
        changes[mode]={'unchangedCompressedEntries':len(set(x for _,x in unchanged)), 'unchangedReferences':len(unchanged), 'changedReferences': changed}
assert changes == json.loads((base/'compression.json').read_text(encoding='utf-8'))
(out/'compression.json').write_text(json.dumps(changes,ensure_ascii=False,indent=2),encoding='utf-8')

def call(*args):
    return json.loads(subprocess.check_output(main + list(args) + ['--json']))

a,b = base/'hold-v2.rsbp',base/'relocate-v2.rsbp'
assert call('diff',a,b) == checks['g18v2']
board = call('read',project,'--full')
assert all(board[key] == rows for key,rows in expected.items() if key != 'traceData')
assert all(board['metadata']['traceData'][key] == rows for key,rows in expected['traceData'].items())
legacy = call('read',base/'hold-v1.rsbp')
assert 'metadata.generation' in legacy['missingFields']
remote = call('read',out/'missing-other-section.rsbp','--part','west','--section','-2,-1,-2')
local = call('read',project,'--part','west','--section','-2,-1,-2')
assert local == remote
requests = [
    dict(jsonrpc='2.0',id=1,method='initialize',params={'protocolVersion':'2025-11-25'}),
    dict(jsonrpc='2.0',method='notifications/initialized'),
    dict(jsonrpc='2.0',id=2,method='tools/list'),
    dict(jsonrpc='2.0',id=3,method='tools/call',params=dict(name='blueprint_read',arguments=dict(
        blueprint=str(project),part='west',section='-2,-1,-2'))),
    dict(jsonrpc='2.0',id=4,method='tools/call',params=dict(name='design_diff',arguments=dict(
        parent=str(a),child=str(b)))),
]
raw = subprocess.check_output(main+['mcp'], input=''.join(json.dumps(row)+'\n' for row in requests),encoding='utf-8')
packets = [json.loads(line) for line in raw.splitlines()]
assert not any('error' in r for r in packets), packets
replies = {r['id']:r['result'] for r in packets}
assert {'blueprint_read','design_diff'} <= {r['name'] for r in replies[2]['tools']}
for k in (3,4): assert not replies[k]['isError'], replies[k]
assert nonnull(replies[3]['structuredContent']) == local
assert nonnull(replies[4]['structuredContent']) == checks['g18v2']
summary=dict(independentReader='PASS',cli='PASS',mcp='PASS',slot='0 -> 1',edits=list(checks['edits']),
    unchangedCompressedReferences=changes['compiledTail']['unchangedReferences'], sectionCount=len(checks['project']['sections']))
(out/'replay.json').write_text(json.dumps(summary,indent=2),encoding='utf-8')
print(out)
print(json.dumps(summary))
