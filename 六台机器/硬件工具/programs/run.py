"""Run .hex or .asm using the instruction-level CPU and display reference."""
from __future__ import annotations

import argparse
from contextlib import nullcontext
import json
from pathlib import Path

from assembler import assemble, disassemble, number
from cpu import CPU
from screen import Screen, render


def read_program(path: Path) -> list[int]:
    text = path.read_text(encoding="utf-8-sig")
    if path.suffix.lower() == ".asm":
        return assemble(text)
    return [int(word, 16) for word in text.split()]


def input_word(s: str) -> int:
    return number(s, -32768, 65535) & 0xffff


def run(cpu: CPU, screen: Screen, words, trace=None, show_frames=False) -> None:
    stream = iter(words)
    starting_frames = len(screen.frames)
    while not cpu.halted:
        pc = cpu.PC
        inst = cpu.rom[pc]
        value = next(stream, None) if cpu.waiting else None
        if not cpu.step(value):
            break
        out = cpu.outputs[-1] if inst >> 11 == 27 else None
        present = out and out[0] == 7 and out[1] & 7 == 5
        if out and out[0] == 0:
            print(f"OUT 0  {cpu.out:04X}   u16={cpu.out}   i16={(cpu.out ^ 32768) - 32768}")
        if present and show_frames:
            print(f"Frame {len(screen.frames)}\n{render(screen.front)}")
        if trace:
            record = {"pc": pc, "word": f"{inst:04X}", "op": disassemble(inst),
                      "input": value, "output": out, "after": cpu.state()}
            if present:
                record["frame"] = screen.front
            print(json.dumps(record, separators=(",", ":")), file=trace)
    if trace:
        trace.flush()
    if not show_frames and len(screen.frames) > starting_frames:
        print(f"Frame {len(screen.frames)}\n{render(screen.front)}")
    mode = "HALT" if cpu.halted else "IN"
    print(f"{mode} PC={cpu.PC:02X} A={cpu.A:04X} X={cpu.X:X} C={cpu.C} steps={cpu.steps}")
    print("RAM " + " ".join(f"{w:04X}" for w in cpu.ram))


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("program", type=Path)
    p.add_argument("words", nargs="*", type=input_word)
    p.add_argument("--trace", type=Path, help="write one JSON object per retired instruction")
    p.add_argument("--frames", action="store_true", help="show all frames instead of the last")
    p.add_argument("-i", "--interactive", action="store_true", help="prompt for more input words")
    args = p.parse_args()
    screen = Screen()
    cpu = CPU(read_program(args.program), screen)
    if args.trace and args.trace.resolve() == args.program.resolve():
        p.error("--trace must differ from the input file")
    with args.trace.open("w", encoding="utf-8", newline="\n") if args.trace else nullcontext() as trace:
        words = args.words
        while True:
            run(cpu, screen, words, trace, args.frames)
            if cpu.halted or not args.interactive:
                return
            try:
                line = input("IN (words or q)> ").strip()
            except EOFError:
                return
            if line.lower() == "q":
                return
            try:
                words = [input_word(s) for s in line.split()]
            except ValueError as exc:
                print(exc)
                words = []


if __name__ == "__main__":
    main()
