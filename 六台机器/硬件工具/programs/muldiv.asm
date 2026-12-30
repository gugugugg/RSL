; U4 无符号乘除。读 a, b，输出低 16 位积、商和余数。
; r4=积，r5=商，r2=余数。b=0 时输出 0、E001 并将错误码存入 r15。
    IN
    ST r0
    ST r2
    IN
    ST r1
    JZ zero
mul:
    SHR
    ST r3
    JNC no_add
    LD r4
    ADD r0
    ST r4
no_add:
    LD r3
    JZ product
    LD r0
    SHL
    ST r0
    LD r3
    JMP mul
product:
    LD r4
    OUT 0
    LD r1
    ST r6
    LDI 1
    ST r7
    LD r2
    SHR
    ST r8
    ; 将除数及其对应的商位一同左移，直到再翻倍就会超过被除数。
align:
    LD r8
    SUB r6
    JC digit
    LD r6
    SHL
    ST r6
    LD r7
    SHL
    ST r7
    JMP align
digit:
    LD r2
    SUB r6
    JC next
    ST r2
    LD r5
    OR r7
    ST r5
next:
    LD r7
    SHR
    JZ emit
    ST r7
    LD r6
    SHR
    ST r6
    JMP digit
emit:
    LD r5
    OUT 0
    LD r2
    OUT 0
    HALT
zero:
    OUT 0
    LDI 1
    LHI 224
    ST r15
    OUT 0
    HALT
