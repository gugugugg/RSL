"""R16。所有运算、存储和握手展开为一位门和锁存器，ROM 走外部引脚。"""
from net import Net


def bus(g, name, width, reg=False):
    return [(g.reg if reg else g.input)(name + str(k)) for k in range(width)]


def publish(g, name, signals):
    for j, q in enumerate(signals):
        g.output(name + str(j), q)


def select(g, e, ts, fs):
    return [g.mux(e, t, f) for t, f in zip(ts, fs, strict=True)]


def decoded(g, bits):
    if not bits:
        return [g.const(1)]
    if len(bits) == 1:
        return [~bits[0], bits[0]]
    k = len(bits) // 2
    low, high = decoded(g, bits[:k]), decoded(g, bits[k:])
    return [~g.either(~a, ~b) for b in high for a in low]


def update(regs, data, enable):
    for bit, value in zip(regs, data, strict=True):
        bit.write(value, enable)


def adder(g, a, b, sub):
    """分段超前进位。减法时补反并置初始进位，最终进位取反得到借位。"""
    rhs = [x ^ sub for x in b]
    prop = [x ^ y for x, y in zip(a, rhs)]
    gen = [x & y for x, y in zip(a, rhs)]
    def combine(l, r):
        return (r[0] | (r[1] & l[0]), r[1] & l[1])
    pairs = list(zip(gen, prop))
    stride = 1
    while stride < len(a):
        for j in range(2 * stride - 1, len(a), 2 * stride):
            pairs[j] = combine(pairs[j-stride], pairs[j])
        stride *= 2
    stride //= 4
    while stride:
        for j in range(3 * stride - 1, len(a), 2 * stride):
            pairs[j] = combine(pairs[j-stride], pairs[j])
        stride //= 2
    cs = [sub] + [g0 | (p0 & sub) for g0, p0 in pairs]
    return [p ^ c for p, c in zip(prop, cs)], cs[-1] ^ sub


def make_cpu(g, graphics=None, debug=False):
    pc, a, x = (bus(g, name, n, True) for name, n in [('pc',8),('a',16),('x',4)])
    carry = g.reg('carry')
    memory = [bus(g, f'r{i}.', 16, True) for i in range(16)]
    panel = bus(g, 'lamp', 16, True)
    consumed = g.reg('consumed')
    key, valid = bus(g, 'key', 16), g.input('valid')
    rom = bus(g, 'rom', 16)
    publish(g, 'addr', pc)
    publish(g, 'led', panel)
    op = decoded(g, rom[11:])
    port = decoded(g, rom[:3])
    if graphics:
        coords = [bus(g, f'arg{i}.', 7, True) for i in range(6)]
        ready, pins = graphics(g, coords, a[:4], op[27] & port[7])
        for pin, q in pins.items():
            g.output('screen.' + pin, q)
        g.output('busy', ~ready)
    else:
        ready = g.const(1)
    waiting = op[26] & ready
    advance = g.inhibit(g.inhibit(ready, op[0]), waiting & (~valid | consumed))
    consumed.d = valid & (consumed | waiting)
    g.output('halt', op[0] & ready)
    g.output('input', waiting)
    g.output('ack', consumed)
    emit = advance & op[27]
    update(panel, a, emit & port[0])
    if graphics:
        for j, arg in enumerate(coords):
            update(arg, a[:7], emit & port[j+1])

    zero = ~g.either(*a)
    branch = g.either(op[19], zero & op[20], ~zero & op[21],
                      a[15] & op[22], ~a[15] & op[23], carry & op[24], ~carry & op[25])
    nxt_pc = [~pc[0]] + [pc[j] ^ g.all(*pc[:j]) for j in range(1, 8)]
    update(pc, select(g, branch, rom[:8], nxt_pc), advance)

    index = select(g, op[5] | op[6], x, rom[:4])
    row = decoded(g, index)
    do_write = (op[4] | op[6]) & advance
    for r, enable in zip(memory, row):
        update(r, a, do_write & enable)
    update(x, a[:4], op[7] & advance)
    operand = [g.either(*(r[j] & en for r, en in zip(memory, row))) for j in range(16)]
    imm = rom[:11] + [rom[10]] * 5
    b = select(g, op[11] | op[15], imm, operand)
    sums, flag = adder(g, a, b, op[10])
    arithmetic = g.either(op[9], op[10], op[11])
    carry.write(g.either(arithmetic & flag, op[17] & a[15], op[18] & a[0]),
                advance & g.either(arithmetic, op[17], op[18]))
    cases = [
        (op[1], imm), (op[2], a[:8]+rom[:8]), (op[3] | op[5], operand),
        (op[8], x + [0]*12), (arithmetic, sums), (op[12] | op[15], [s & t for s,t in zip(a,b)]),
        (op[13], [s | t for s,t in zip(a,b)]), (op[14], [s ^ t for s,t in zip(a,b)]),
        (op[16], [~s for s in a]), (op[17], [0]+a[:-1]), (op[18], a[1:]+[0]), (op[26], key)]
    result = [g.either(*(en & data[j] for en, data in cases)) for j in range(16)]
    update(a, result, advance & g.either(*(en for en,_ in cases)))
    if debug:
        for name, signals in [('acc',a),('index',x),('value',operand)]:
            publish(g, name, signals)
        g.output('c', carry)
        g.output('go', advance)
        g.output('store', do_write)
        g.output('out', emit)
    return g


def standalone_gpu(g, graphics):
    # 操作员先设引脚，然后置提交杆。一次高电平只接受一条命令。
    coords = [bus(g, f'arg{i}.', 7) for i in range(6)]
    cmd, valid = bus(g, 'cmd', 4), g.input('valid')
    consumed = g.reg('consumed')
    ready, pins = graphics(g, coords, cmd, valid & ~consumed)
    consumed.d = valid & (consumed | ready)
    g.output('ready', ready)
    g.output('ack', consumed)
    for pin, q in pins.items():
        g.output('screen.' + pin, q)
    return g


def graph(machine, debug=False):
    g = Net()
    if machine == 'u4':
        return make_cpu(g, debug=debug)
    from raster import build
    if machine == 'u5':
        return standalone_gpu(g, build)
    if machine == 'u6':
        return make_cpu(g, build, debug=debug)
    raise ValueError(machine)
