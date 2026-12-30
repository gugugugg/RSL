; U6 演示「光塔」。输入 u，输出灯与光柱列号 (3u+1) mod 32。
; 清屏后把这列的 32 个像素一次交给 GPU 填。每次运行只消费一个字。
    IN
    ST r4
    ADD r4
    ADD r4
    ADDI 1
    ANDI 31
    OUT 0
    OUT 1
    OUT 3
    LDI 0
    OUT 2
    OUT 7
    LDI 31
    OUT 4
    LDI 11
    OUT 7
    LDI 5
    OUT 7
    HALT
