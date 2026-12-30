; U6「格尺」有符号整数计算器。命令 1..5 加减乘除根，7..11 复用上一结果。
; 0 清除，6 停机。r15 保存最近成功的结果，r14 保存错误号。
command:
    IN
    JZ clear
    ADDI -6
    JZ stop
    JC reuse
    ADDI 6
    ST r0
    IN
    ST r1
    JMP operand
reuse:
    ST r0
    ADDI -6
    JC bad
    LD r15
    ST r1
operand:
    LD r0
    ADDI -5
    JZ root
    IN
    ST r2
    LD r0
    ADDI -1
    JZ plus
    ADDI -1
    JZ minus
    ADDI -1
    JZ times

; 除法。先取无符号幅值。r6 记两数符号异或，r3 累积商，r4 是当前商位。
    LD r2
    JZ divzero
    XOR r1
    ST r6
    LD r1
    JNN divisor
    NOT
    ADDI 1
    ST r1
divisor:
    LD r2
    JNN divide
    NOT
    ADDI 1
    ST r2
divide:
    LDI 0
    ST r3
    LDI 1
    ST r4
    LD r1
    SHR
    ST r5
align:
    LD r5
    SUB r2
    JC digit
    LD r2
    SHL
    ST r2
    LD r4
    SHL
    ST r4
    JMP align
digit:
    LD r1
    SUB r2
    JC skip
    ST r1
    LD r3
    OR r4
    ST r3
skip:
    LD r4
    SHR
    JZ quotient
    ST r4
    LD r2
    SHR
    ST r2
    JMP digit
quotient:
    LD r6
    JNN normal
    LDI 0
    SUB r3
    JMP ok
plus:
    LD r1
    ADD r2
    JMP ok
minus:
    LD r1
    SUB r2
    JMP ok

; 乘法。右操作数为负时同时取反两数的符号，减少小负数所需的移位。
times:
    LDI 0
    ST r3
    LD r2
    JNN mul
    LDI 0
    SUB r1
    ST r1
    LDI 0
    SUB r2
mul:
    SHR
    ST r2
    JNC no_add
    LD r3
    ADD r1
    ST r3
no_add:
    LD r2
    JZ normal
    LD r1
    SHL
    ST r1
    LD r2
    JMP mul
normal:
    LD r3
    JMP ok

; 按二进制两位一组开方。r1 余量，r3 部分根，r4 从不超过输入的最大 4 的幂起。
root:
    LD r1
    JN rooterror
    JZ ok
    LDI 0
    ST r3
    LHI 64
    ST r4
seek:
    LD r1
    SUB r4
    JNC trial
    LD r4
    SHR
    SHR
    ST r4
    JMP seek
trial:
    LD r3
    ADD r4
    ST r5
    LD r3
    SHR
    ST r3
    LD r1
    SUB r5
    JC smaller
    ST r1
    LD r3
    ADD r4
    ST r3
smaller:
    LD r4
    SHR
    SHR
    ST r4
    JNZ trial
    JMP normal

clear:
    ST r0
    ST r1
    ST r2
    ST r14
    ST r15
    OUT 0
    OUT 7
    JMP present
stop:
    HALT

; 左上角显示正负号，灯组给二补码，图上显示幅值。
ok:
    ST r15
    OUT 0
    LDI 0
    ST r14
    OUT 7
    LDI 1
    OUT 1
    LDI 8
    OUT 3
    LDI 4
    OUT 2
    LDI 5
    OUT 4
    LDI 11
    OUT 7
    LD r15
    JN negative
    LDI 4
    OUT 1
    LDI 5
    OUT 3
    LDI 1
    OUT 2
    LDI 8
    OUT 4
    LDI 11
    OUT 7
    LD r15
    JMP show
negative:
    LDI 0
    SUB r15
    JMP show

; 错误以叉号和编号显示，保留上一次成功结果。
bad:
    LDI 3
    JMP error
divzero:
    LDI 1
    JMP error
rooterror:
    LDI 2
error:
    ST r14
    LHI 224
    OUT 0
    LDI 0
    OUT 7
    LDI 1
    OUT 1
    OUT 2
    LDI 8
    OUT 3
    OUT 4
    LDI 10
    OUT 7
    LDI 8
    OUT 1
    LDI 1
    OUT 3
    LDI 10
    OUT 7
    LD r14

; 四段刻度各容纳 4 位，x=30 代表最低位。只为 1 画竖条。
show:
    ST r11
    LDI 27
    OUT 2
    LDI 28
    OUT 4
    LDI 0
ruler:
    ST r10
    OUT 1
    ADDI 6
    OUT 3
    LDI 11
    OUT 7
    LD r10
    ADDI 8
    ANDI 31
    JNZ ruler
    LDI 12
    OUT 2
    LDI 24
    OUT 4
    LDI 32
    ST r10
bits:
    LD r11
    JZ present
    LD r10
    ADDI -2
    ST r10
    LD r11
    SHR
    ST r11
    JNC bits
    LD r10
    OUT 1
    OUT 3
    LDI 11
    OUT 7
    JMP bits
present:
    LDI 5
    OUT 7
    JMP command
