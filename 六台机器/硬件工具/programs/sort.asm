; U4 稳定插入排序。读长度 n (0..12)，再依次读 n 个有符号 16 位字。
; r0=4+n，r1=下一项地址，r2=暂存键，r3=符号位掩码或相邻元素。
; 对每个数先翻转最高位，借位就能比较有符号数，不怕减法溢出。
    IN
    JZ done
    ADDI -13
    JC invalid
    ADDI 17
    ST r0
    LDI 4
read:
    ST r1
    TAX
    LDI 0
    LHI 128
    ST r3
    IN
    XOR r3
    ST r2
scan:
    TXA
    ADDI -4
    JZ place
    ADDI 3
    TAX
    LDX
    ST r3
    LD r2
    SUB r3
    JNC after
    ; 左邻大，右移一格，空位前移。
    TXA
    ADDI 1
    TAX
    LD r3
    STX
    TXA
    ADDI -1
    TAX
    JMP scan
after:
    TXA
    ADDI 1
    TAX
place:
    LD r2
    STX
    LD r1
    ADDI 1
    SUB r0
    JZ output
    ADD r0
    JMP read
output:
    LDI 0
    LHI 128
    ST r3
    LDI 4
next:
    TAX
    LDX
    XOR r3
    STX
    OUT 0
    TXA
    ADDI 1
    SUB r0
    JZ done
    ADD r0
    JMP next
invalid:
    LDI -1
    OUT 0
done:
    HALT
