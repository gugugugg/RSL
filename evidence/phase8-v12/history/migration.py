"""Check a migrated archive against a changed inventory in a private second copy of a test world."""
from pathlib import Path
import re
import shutil
import struct
import zlib
from kit import Kit, ROOT, read, save, parser


def change_stack(world, log):
    # This fixture is a closed test world's single-stack barrel at (-39, 91, 36).
    # Change only its count integer. Retain both compressed chunks for independent inspection.
    region = world / 'dimensions/minecraft/overworld/region/r.-1.0.mca'
    data = bytearray(region.read_bytes())
    offset = (29+2*32)*4
    first = int.from_bytes(data[offset:offset+3],'big')*4096
    end = first + data[offset+3]*4096
    assert first and data[first+4]==2
    payload = data[first+5:first+4+int.from_bytes(data[first:first+4],'big')]
    content = zlib.decompress(payload)
    marker = (b'\x03\x00\x01x'+struct.pack('>i',-39)+b'\x03\x00\x01y'+struct.pack('>i',91)+
              b'\x09\x00\x05Items\x0a\x00\x00\x00\x01\x03\x00\x05count')
    suffix = (b'\x01\x00\x04Slot\x00\x08\x00\x02id\x00\x1aminecraft:prismarine_shard'+
              b'\x00\x03\x00\x01z'+struct.pack('>i',36)+b'\x08\x00\x02id\x00\x10minecraft:barrel')
    occurrences = list(re.finditer(re.escape(marker)+b'(.{4})'+re.escape(suffix),content,re.S))
    assert len(occurrences)==1
    row = occurrences[0]
    at = row.start(1)
    before = int.from_bytes(row.group(1),'big')
    after = 9 if before!=9 else 8
    changed = content[:at]+struct.pack('>i',after)+content[at+4:]
    encoded = zlib.compress(changed)
    assert first+5+len(encoded)<=end
    data[first:first+4]=struct.pack('>i',1+len(encoded))
    data[first+5:end]=encoded+bytes(end-first-5-len(encoded))
    region.write_bytes(data)
    (log/'before.nbt.zlib').write_bytes(payload)
    (log/'after.nbt.zlib').write_bytes(encoded)
    assert zlib.decompress(region.read_bytes()[first+5:first+5+len(encoded)])==changed
    return dict(position=[-39,91,36],slot=0,holder='minecraft:barrel',item='minecraft:prismarine_shard',
                before=before,after=after,nbtByteOffset=at,region=region.name)


def summarize(directory,stack):
    logs=directory/'logs'
    baseline=read(logs/'original.json')
    view=read(logs/'migrated.json')
    restore=read(logs/'restore.json')
    moved=directory/'transferred'/baseline['runId']
    revision=read(moved/'report.json')['worldRevision']
    assert view['trials']==baseline['trials'] and view['seed']==baseline['seed']
    assert restore['level']=='L1' and restore['reason']=='WORLD_BASELINE_CHANGED'
    changes=[v for v in restore['missing'] if v.startswith('CHANGED ')]
    assert len(changes)==1 and stack['region'] in changes[0]
    assert 'REQUIRED '+revision in restore['missing']
    before=zlib.decompress((logs/'before.nbt.zlib').read_bytes())
    after=zlib.decompress((logs/'after.nbt.zlib').read_bytes())
    offset=stack['nbtByteOffset']
    assert before[:offset]==after[:offset] and before[offset+4:]==after[offset+4:]
    for data,field in [(before,'before'),(after,'after')]:
        assert int.from_bytes(data[offset:offset+4],'big')==stack[field]
    save(directory/'migration.json',dict(inventory=stack,worldSeed=view['seed'],runId=view['runId'],
         originalRevision=revision,unchangedBoundary=view['trials'],moved=moved.name,level=restore['level'],
         reason=restore['reason'],missing=restore['missing']))


def main():
    options = parser()
    options.add_argument('--scan',required=True,help='directory name of a completed private scan.py run')
    args=options.parse_args()
    k=Kit(args)
    assert Path(args.scan).name==args.scan and args.scan not in ('','.','..')
    parent=(k.root.parent/args.scan).resolve()
    assert parent.parent==k.root.parent.resolve() and (parent/'logs/scan.json').is_file()
    original=Path(read(parent/'logs/east2.json')['report']).resolve().parent
    assert original.is_relative_to(parent)
    moved=k.root/'transferred'/original.name
    moved.mkdir(parents=True)
    for name in ('history.rsev','report.json','scenario.json','candidate.rsbp','profile.json'):
        shutil.copy2(original/name,moved/name)
    source=Path(read(moved/'scenario.json')['conditions']['world']['source']).resolve()
    assert source==parent/'winch'/'quarry' and source.is_dir()
    old=k.root/'original'
    other=k.root/'revision'
    shutil.copytree(source,other)
    stack=change_stack(other,k.logs)
    k.command('original','history','show',original,'--at','10','--phase','post')
    source.rename(old)
    try:
        other.rename(source)
        try:
            k.command('migrated','history','show',moved/'history.rsev','--at','10','--phase','post')
            k.command('restore','history','restore',moved,'--at','10','--offline',native=True)
            summarize(k.root,stack)
        finally:
            source.rename(other)
    finally:
        old.rename(source)


if __name__=='__main__':
    main()
