"""Assemble RSL's U4/U6 accumulator CPU programs to one 16-bit hex word per line."""
from __future__ import annotations

import argparse
from pathlib import Path

OPS = (
    "HALT LDI LHI LD ST LDX STX TAX TXA ADD SUB ADDI AND OR XOR ANDI "
    "NOT SHL SHR JMP JZ JNZ JN JNN JC JNC IN OUT NOP"
).split()
OPCODE = {name: i << 11 for i, name in enumerate(OPS)}
MEMORY = {"LD", "ST", "ADD", "SUB", "AND", "OR", "XOR"}
IMMEDIATE = {"LDI", "ADDI", "ANDI"}
BRANCH = {"JMP", "JZ", "JNZ", "JN", "JNN", "JC", "JNC"}


def number(text: str, low: int, high: int) -> int:
    n = int(text, 0)
    if not low <= n <= high:
        raise ValueError(f"{text} outside {low}..{high}")
    return n


def encode(parts: list[str], labels: dict[str, int]) -> int:
    name, *args = parts
    name = name.upper()
    if name == ".WORD":
        (arg,) = args
        return number(arg, -32768, 65535) & 0xffff
    if name not in OPCODE:
        raise ValueError(f"unknown instruction {name}")
    if name in MEMORY:
        (arg,) = args
        param = number(arg.lower().removeprefix("r"), 0, 15)
    elif name in IMMEDIATE:
        (arg,) = args
        param = number(arg, -1024, 1023) & 0x7ff
    elif name in BRANCH:
        (arg,) = args
        if arg.isidentifier() and arg not in labels:
            raise ValueError(f"unknown label {arg}")
        param = labels[arg] if arg in labels else number(arg, 0, 255)
    elif name in {"LHI", "OUT"}:
        (arg,) = args
        param = number(arg, 0, 255 if name == "LHI" else 7)
    else:
        if args:
            raise ValueError(f"{name} takes no arguments")
        param = 0
    return OPCODE[name] | param


def assemble(text: str) -> list[int]:
    """Return unpadded words. The first instruction is at address 0."""
    labels = {}
    lines = []
    for lineno, line in enumerate(text.splitlines(), 1):
        code = line.partition(";")[0].partition("#")[0].strip()
        if ":" in code:
            label, code = code.split(":", 1)
            label = label.strip()
            if not label.isidentifier() or label in labels:
                raise ValueError(f"line {lineno}: invalid or duplicate label {label!r}")
            if len(lines) == 256:
                raise ValueError(f"line {lineno}: label outside ROM")
            labels[label] = len(lines)
        if code.strip():
            if len(lines) == 256:
                raise ValueError(f"line {lineno}: ROM holds 256 words")
            lines.append((lineno, code.split()))
    words = []
    for lineno, parts in lines:
        try:
            words.append(encode(parts, labels))
        except ValueError as exc:
            raise ValueError(f"line {lineno} ({' '.join(parts)}): {exc}") from exc
    return words


def disassemble(word: int) -> str:
    op = word >> 11
    if op >= len(OPS):
        return f".word 0x{word:04X}"
    name = OPS[op]
    if name in MEMORY:
        return f"{name} r{word & 15}"
    if name in IMMEDIATE:
        return f"{name} {(word & 1023) - (word & 1024)}"
    if name in BRANCH or name == "LHI":
        return f"{name} {word & 255}"
    if name == "OUT":
        return f"{name} {word & 7}"
    return name


def hex_text(words: list[int]) -> str:
    return "".join(f"{word:04X}\n" for word in words)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sources", nargs="+", type=Path, help="one or more .asm files")
    parser.add_argument("-o", type=Path, help="target .hex file (one source only)")
    options = parser.parse_args()
    if options.o and len(options.sources) != 1:
        parser.error("supply exactly one source when using -o")
    for source in options.sources:
        target = options.o or source.with_suffix(".hex")
        if source.resolve() == target.resolve():
            parser.error("output file must differ from source")
        try:
            words = assemble(source.read_text(encoding="utf-8-sig"))
        except ValueError as exc:
            parser.error(f"{source}: {exc}")
        target.write_text(hex_text(words), encoding="ascii", newline="\n")
        print(f"{target}   {len(words):3}/256")


if __name__ == "__main__":
    main()
