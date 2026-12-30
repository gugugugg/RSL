; U4 接线检查。一个输入字 n，正常依次输出 7、n XOR 80FF、7FFF。
; 29 条指令各至少执行一次。六种条件分支均覆盖转移与顺序两条路径。
    IN
    ST r0
    LDI -1
    LHI 128
    ST r1
    AND r0
    ST r2
    OR r0
    XOR r1
    ST r3
    LDI 15
    TAX
    LD r3
    STX
    TXA
    ANDI 7
    OUT 0
    LDX
    OUT 0
    NOT
    ADD r3

    ; A=FFFF，C=0。
    JC fail
    JNN fail
    JZ fail
    JNC negative
    JMP fail
negative:
    JN nonzero
    JMP fail
nonzero:
    JNZ increment
    JMP fail
increment:
    ADDI 1
    ; A=0000，C=1。
    JNC fail
    JN fail
    JNZ fail
    JC positive
    JMP fail
positive:
    JNN zero
    JMP fail
zero:
    JZ borrow
    JMP fail
borrow:
    SUB r1
    JNC fail
    SHR
    JNC fail
    SHL
    JC fail
    OR r1
    SHL
    JNC fail
    SHR
    JC fail
    NOP
    JMP report
fail:
    LDI -1
report:
    OUT 0
    HALT
