"""Instruction-level U4/U6 reference. Each successful step retires one instruction."""
from __future__ import annotations

from collections.abc import Callable, Iterable


class CPU:
    def __init__(self, words: Iterable[int], on_output: Callable[[int, int], None] | None = None):
        self.rom = list(words)
        if len(self.rom) > 256 or any(not 0 <= word <= 65535 for word in self.rom):
            raise ValueError("ROM accepts up to 256 unsigned 16-bit words")
        self.rom.extend([0] * (256 - len(self.rom)))
        self.on_output = on_output
        self.reset()

    def reset(self) -> None:
        self.PC = self.A = self.C = self.X = self.out = self.steps = 0
        self.ram = [0] * 16
        self.halted = False
        self.inputs = []
        self.outputs = []

    def state(self) -> dict:
        return dict(PC=self.PC, A=self.A, C=self.C, X=self.X, ram=tuple(self.ram),
                    out=self.out, halted=self.halted, steps=self.steps)

    @property
    def waiting(self) -> bool:
        return not self.halted and self.rom[self.PC] >> 11 == 26

    def run(self, words: Iterable[int] = ()) -> None:
        """Run until HALT or an IN without a supplied word."""
        stream = iter(words)
        while not self.halted:
            value = next(stream, None) if self.waiting else None
            if not self.step(value):
                return

    def step(self, input_word: int | None = None) -> bool:
        """A missing IN word or a stopped CPU leaves all state unchanged."""
        if self.halted:
            return False
        inst = self.rom[self.PC]
        op = inst >> 11
        r, p = inst & 15, inst & 255
        imm = inst & 0x7ff
        if imm >= 1024:
            imm -= 2048
        if input_word is not None and op != 26:
            raise ValueError(f"unexpected input at PC={self.PC}")

        a = self.A
        pc = (self.PC + 1) & 255
        match op:
            case 0:
                self.halted = True
                pc = self.PC
            case 1:
                a = imm
            case 2:
                a = (a & 255) | (p << 8)
            case 3:
                a = self.ram[r]
            case 4:
                self.ram[r] = a
            case 5:
                a = self.ram[self.X]
            case 6:
                self.ram[self.X] = a
            case 7:
                self.X = a & 15
            case 8:
                a = self.X
            case 9 | 11:
                a += self.ram[r] if op == 9 else imm & 65535
                self.C = int(a > 65535)
            case 10:
                a -= self.ram[r]
                self.C = int(a < 0)
            case 12:
                a &= self.ram[r]
            case 13:
                a |= self.ram[r]
            case 14:
                a ^= self.ram[r]
            case 15:
                a &= imm
            case 16:
                a = ~a
            case 17:
                self.C = a >> 15
                a <<= 1
            case 18:
                self.C = a & 1
                a >>= 1
            case 19 | 20 | 21 | 22 | 23 | 24 | 25:
                take = (True, a == 0, a != 0, a >= 32768, a < 32768, self.C, not self.C)
                if take[op - 19]:
                    pc = p
            case 26:
                if input_word is None:
                    return False
                before = self.state()
                a = input_word
            case 27:
                port = inst & 7
                self.outputs.append((port, a))
                if port == 0:
                    self.out = a
                if self.on_output:
                    self.on_output(port, a)
            case 28:
                pass
            case _:
                raise ValueError(f"reserved opcode {op} at PC={self.PC}")
        self.PC = pc
        self.A = a & 65535
        self.steps += 1
        if op == 26:
            self.inputs.append(dict(word=self.A, before=before, after=self.state()))
        return True
