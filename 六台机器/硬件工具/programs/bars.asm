; U6「升潮」冒泡排序。每轮读长度 2..8，再读 n 个 0..28；新一轮长度 0 停机。
; r8..r15 是实际序列。r0 末项地址，r1 未排区末项，r2/r3 左右值。
start:
    IN
    JZ stop
    ADDI -2
    JNC error
    ADDI -7
    JC error
    ADDI 16
    ST r0
    ST r1
    LDI 0
    OUT 0
    OUT 7
    LDI 31
    OUT 4
    LDI 8
    TAX
read:
    IN
    STX
    ADDI -29
    JC error
    NOT
    ADDI 3
    OUT 2
    TXA
    ADDI -8
    SHL
    SHL
    OUT 1
    ADDI 2
    OUT 3
    LDI 11
    OUT 7
    TXA
    SUB r0
    JZ initial
    TXA
    ADDI 1
    TAX
    JMP read
initial:
    LDI 5
    OUT 7

pass:
    LDI 0
    ST r4
    LDI 8
    TAX
pair:
    LDX
    ST r2
    TXA
    ADDI 1
    TAX
    LDX
    ST r3
    SUB r2
    JNC ordered
    ; 右值小。交换后 X 指向右项，r4 记录本轮有交换。
    LD r2
    STX
    TXA
    ADDI -1
    TAX
    LD r3
    STX
    TXA
    ADDI 1
    TAX
    ST r4
    ; 仅擦掉左柱多出的高度，把这段高度补到右柱。两步完成后才呈现。
    LDI 31
    SUB r2
    OUT 2
    LDI 30
    SUB r3
    OUT 4
    TXA
    ADDI -9
    SHL
    SHL
    ST r5
    OUT 1
    ADDI 2
    OUT 3
    LDI 3
    OUT 7
    LD r5
    ADDI 4
    OUT 1
    ADDI 2
    OUT 3
    LDI 11
    OUT 7
    LDI 5
    OUT 7
ordered:
    TXA
    SUB r1
    JNZ pair
    ; 本轮结束，标出右侧已确定的柱位。
    TXA
    ADDI -8
    SHL
    SHL
    OUT 1
    ADDI 2
    OUT 3
    LDI 0
    OUT 2
    LDI 1
    OUT 4
    LDI 11
    OUT 7
    LDI 5
    OUT 7
    LD r4
    JZ final
    LD r1
    ADDI -1
    ST r1
    ADDI -8
    JNZ pass

final:
    ; 顶部各标记连成实线，输出所有排好的数，等待新长度。
    LDI 0
    OUT 1
    LD r0
    ADDI -8
    SHL
    SHL
    ADDI 2
    OUT 3
    LDI 11
    OUT 7
    LDI 5
    OUT 7
    LDI 8
emit:
    TAX
    LDX
    OUT 0
    TXA
    SUB r0
    JZ start
    TXA
    ADDI 1
    JMP emit
stop:
    HALT

error:
    ; 输入出界，亮 E003 和叉号。丢弃本轮，下一字重新读长度。
    LDI 3
    LHI 224
    OUT 0
    LDI 0
    OUT 7
    LDI 6
    OUT 1
    OUT 2
    LDI 25
    OUT 3
    OUT 4
    LDI 10
    OUT 7
    LDI 25
    OUT 1
    LDI 6
    OUT 3
    LDI 10
    OUT 7
    LDI 5
    OUT 7
    JMP start
