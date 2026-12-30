"""Exercise the shipped hex files against independent arithmetic and screen expectations."""
from collections import defaultdict, deque
from itertools import permutations, product
from math import isqrt
from pathlib import Path
from random import Random

from assembler import assemble, hex_text
from cpu import CPU
from screen import Screen

ROOT = Path(__file__).resolve().parent
MASK = 65535
ALL = 0xffffffff


def image(name):
    source = (ROOT / (name + ".asm")).read_text(encoding="utf-8-sig")
    text = (ROOT / (name + ".hex")).read_text(encoding="ascii")
    assert text == hex_text(assemble(source)), name
    return [int(s, 16) for s in text.splitlines()]


def execute(rom, words):
    cpu = CPU(rom)
    cpu.run(words)
    assert cpu.halted and len(cpu.inputs) == len(words)
    return cpu, [value for port, value in cpu.outputs if port == 0]


def check_cpu():
    cpu = CPU(image("probe"))
    seen, taken = set(), defaultdict(set)
    while not cpu.halted:
        pc = cpu.PC
        op = cpu.rom[pc] >> 11
        seen.add(op)
        cpu.step(0x1234 if cpu.waiting else None)
        if 20 <= op <= 25:
            taken[op].add(cpu.PC != pc + 1)
    assert seen == set(range(29)) and all(len(taken[op]) == 2 for op in range(20, 26))
    assert cpu.outputs == [(0, 7), (0, 0x92cb), (0, 0x7fff)]
    assert cpu.ram[:4] == [0x1234, 0x80ff, 0x34, 0x92cb] and cpu.ram[15] == 0x92cb
    cpu.reset()
    assert cpu.waiting and not any(cpu.ram) and cpu.steps == 0
    print("probe    29 opcodes, 6 branches taken and not taken")

    fib, sort, muldiv = map(image, ("fib", "sort", "muldiv"))
    seq = [0, 1]
    for n in range(31):
        _, out = execute(fib, [n])
        assert out == seq[:n], n
        seq.append((seq[-1] + seq[-2]) & MASK)
    rng = Random(3226)
    for _ in range(300):
        n = rng.randrange(13)
        data = [rng.choice([rng.randint(-32768, 32767), -32768, -1, 0, 1, 32767]) for i in range(n)]
        cpu, out = execute(sort, [n, *data])
        assert cpu.ram[4:4+n] == out == [x & MASK for x in sorted(data)], data
    edges = [0, 1, 2, 255, 256, 32767, 32768, 65534, 65535]
    pairs = list(product(edges, repeat=2))
    pairs += [(rng.randrange(65536), rng.randrange(65536)) for _ in range(500 - len(pairs))]
    for a, b in pairs:
        cpu, out = execute(muldiv, [a, b])
        if b:
            assert out == [a*b & MASK, a//b, a%b] == [cpu.ram[i] for i in (4, 5, 2)], (a, b)
        else:
            assert out == [0, 0xe001] and cpu.ram[15] == 0xe001
    print("U4       fib 31 counts, sort 300 lists, muldiv 500 pairs")


def calc_frame(value, error):
    rows = [0] * 32
    for y in range(1, 9):
        if error:
            rows[y] = (1 << y) | (1 << (9 - y))
        elif y in (4, 5):
            rows[y] = 0x1fe
        elif value >= 0:
            rows[y] = 0x30
    rows[27] = rows[28] = 0x7f7f7f7f
    bits = error or abs(value)
    columns = sum(1 << (30 - 2*i) for i in range(16) if bits & (1 << i))
    rows[12:25] = [columns] * 13
    return tuple(rows)


def check_calc():
    screen = Screen()
    cpu = CPU(image("calc"), screen)
    edges = [-32768, -32767, -255, -7, -1, 0, 1, 3, 7, 256, 32767]
    cases = []
    for a, b in product(edges, repeat=2):
        cases.extend([([1, a, b], a+b, 0), ([2, a, b], a-b, 0), ([3, a, b], a*b, 0)])
        quotient = (abs(a)//abs(b)) * (-1 if a*b < 0 else 1) if b else 0
        cases.append(([4, a, b], quotient, int(b == 0)))
    roots = {0, 1, 32767, -1, -32768} | {n*n+d for n in range(1, 182) for d in (-1, 0, 1)}
    for n in sorted(roots):
        cases.append(([5, n], isqrt(max(n, 0)), 2 if n < 0 else 0))
    cases.extend([([1, 8, 1], 9, 0), ([10, 0], 0, 1), ([11], 3, 0), ([9, -8], -24, 0),
                  ([11], 0, 2), ([8, 1], -25, 0), ([99], 0, 3), ([7, 28], 3, 0),
                  ([10, 2], 1, 0)])
    last = 0
    for i, (words, value, error) in enumerate(cases, 1):
        signed = (value + 32768) % 65536 - 32768
        if not error:
            last = value & MASK
        cpu.run(words)
        assert cpu.waiting and cpu.ram[14:] == [error, last], words
        assert cpu.out == (0xe000 + error if error else last), words
        assert len(screen.frames) == i and screen.front == calc_frame(signed, error), words
    cpu.run([0])
    assert cpu.out == 0 and cpu.ram[14:] == [0, 0] and not any(screen.front)
    cpu.run([7, 12, 6])
    assert cpu.halted and cpu.out == 12 and screen.front == calc_frame(12, 0)
    print(f"calc     {len(cases)} calculations/errors, clear, reuse, halt; all frames matched")


def bar_frame(values, suffix, done=False):
    mark = sum(7 << (4*i) for i in range(suffix, len(values)))
    if done:
        mark = (1 << (4*len(values)-1)) - 1
    rows = [mark, mark] + [0] * 30
    for i, value in enumerate(values):
        for y in range(31-value, 32):
            rows[y] |= 7 << (4*i)
    return tuple(rows)


def check_bars():
    screen = Screen()
    cpu = CPU(image("bars"), screen)
    rng = Random(575)
    arrays = [[3, 1, 1], [7, 7], [28, 19, 16, 12, 10, 6, 5, 0], [0, 0, 7, 9]]
    arrays += [[rng.randrange(29) for _ in range(n)] for n in range(2, 9) for _ in range(8)]
    for data in arrays:
        start = len(screen.frames)
        cpu.run([len(data), *data])
        a = data.copy()
        expected = [bar_frame(a, len(a))]
        for end in range(len(a)-1, 0, -1):
            changed = False
            for i in range(end):
                if a[i] > a[i+1]:
                    a[i], a[i+1] = a[i+1], a[i]
                    expected.append(bar_frame(a, end + 1))
                    changed = True
            expected.append(bar_frame(a, end))
            if not changed:
                break
        expected.append(bar_frame(a, 0, done=True))
        assert screen.frames[start:] == expected, data
        assert cpu.ram[8:8+len(a)] == a == sorted(data) and cpu.waiting, data
    print(f"bars     {len(arrays)} lists, {len(screen.frames)} frames matched")
    cpu.run([3, 4, 29])
    assert cpu.waiting and cpu.out == 0xe003
    cpu.run([2, 9, 1, 0])
    assert cpu.halted and cpu.ram[8:10] == [1, 9]


def board(a, b, invalid=False):
    rows = [ALL] + [0x80000001] * 30 + [ALL]
    if invalid:
        rows[1] = ALL
    for cell in (a, b):
        x, y = (cell % 16 + 1)*4, (cell // 16 + 1)*4
        for i in range(y-1, y+2):
            rows[i] |= 7 << (x-1)
    if a == b:
        rows[y] = ALL
        rows = [row | (1 << x) for row in rows]
    else:
        rows[y] ^= 1 << x
    return tuple(rows)


def check_tide():
    rom = image("tide")
    cells = {16*y+x for x, y in product(range(7), repeat=2)}
    directions = [-16, 1, 16, -1]
    parents = defaultdict(list)
    for a, b in permutations(cells, 2):
        for d, delta in enumerate(directions):
            na, nb = a + delta, b + directions[(d+1) % 4]
            blocked = na not in cells
            if blocked:
                na = a
            if blocked or nb not in cells:
                nb = b
            if not blocked:
                parents[(na, nb)].append((a, b))
            word = (b << 8) + a
            screen = Screen()
            cpu = CPU(rom, screen)
            cpu.run([word, d+1])
            flags = 128 if blocked else 8 if na == nb else 0
            assert cpu.waiting and cpu.ram[:4] == [word, na, nb, int(not blocked)], (word, d)
            assert cpu.out == (nb << 8) + na + flags, (word, d)
            assert screen.frames == [board(a, b), board(na, nb, blocked)], (word, d)

    # Work backwards from all meeting cells using the rules alone.
    distances = {(c, c): 0 for c in cells}
    queue = deque(distances)
    while queue:
        state = queue.popleft()
        for source in parents[state]:
            if source not in distances:
                distances[source] = distances[state] + 1
                queue.append(source)
    assert len(distances) == 49**2
    screen = Screen()
    cpu = CPU(rom, screen)
    cpu.run([0xffff, 0x1010])
    assert cpu.waiting and cpu.out == MASK and not screen.frames
    cpu.run([0x1100, 1, 3, 2, 0])
    assert cpu.out == 0x1100 and cpu.ram[3] == 0 and screen.frames == [
        board(0, 17), board(0, 17, True), board(16, 16), board(0, 17)]
    cpu.run([5, 0x6600, 3, 3, 3, 3, 3, 3, 6])
    assert cpu.halted and cpu.ram[3] == 6 and cpu.out == 0x6068 and screen.front == board(96, 96)
    print("tide     2352 starts x 4 directions, frames matched; reset and change matched")
    print(f"         rule graph covers all starts, longest shortest path {max(distances.values())}")


def check_beacon():
    rom = image("beacon")
    for word in [*range(32), 0x1234, MASK]:
        screen = Screen()
        cpu = CPU(rom, screen)
        cpu.run([word])
        x = (3*word + 1) % 32
        assert cpu.halted and cpu.ram[4] == word and cpu.out == x
        assert screen.frames == [(1 << x,) * 32]
    print("beacon   34 inputs, all 32 columns, all frames matched")


if __name__ == "__main__":
    print("U4/U6  instruction and pixel reference")
    check_cpu()
    check_calc()
    check_bars()
    check_tide()
    check_beacon()
