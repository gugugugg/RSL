"""一位逻辑网表。信号只表示红石电平。生成时化简常量及重复子式。"""
from collections import Counter
from functools import reduce


class Signal:
    __slots__ = ('g', 'id')
    def __init__(self, graph, index):
        self.g, self.id = graph, index

    def __bool__(self):
        raise TypeError('硬件电平要用 & | ^ ~ 或 g.mux 组合')

    def __invert__(self):
        return self.g.neg(self)

    def __or__(self, other):
        return self.g.either(self, other)

    def __and__(self, other):
        return self.g.both(self, other)

    def __xor__(self, other):
        return self.g.different(self, other)

    __rand__ = __and__
    __ror__ = __or__
    __rxor__ = __xor__

    @property
    def d(self):
        return self.g.next[self.id]

    @d.setter
    def d(self, value):
        self.write(value)

    def write(self, value, enable=1):
        graph = self.g
        if self.id not in graph.names_reg or self.id in graph.next:
            raise ValueError(f'非寄存器或有多个写入端 {self}')
        graph.next[self.id] = graph.signal(value)
        graph.en[self.id] = graph.signal(enable)

    def __repr__(self):
        return self.g.names_reg.get(self.id) or self.g.names_in.get(self.id) or f'q{self.id}'


class Net:
    """按拓扑顺序生成 OR、NOR、抑制门和同步寄存器。"""
    def __init__(self):
        self.cells, self.signals, self.cache, self.complement = [], [], {}, {}
        self.inputs, self.outputs, self.regs = {}, {}, {}
        self.names_in, self.names_reg, self.next, self.en = {}, {}, {}, {}
        self._new('ZERO')
        self._new('ONE')
        self.complement[0] = 1
        self.complement[1] = 0

    def _new(self, kind, args=()):
        i = len(self.cells)
        self.cells.append((kind, tuple(args)))
        self.signals.append(Signal(self, i))
        return self.signals[-1]

    def _cell(self, kind, args):
        key = (kind, tuple(args))
        if key not in self.cache:
            self.cache[key] = self._new(*key)
        return self.cache[key]

    def const(self, value):
        if value not in (0, 1):
            raise ValueError(value)
        return self.signals[int(value)]

    def signal(self, value):
        if isinstance(value, Signal):
            if value.g is not self:
                raise ValueError('跨网表')
            return value
        return self.const(value)

    def input(self, name):
        if name in self.inputs:
            raise ValueError('重复输入 ' + name)
        q = self._new('IN')
        self.names_in[q.id] = name
        self.inputs[name] = q
        return q

    def output(self, name, value):
        if name in self.outputs:
            raise ValueError('重复输出 ' + name)
        self.outputs[name] = self.signal(value)

    def reg(self, name):
        if name in self.regs:
            raise ValueError('重复寄存器 ' + name)
        q = self._new('REG')
        self.names_reg[q.id] = name
        self.regs[name] = q
        return q

    def neg(self, x):
        i = self.signal(x).id
        if i not in self.complement:
            kind, args = self.cells[i]
            if kind in ('OR','NOR') and len(args) > 1:
                j = self._cell('NOR' if kind == 'OR' else 'OR', args).id
            else:
                j = self._cell('NOR', (i,)).id
            self.complement[i] = j
            self.complement[j] = i
        return self.signals[self.complement[i]]

    def either(self, *xs):
        args = {self.signal(x).id for x in xs}
        args.discard(0)
        if 1 in args or any(self.complement.get(i) in args for i in args):
            return self.const(1)
        if not args:
            return self.const(0)
        if len(args) == 1:
            return self.signals[next(iter(args))]
        if len(args) <= 3:
            return self._cell('OR', sorted(args))
        ids = sorted(args)
        groups = [(self.signals[j] for j in ids[k:k+3]) for k in range(0, len(ids), 3)]
        return self.either(*(self.either(*group) for group in groups))

    def inhibit(self, data, block):
        a, b = self.signal(data), self.signal(block)
        if a.id == 0 or b.id == 1 or a is b:
            return self.const(0)
        if b.id == 0 or self.complement.get(b.id) == a.id:
            return a
        if a.id == 1:
            return self.neg(b)
        return self._cell('MASK', (a.id, b.id))

    def both(self, x, y):
        a, b = self.signal(x), self.signal(y)
        if a is b or b.id == 1:
            return a
        if a.id == 1:
            return b
        if a.id == 0 or b.id == 0 or self.complement.get(a.id) == b.id:
            return self.const(0)
        if self.cells[a.id][0] == 'NOR':
            a, b = b, a
        if self.cells[b.id][0] == 'NOR' or self.complement.get(b.id) is not None:
            return self.inhibit(a, ~b)
        return self.inhibit(b, ~a)

    def different(self, x, y):
        a, b = self.signal(x), self.signal(y)
        return self.either(self.inhibit(a, b), self.inhibit(b, a))

    def mux(self, sel, iftrue, iffalse):
        s, t, f = self.signal(sel), self.signal(iftrue), self.signal(iffalse)
        if t is f:
            return t
        if t is s:
            return self.either(s, f)
        if f is s:
            return self.both(s, t)
        return self.either(self.inhibit(t, ~s), self.inhibit(f, s))

    def all(self, *xs):
        return self.neg(self.either(*(self.neg(x) for x in xs)))

    def reachable(self, include_registers=True):
        pending = [q.id for q in self.outputs.values()]
        if include_registers:
            pending.extend(self.names_reg)
        live = set()
        while pending:
            i = pending.pop()
            if i in live:
                continue
            live.add(i)
            kind, args = self.cells[i]
            pending.extend(args)
            if kind == 'REG':
                if i not in self.next:
                    raise ValueError(f'未连寄存器 {self.names_reg[i]}')
                pending.extend((self.next[i].id, self.en[i].id))
        return sorted(live)

    def summary(self):
        return dict(Counter(self.cells[i][0] for i in self.reachable()))

    def sim(self):
        return Simulation(self)


class Simulation:
    """逐周期对同一网表的组合逻辑求值，所有锁存器同一边沿提交。"""
    def __init__(self, g):
        self.g = g
        self.regs, self.state = list(g.names_reg), [0] * len(g.regs)
        self.index = {i:n for n,i in enumerate(self.regs)}
        lines = ['def evaluate(ins, mem):']
        for i in g.reachable():
            kind, args = g.cells[i]
            if kind == 'IN':
                expr = f'(int(ins.get({g.names_in[i]!r},0)) & 1)'
            elif kind == 'REG':
                expr = f'mem[{self.index[i]}]'
            elif kind in ('ZERO','ONE'):
                expr = str(i)
            elif kind == 'MASK':
                expr = f'q{args[0]} & (1^q{args[1]})'
            elif kind in ('OR','NOR'):
                expr = '|'.join(f'q{j}' for j in args)
                if kind == 'NOR':
                    expr = f'1 ^ ({expr})'
            else:
                raise ValueError(kind)
            lines.append(f'    q{i} = {expr}')
        outs = ','.join(f'{name!r}:q{q.id}' for name, q in g.outputs.items())
        regs = ','.join(f'q{g.next[i].id} if q{g.en[i].id} else q{i}' for i in self.regs)
        lines.append('    return {' + outs + '}, [' + regs + ']')
        scope = {}
        exec(compile('\n'.join(lines), '<电路>', 'exec'), scope)
        self.evaluate = scope['evaluate']

    def clear(self):
        self.state[:] = [0] * len(self.state)

    def registers(self):
        return dict(zip(self.g.regs, self.state))

    def peek(self, inputs):
        return self.evaluate(inputs, self.state)[0]

    def advance(self, inputs):
        prev, self.state = self.evaluate(inputs, self.state)
        return prev

    def step(self, inputs):
        self.advance(inputs)
        return self.peek(inputs)
