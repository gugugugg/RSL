"""在相同外设接口上布局单机和整机。"""
from pathlib import Path
import sys
import subprocess
from collections import deque, defaultdict

ROOT = Path(__file__).resolve().parents[1]
for name in ('raster','rom','display','programs'):
    sys.path.insert(0,str(ROOT/name))
from fabric import Fabric, DIR, offset
from processor import graph

SIZES = {'u4':(40,55,40), 'u5':(46,58,46), 'u6':(52,67,61)}
DISPLAY_PINS = [f'{a}{i}' for a in 'xy' for i in range(5)] + ['color','all','write','present'] + [f'{a}{i}' for a in 'uv' for i in range(5)]


def anchors(machine, size):
    x,y,z = size
    screen_z = 3 if machine=='u5' else z-26
    return (x-1, y//2, 3), (x-1, y//2, screen_z)


def pads(machine, size):
    x,y,z = size
    m = z//2
    h = y//2
    p = {'reset':(0,h+2,m-3),'sample':(0,h+2,m-1),'commit':(0,h+2,m+1),'valid':(0,h+2,m+3)}
    rom, lcd = anchors(machine, size)
    if machine!='u5':
        for i in range(8):
            p[f'addr{i}'] = offset(rom,1,i)
        for i in range(16):
            p[f'rom{i}'] = offset(rom,1,i+8)
            p[f'key{i}'] = (0,h-2,m+7-i)
            p[f'led{i}'] = (0,h-4,m+7-i)
        p.update(halt=(0,h,m-3),input=(0,h,m-1),ack=(0,h,m+1))
        if machine=='u6':
            p['busy']=(0,h,m+3)
    else:
        for i in range(6):
            for j in range(7):
                p[f'arg{i}.{j}']=(0,h-2-(i//2)*2,m+7-j-9*(1-i%2))
        for j in range(4):
            p[f'cmd{j}']=(0,h,m-2-j)
        p.update(ready=(0,h,m+2),ack=(0,h,m+4))
    if machine!='u4':
        p.update({'screen.'+k:offset(lcd,1,j) for j,k in enumerate(DISPLAY_PINS)})
    return p


def declare(machine, size=None):
    f = Fabric(graph(machine))
    f.size = size or SIZES[machine]
    return f


def route(machine, folder, exe, shape=None, seed=241, py=3, effort=26):
    f = declare(machine,shape)
    print(machine, f.shape(),flush=True)
    folder = Path(folder).absolute()
    folder.mkdir(parents=True, exist_ok=True)
    f.save_network(folder/'grid.net',f.size,pads(machine,f.size))
    subprocess.run([str(Path(exe).absolute()),'grid.net','grid.map',str(seed),str(py),str(effort)],check=True,cwd=folder)
    f.load(folder/'grid.map')
    distances(f)
    return f


def distances(f):
    """核对每个扇出树到达的输入面、方向、实际中继器级数。"""
    arrival = {}
    renewed = f.renewals()
    cells = {q.center:q for q in f.cells}
    assert len(cells) == len(f.cells)
    wires = set(cells)
    edges = set()
    for q in f.cells:
        if q.kind in ('LATCH','MASK'):
            assert q.ports[0] == (q.direction^2) and q.ports[1]%2 != q.direction%2
        tree = defaultdict(list)
        for a,b in q.paths:
            ax,ay,az=a
            bx,by,bz=b
            d = DIR.index((bx-ax,bz-az))
            assert abs(ay-by)<=1
            for h in {ay,by}:
                e = (min(ax,bx),h,min(az,bz),d%2)
                assert e not in edges, e
                edges.add(e)
            if a == q.center and q.kind!='IN':
                assert d == q.direction and ay == by
            if b in cells:
                c = cells[b]
                j = c.ports.index(d^2) if c.kind!='OUT' else 0
                assert c.sources[j] == q.id
                if c.kind!='OUT':
                    assert ay == by
            else:
                assert b not in wires
                wires.add(b)
            tree[a].append(b)
        todo=deque([(q.center,0)])
        while todo:
            p,hops=todo.popleft()
            for u in tree.pop(p,[]):
                n=hops+int((p,u) in renewed)
                if u in cells:
                    arrival[q.id,cells[u].id]=n
                else:
                    todo.append((u,n))
        assert not tree
    for c in f.cells:
        for j in c.sources:
            assert (j,c.id) in arrival
    return arrival
