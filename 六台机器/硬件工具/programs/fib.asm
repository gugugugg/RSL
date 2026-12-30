; U4 Fibonacci. 读无符号 n，依次输出 F(0) ... F(n-1) 的低 16 位。
; 复位 r1=0。r1、r2 轮流保存偶数项和奇数项，r0 为剩余项数。
    IN
    JZ done
    ST r0
    LDI 1
    ST r2
pair:
    LD r1
    OUT 0
    ADD r2
    ST r1
    LD r0
    ADDI -1
    ST r0
    JZ done

    LD r2
    OUT 0
    ADD r1
    ST r2
    LD r0
    ADDI -1
    ST r0
    JNZ pair
done:
    HALT
