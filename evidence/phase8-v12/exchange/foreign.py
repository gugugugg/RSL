"""Small independent NBT producer/reader for A10. Uses no RSL code or libraries."""
import gzip
import io
import math
import struct

NUMBER = {1: 'b', 2: 'h', 3: 'i', 4: 'q', 5: 'f', 6: 'd'}
ARRAY = {7: 1, 11: 3, 12: 4}

def read(file):
    data = io.BytesIO(gzip.decompress(file.read_bytes()))
    def n(fmt):
        return struct.unpack('>' + fmt, data.read(struct.calcsize('>' + fmt)))[0]
    def text():
        return data.read(n('H')).decode()
    def get(tag):
        if tag in NUMBER:
            return n(NUMBER[tag])
        if tag == 8:
            return text()
        if tag == 10:
            result = {}
            while child := n('b'):
                key = text()
                result[key] = get(child)
            return result
        kind = n('b') if tag == 9 else ARRAY[tag]
        return [get(kind) for _ in range(n('i'))]
    assert n('b') == 10
    text()
    result = get(10)
    assert not data.read(1)
    return result

def produce(file, doc):
    def text(s):
        raw = s.encode()
        return struct.pack('>H', len(raw)) + raw
    def put(tag, v):
        if tag in NUMBER:
            return struct.pack('>' + NUMBER[tag], v)
        if tag == 8:
            return text(v)
        if tag == 10:
            return b''.join(bytes([t]) + text(k) + put(t, value) for k, (t, value) in v.items()) + bytes([0])
        sub, values = v if tag == 9 else (ARRAY[tag], v)
        return (bytes([sub]) if tag == 9 else b'') + struct.pack('>i', len(values)) + b''.join(put(sub, x) for x in values)
    file.write_bytes(gzip.compress(b'\x0a\0\0' + put(10, doc), mtime=0))

def vec(*args):
    return 10, {key: (3, value) for key, value in zip('xyz', args)}

def stack():
    return {'id': (8, 'minecraft:barrel'), 'Items': (9, (10, [
        {'Slot': (1, 22), 'id': (8, 'minecraft:amethyst_shard'), 'count': (3, 27)}
    ])), 'CustomName': (8, '"Forecourt"')}

def cart():
    return {'id': (8, 'minecraft:hopper_minecart'), 'Motion': (9, (6, [-0.375, 0.0, 0.125])),
            'Rotation': (9, (5, [90.0, 0.0])), 'Items': (9, (10, [
                {'Slot': (1, 3), 'id': (8, 'minecraft:kelp'), 'count': (3, 12)}
            ]))}

def fixture(file):
    palette = [{'Name': (8, 'minecraft:' + name)} for name in ('air', 'stone', 'glass', 'obsidian', 'barrel')]
    palette[-1]['Properties'] = 10, {'facing': (8, 'west'), 'open': (8, 'false')}
    if file.suffix == '.nbt':
        produce(file, {
            'DataVersion': (3, 4189), 'size': (9, (3, [6, 4, 3])), 'palette': (9, (10, palette)),
            'blocks': (9, (10, [
                {'state': (3, 4), 'pos': (9, (3, [1, 0, 2])), 'nbt': (10, stack())},
                {'state': (3, 2), 'pos': (9, (3, [5, 3, 1]))}
            ])), 'entities': (9, (10, [
                {'pos': (9, (6, [0.875, 1.0, 0.25])), 'blockPos': (9, (3, [0, 1, 0])), 'nbt': (10, cart())}
            ]))
        })
        return
    # The index 21 in a 3-bit palette straddles the two longs.
    stream = sum((4 if i == 21 else i % 4) << (3 * i) for i in range(36))
    words = [((stream >> shift) + 2**63) % 2**64 - 2**63 for shift in (0, 64)]
    bays = {}
    for name, origin, size in [('north.pier', (-9, -4, -2), (-9, 2, -2)), ('east.pier', (6, 2, -14), (9, -2, 2))]:
        tile = dict(stack(), x=(3, 3), y=(3, 1), z=(3, 0))
        bays[name] = 10, {
            'Position': vec(*origin), 'Size': vec(*size), 'BlockStatePalette': (9, (10, palette)),
            'BlockStates': (12, words), 'Entities': (9, (10, [dict(cart(), Pos=(9, (6, [0.5, 1.0, 0.5])))])),
            'TileEntities': (9, (10, [tile])), 'PendingBlockTicks': (9, (10, [{'Time': (3, 12)}]))
        }
    produce(file, {'Version': (3, 6), 'SubVersion': (3, 1), 'MinecraftDataVersion': (3, 4189),
                   'Regions': (10, bays), 'Metadata': (10, {'Name': (8, 'Two independent piers')})})

def unpack(region):
    width = max(2, (len(region['BlockStatePalette']) - 1).bit_length())
    stream = sum((word % 2**64) << (64 * i) for i, word in enumerate(region['BlockStates']))
    for i in range(abs(math.prod(region['Size'].values()))):
        index = stream >> (width * i) & ((1 << width) - 1)
        entry = region['BlockStatePalette'][index]
        yield entry.get('id', entry.get('Name'))

def objects(doc):
    if 'Regions' in doc:
        for region in doc['Regions'].values():
            yield from region['TileEntities']
            yield from region['Entities']
    else:
        for block in doc['blocks'] + doc['entities']:
            if 'nbt' in block:
                yield block['nbt']
