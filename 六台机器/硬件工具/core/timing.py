"""用实际走线求两相时钟保守间隔。单位为游戏刻。"""
from functools import lru_cache
from layout import distances


def timing(f):
    hops = distances(f)
    def delay(q, pin):
        return 2*hops[q.sources[pin],q.id]
    gate = {'OR':0, 'MASK':2, 'NOR':2, 'OUT':0}
    @lru_cache(None)
    def path(i, source):
        q=f.cells[i]
        if q.name == source:
            return 0
        if q.kind == 'IN':
            # 地址到 ROM 数据最坏传播，含高低位译码、交叉阵列和回程。
            if q.name.startswith('rom') and source=='feedback':
                return 84 + max(path(f.by_name[f'addr{b}'].id, source) for b in range(8))
            return -100000
        if q.kind == 'LATCH':
            if source=='feedback' and not q.name.startswith('m:'):
                return path(q.id,'commit') + 2
            if source=='sample' and q.name.startswith('m:'):
                return path(q.sources[1],source)+delay(q,1)
            if source=='commit' and not q.name.startswith('m:'):
                return path(q.sources[1],source)+delay(q,1)
            return -100000
        if not q.sources:
            return -100000
        return max(path(s,source)+delay(q,j) for j,s in enumerate(q.sources)) + gate[q.kind]

    masters = [q for q in f.cells if q.kind=='LATCH' and q.name.startswith('m:')]
    slaves = [q for q in f.cells if q.kind=='LATCH' and not q.name.startswith('m:')]
    open_a = [path(q.id,'sample') for q in masters]
    open_b = [path(q.id,'commit') for q in slaves]
    assert min(*open_a,*open_b)>0
    settle_a = max(path(q.sources[0],'sample')+2+delay(q,0)-path(q.id,'commit') for q in slaves)
    settle_b = max(path(s,'feedback')+delay(q,j)-path(q.id,'sample') for q in masters for j,s in enumerate(q.sources))
    outputs = max(path(q.id,'feedback') for q in f.cells if q.kind=='OUT')
    screen = [path(q.id,'feedback') for q in f.cells if q.name.startswith('screen.')]
    # 允许 20gt 石按钮脉冲及两个门级余量。开窗期间前一级必须完整关闭。
    gap = max(32, max(open_a)+24-min(open_b),settle_a)+16
    rest = max(32, max(open_b)+24-min(open_a), settle_b, outputs, max(screen,default=-1000)+220) + 36
    return dict(sample_min=min(open_a),sample_max=max(open_a),commit_min=min(open_b),commit_max=max(open_b),
                capture=settle_a,feedback=settle_b,outputs=outputs,screen=max(screen,default=None),
                gap=gap,rest=rest,period=gap+rest)
