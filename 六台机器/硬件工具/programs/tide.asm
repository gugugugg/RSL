; U6「潮向」7×7 双船回合谜题。首字 0xYbXbYaXa，坐标 0..6，初局不能同格。
; a 实心随舵，b 空心顺时针偏转 90 度。a 撞岸整步作废，b 撞岸原地等候。
; 键 1 上 2 右 3 下 4 左，0 原局重来，5 换局，6 停机。
; r0 原局，r1/r2 船位 0xYX，r3 有效步数，r4 当前局面。
new:
    IN
    ST r0
    ; 将原字与逐位加一后的结果取或。每个半字节最高位都为零才在 0..6 内。
    LDI 17
    LHI 17
    ADD r0
    OR r0
    ST r5
    LDI 136
    LHI 136
    AND r5
    JNZ bad
restart:
    LD r0
    ANDI 255
    ST r1
    LD r0
    SHR
    SHR
    SHR
    SHR
    SHR
    SHR
    SHR
    SHR
    ST r2
    SUB r1
    JZ bad
    LDI 0
    ST r3
    JMP draw
bad:
    LDI -1
    OUT 0
    JMP new
change:
    LDI 0
    OUT 0
    OUT 7
    LDI 5
    OUT 7
    JMP new
stop:
    HALT
key:
    IN
    JZ restart
    ADDI -5
    JZ change
    ADDI -1
    JZ stop
    ST r5
    LD r1
    SUB r2
    JZ key
    LD r5
    ADDI 5
    JZ north
    ADDI -1
    JZ east
    ADDI -1
    JZ south
    ADDI -1
    JZ west
invalid:
    ; 亮 bit7 并加粗上边框。两船和步数保持不动。
    LD r4
    ADDI 128
    OUT 0
    LDI 1
    OUT 1
    OUT 2
    OUT 4
    LDI 30
    OUT 3
    LDI 11
    OUT 7
    JMP present

north:
    LD r1
    ADDI -16
    JNC invalid
    ST r1
    LD r2
    ANDI 15
    ADDI -6
    JZ turn
    LD r2
    ADDI 1
    JMP drift
east:
    LD r1
    ANDI 15
    ADDI -6
    JZ invalid
    LD r1
    ADDI 1
    ST r1
    LD r2
    ADDI -96
    JC turn
    ADDI 112
    JMP drift
south:
    LD r1
    ADDI -96
    JC invalid
    ADDI 112
    ST r1
    LD r2
    ANDI 15
    JZ turn
    LD r2
    ADDI -1
    JMP drift
west:
    LD r1
    ANDI 15
    JZ invalid
    LD r1
    ADDI -1
    ST r1
    LD r2
    ADDI -16
    JNC turn
drift:
    ST r2
turn:
    LD r3
    ADDI 1
    ST r3

draw:
    LD r2
    SHL
    SHL
    SHL
    SHL
    SHL
    SHL
    SHL
    SHL
    OR r1
    ST r4
    ; 亮背景上挖空内区，留下海岸线。
    LDI 8
    OUT 7
    LDI 1
    OUT 1
    OUT 2
    LDI 30
    OUT 3
    OUT 4
    LDI 3
    OUT 7
    LDI 1
    TAX
ship:
    ; 两船的中心均在 (4+4x,4+4y)，用 3×3 的矩形绘制。
    LDX
    ANDI 15
    SHL
    SHL
    ADDI 3
    OUT 1
    ADDI 2
    OUT 3
    ADDI -1
    ST r6
    LDX
    SHR
    SHR
    ANDI -4
    ADDI 3
    OUT 2
    ADDI 2
    OUT 4
    ADDI -1
    ST r7
    LDI 11
    OUT 7
    TXA
    ADDI -2
    JZ hollow
    LD r1
    SUB r2
    JZ win
    LDI 2
    TAX
    JMP ship
hollow:
    LD r6
    OUT 1
    LD r7
    OUT 2
    LDI 1
    OUT 7
    LD r4
    OUT 0
present:
    LDI 5
    OUT 7
    JMP key

win:
    ; 同格时把灯组 bit3 置一，画两条贯穿交点的光束。可重开、换局或停机。
    LD r4
    ADDI 8
    OUT 0
    LDI 1
    OUT 1
    LDI 30
    OUT 3
    LD r7
    OUT 2
    OUT 4
    LDI 11
    OUT 7
    LD r6
    OUT 1
    OUT 3
    LDI 1
    OUT 2
    LDI 30
    OUT 4
    LDI 11
    OUT 7
    JMP present
