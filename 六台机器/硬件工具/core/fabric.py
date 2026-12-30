"""R16 红石实现。6×3×6 格点，线段末端用中继器隔离。"""
from dataclasses import dataclass
from collections import Counter
import gzip

DIR = [(1,0),(0,1),(-1,0),(0,-1)]
FACE = ['east','south','west','north']
DUST = 'minecraft:redstone_wire'
SUPPORT = 'minecraft:light_gray_concrete'
BODY = 'minecraft:gray_concrete'
LAMP = 'minecraft:redstone_lamp'


def offset(point, d, n=1, rise=0):
    x, y, z = point
    dx, dz = DIR[d]
    return (x + dx*n, y + rise, z + dz*n)


def pos(cell):
    x, y, z = cell
    return (6*x, 3*y, 6*z)


def repeater(direction, ticks=1):
    return f'minecraft:repeater[facing={FACE[direction^2]},delay={ticks}]'


def wall(direction):
    return f'minecraft:redstone_wall_torch[facing={FACE[direction]}]'


def lever(direction, on=False):
    return f'minecraft:lever[face=wall,facing={FACE[direction]},powered={str(bool(on)).lower()}]'


def place(world, point, state):
    if point in world and world[point] != state:
        raise ValueError(f'冲突 {point}: {world[point]} 和 {state}')
    world[point] = state


def mount(world, p, item, floor=SUPPORT):
    place(world, p, item)
    place(world, offset(p, 0, 0, -1), floor)


def paste(world, more, origin=(0,0,0)):
    ox, oy, oz = origin
    for (x,y,z), state in more.items():
        place(world, (ox+x,oy+y,oz+z), state)


def save_sparse(world, path):
    with (gzip.open if str(path).endswith('.gz') else open)(path, 'wt', encoding='utf-8', newline='\n') as f:
        for (x, y, z), state in world.items():
            f.write(f'{x} {y} {z} {state}\n')


def segment(world, a, b, kind='WIRE', refresh=True):
    """a,b 都是格点坐标。不放首末格，放中间 5 格。"""
    x,y,z = a
    u,v,w = b
    d = DIR.index((u-x, w-z))
    dy = v-y
    assert abs(dy) <= 1 and (not dy or kind == 'WIRE')
    origin = pos(a)
    for i in range(1,6):
        p = offset(origin, d, i, min(3,i-1)*dy)
        if i == 1 and kind == 'NOR':
            place(world, p, wall(d))
        else:
            mount(world, p, repeater(d) if refresh and i == 5 else DUST)


def device(world, center, kind, direction):
    p = pos(center)
    if kind == 'NOR':
        place(world, p, BODY)
    elif kind == 'ONE':
        place(world, p, 'minecraft:redstone_block')
    elif kind == 'ZERO':
        place(world, p, 'minecraft:coal_block')
    elif kind == 'MASK':
        mount(world, p, f'minecraft:comparator[facing={FACE[direction^2]},mode=subtract]', 'minecraft:cyan_concrete')
    elif kind == 'LATCH':
        mount(world, p, repeater(direction), 'minecraft:blue_concrete')
    elif kind == 'OR':
        mount(world, p, DUST, 'minecraft:orange_concrete')
    elif kind in ('IN','OUT','WIRE'):
        mount(world, p, DUST)
    else:
        raise ValueError(kind)


@dataclass
class Cell:
    id: int
    name: str
    kind: str
    sources: tuple
    center: tuple = None
    direction: int = 0
    ports: tuple = ()
    paths: list = None


class Fabric:
    def __init__(self, g):
        # 主锁只在采样脉冲且写使能有效时打开，副锁在另一相位统一提交。
        # 复位同步写零，不依赖放置时各锁的默认状态。
        sample, commit, reset = [g.input(n) for n in ('sample', 'commit', 'reset')]
        masters, lock_b = {}, ~commit
        for i in list(g.names_reg):
            enable = g.en[i] | reset
            lock_a = ~g.inhibit(sample, ~enable)
            masters[i] = (g.inhibit(g.next[i], reset).id, lock_a.id)
        self.cells = []
        self.compact = True
        self.pads = {}
        self.by_name = {}
        self.g = g
        def add(name, kind, src):
            c = Cell(len(self.cells), name, kind, tuple(src))
            self.cells.append(c)
            self.by_name[name] = c
            if kind in ('IN','OUT'):
                self.pads[name] = c
            return c.id
        used = {}
        def visit(i):
            if i in used:
                return used[i]
            kind, args = g.cells[i]
            if kind == 'REG':
                k = add(g.names_reg[i], 'LATCH', ())
                used[i] = k
                return k
            j = add(g.names_in.get(i, f'net{i}'), kind, [visit(t) for t in args])
            used[i] = j
            return j
        for i in masters:
            visit(i)
        for i, pair in masters.items():
            a = add('m:' + g.names_reg[i], 'LATCH', [visit(q) for q in pair])
            self.cells[used[i]].sources = (a, visit(lock_b.id))
        for name, q in g.outputs.items():
            add(name, 'OUT', [visit(q.id)])

    def shape(self):
        return Counter(cell.kind for cell in self.cells)

    def save_network(self, path, shape, pins):
        self.size = tuple(shape)
        if set(self.pads) != set(pins):
            raise ValueError(set(self.pads).symmetric_difference(pins))
        with open(path, 'w', encoding='ascii') as f:
            print(*shape, len(self.cells), file=f)
            for c in self.cells:
                center = pins.get(c.name, (-1,-1,-1))
                print(c.kind, *center, len(c.sources), *c.sources, file=f)

    def load(self, path):
        with (gzip.open if str(path).endswith('.gz') else open)(path, 'rt', encoding='ascii') as f:
            x,y,z,n = map(int, next(f).split())
            self.size = (x,y,z)
            assert n == len(self.cells)
            def unpack(i):
                return (i%x, i//(x*z), i//x%z)
            for c in self.cells:
                t = list(map(int,next(f).split()))
                assert t[0] == c.id and t[3] == len(c.sources)
                c.center, c.direction = unpack(t[1]), t[2]
                c.ports = tuple(t[4:4+t[3]])
                edges = t[5+t[3]:]
                assert len(edges) == 2*t[4+t[3]]
                c.paths = [(unpack(u),unpack(v)) for u,v in zip(edges[::2],edges[1::2])]
        return self

    def point(self, name):
        return pos(self.by_name[name].center)

    def probe(self, name):
        c = self.by_name[name]
        return offset(pos(c.center), c.direction) if c.kind == 'NOR' else pos(c.center)

    def renewals(self):
        # 12 格以内可共用中继器。分支树从源端起隔段补强，门输入保留隔离二极管。
        if not self.compact:
            return {(a,b) for q in self.cells for a,b in q.paths}
        centers = {q.center for q in self.cells}
        kept = set()
        for c in self.cells:
            tree = {}
            for a,b in c.paths:
                tree.setdefault(a, []).append(b)
            todo = [(c.center, 0)]
            while todo:
                a, k = todo.pop()
                for b in tree.get(a,[]):
                    if k or b in centers:
                        kept.add((a,b))
                    todo.append((b,k^1))
        return kept

    def draw(self):
        world, centers = {}, {}
        renewed = self.renewals()
        for c in self.cells:
            if c.center in centers:
                raise ValueError('芯片位置冲突')
            centers[c.center] = c
            device(world, c.center, c.kind, c.direction)
        for cell in self.cells:
            for a,b in cell.paths:
                if b not in centers:
                    device(world, b, 'WIRE', 0)
                segment(world, a, b, centers[a].kind if a in centers and centers[a].kind != 'IN' else 'WIRE', (a,b) in renewed)
        return world
