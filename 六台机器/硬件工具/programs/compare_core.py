"""Cross-check full program paths against the U4 gate netlist without a GPU or world."""
from pathlib import Path
import sys

from cpu import CPU

ROOT = Path(__file__).resolve().parent
sys.path[:0] = [str(ROOT.parent / "core"), str(ROOT.parent / "rom")]
from processor import graph
from program_rom import read_hex


CASES = [
    ("probe", [0x1234]),
    ("fib", [27]),
    ("sort", [12, 2, -32768, 32767, 1, 0, 0, 19, -1, 2, -9, 42, 2]),
    ("muldiv", [65535, 37]),
    ("muldiv", [373, 0]),
    ("beacon", [21]),
    ("beacon", [10]),
    ("calc", [1, 32767, 1, 2, 6, 15, 3, -8, -7, 4, -30, 7, 4, 5, 0, 7, 3,
              5, -1, 0, 5, 32767, 11, 6]),
    ("bars", [4, 9, 7, 9, 0, 3, 5, 29, 5, 0, 28, 10, 10, 15, 0]),
    ("tide", [0xffff, 0x1100, 1, 3, 4, 0, 5, 0x0160, 1, 1, 1, 1, 1, 1, 2, 2, 2, 3, 3, 3, 6]),
]


def write(name, value):
    return {f"{name}{i}": value >> i & 1 for i in range(16)}


def read(pins, name, width=16):
    return sum(pins[f"{name}{i}"] << i for i in range(width))


def check(sim, name, inputs):
    image = read_hex(ROOT / f"{name}.hex")
    rom = image + [0] * (256 - len(image))
    cpu = CPU(image)
    sim.clear()
    stream = iter(inputs)
    events = []
    while not cpu.halted:
        prev = sim.registers()
        pc = read(prev, "pc", 8)
        word = rom[pc]
        op = word >> 11
        pins = write("rom", word)
        context = (name, cpu.steps, pc, f"{word:04X}")
        value = None
        if op == 26:
            # A cycle with no key must stall. The next cycle accepts exactly one word.
            idle = sim.advance(pins)
            assert idle["input"] and not idle["ack"] and not idle["go"], context
            assert sim.registers() == prev, context
            value = next(stream) & 65535
            pins.update(write("key", value), valid=1)
        out = sim.advance(pins)
        assert out["ack"] == prev["consumed"] and out["input"] == (op == 26), context
        if op == 26:
            assert sim.peek(pins)["ack"], context
        assert read(out, "addr", 8) == pc == cpu.PC, context
        assert out["go"] == (op != 0) and out["halt"] == (op == 0), context
        assert out["store"] == (op in (4, 6)) and out["out"] == (op == 27), context
        if op in (3, 4, 5, 6, 9, 10, 12, 13, 14):
            address = cpu.X if op in (5, 6) else word & 15
            assert read(out, "value") == cpu.ram[address], context
        if out["out"]:
            events.append((word & 7, read(out, "acc")))
        cpu.step(value)
        state = sim.registers()
        assert state["consumed"] == (op == 26), context
        assert read(state, "pc", 8) == cpu.PC and read(state, "a") == cpu.A, context
        assert read(state, "x", 4) == cpu.X and state["carry"] == cpu.C, context
        assert read(state, "lamp") == cpu.out, context
        assert [read(state, f"r{i}.") for i in range(16)] == cpu.ram, context
    assert len(cpu.inputs) == len(inputs) and events == cpu.outputs, name
    presents = sum(port == 7 and word & 7 == 5 for port, word in events)
    print(f"{name:8} {cpu.steps:6} {len(inputs):5} {len(events):6} {presents:7}   {cpu.out:04X}")
    return cpu.steps


if __name__ == "__main__":
    core = graph("u4", debug=True).sim()
    print("U4 logic  steps    IN    OUT present   lamp")
    total = sum(check(core, name, words) for name, words in CASES)
    print(f"{total} reference instructions including HALT, all CPU states and port events matched")
