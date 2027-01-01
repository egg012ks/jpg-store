/**
 * MOS 6502 CPU 核心（纯 Java，零依赖，官方指令集）。
 *
 * 设计要点：
 * 1) 6502 本质是个纯状态机：几个寄存器 + 对 64KB 地址空间做读写。没有浮点、没有并发、
 *    没有需要 JVM 特殊能力的东西，所以"能不能用 Java 写"的答案是：能，难点只在
 *    指令表的准确性，不在语言。
 * 2) 寄存器一律用 int 存，用时手动 & 0xFF / & 0xFFFF。Java 的 byte 有符号，
 *    把 0xFF 塞进 byte 会变成 -1，这是这类项目最常见的 bug 来源。
 * 3) 译码用三张 256 项的表（OP / MODE / CYC），O(1) 查表；加一条指令只加一行 def()。
 * 4) step() 执行一条指令并返回它消耗的时钟周期，方便外面上"每帧 29780 周期"的循环。
 *
 * 未实现：十进制模式（D 标志，NES 的 2A03 本来也删了）、非法/未定义操作码（遇到就当 JAM 停住）。
 */
public final class Cpu6502 {

    /** 内存总线：6502 眼里只有 64KB 空间，具体是 RAM / ROM / PPU 寄存器由实现方决定。 */
    public interface Bus {
        int read(int addr);                 // 必须返回 0..255
        void write(int addr, int value);
    }

    // ---- 状态寄存器位 ----
    public static final int C = 0x01, Z = 0x02, I = 0x04, D = 0x08,
                            B = 0x10, U = 0x20, V = 0x40, N = 0x80;

    // ---- 寄存器 ----
    public int a, x, y;          // 0..255
    public int sp = 0xFD;        // 栈指针，栈固定在 $0100-$01FF
    public int pc;               // 0..0xFFFF
    public int p = U | I;        // 状态寄存器（U 位恒为 1）
    public long cycles;          // 累计周期

    private final Bus bus;

    public Cpu6502(Bus bus) { this.bus = bus; }

    /** 复位：从 $FFFC/$FFFD 取复位向量，置 I 标志。 */
    public void reset() {
        a = x = y = 0;
        sp = 0xFD;
        p = U | I;
        cycles = 0;
        pc = rd16(0xFFFC);
    }

    // ---------- 总线小工具 ----------
    private int rd(int addr)          { return bus.read(addr & 0xFFFF) & 0xFF; }
    private void wr(int addr, int v)  { bus.write(addr & 0xFFFF, v & 0xFF); }
    private int rd16(int addr)        { return rd(addr) | (rd(addr + 1) << 8); }

    private void push(int v) { wr(0x100 + sp, v); sp = (sp - 1) & 0xFF; }
    private int  pull()      { sp = (sp + 1) & 0xFF; return rd(0x100 + sp); }

    // ---------- 标志位 ----------
    private boolean flag(int f) { return (p & f) != 0; }
    private void setFlag(int f, boolean on) { p = on ? (p | f) : (p & ~f); }
    /** 只改 N / Z，不碰其它位。 */
    private void setZN(int v) {
        v &= 0xFF;
        p = (p & ~(N | Z)) | (v & N) | (v == 0 ? Z : 0);
    }

    // ---------- 算术 ----------
    /** 带进位加（二进制模式）。注意 a 要先落值再 setZN，否则 N/Z 用的是旧值。 */
    private void adc(int m) {
        int sum = a + m + (flag(C) ? 1 : 0);
        int r = sum & 0xFF;
        setFlag(C, sum > 0xFF);
        setFlag(V, ((a ^ r) & (m ^ r) & 0x80) != 0);   // 同号相加得异号 => 溢出
        a = r;
        setZN(a);
    }

    /** 带借位减：6502 里 C=1 表示"没有借位"。 */
    private void sbc(int m) {
        int diff = a - m - (flag(C) ? 0 : 1);
        int r = diff & 0xFF;
        setFlag(C, diff >= 0);
        setFlag(V, ((a ^ m) & (a ^ r) & 0x80) != 0);
        a = r;
        setZN(a);
    }

    /** CMP/CPX/CPY：只算标志，不回写。 */
    private void cmp(int reg, int m) {
        int diff = reg - m;
        setFlag(C, diff >= 0);
        setZN(diff & 0xFF);
    }

    // ---------- 执行一条指令 ----------
    public int step() {
        int opcode = rd(pc);
        pc = (pc + 1) & 0xFFFF;

        int id   = OP[opcode];
        int mode = MODE[opcode];
        int cyc  = CYC[opcode];

        if (id == ILLEGAL) {                 // 未定义操作码：回退并停住（真机多数会锁死）
            pc = (pc - 1) & 0xFFFF;
            cycles += 2;
            return 2;
        }

        // ---- 计算操作数地址 ----
        int addr = 0;
        boolean pageCross = false;
        switch (mode) {
            case IMP: case ACC:
                break;
            case IMM:
                addr = pc; pc = (pc + 1) & 0xFFFF; break;
            case ZP:
                addr = rd(pc); pc = (pc + 1) & 0xFFFF; break;
            case ZPX:
                addr = (rd(pc) + x) & 0xFF; pc = (pc + 1) & 0xFFFF; break;   // 零页内回绕
            case ZPY:
                addr = (rd(pc) + y) & 0xFF; pc = (pc + 1) & 0xFFFF; break;
            case ABS:
                addr = rd16(pc); pc = (pc + 2) & 0xFFFF; break;
            case ABSX: {
                int base = rd16(pc); pc = (pc + 2) & 0xFFFF;
                addr = (base + x) & 0xFFFF;
                pageCross = ((base ^ addr) & 0xFF00) != 0;
                break;
            }
            case ABSY: {
                int base = rd16(pc); pc = (pc + 2) & 0xFFFF;
                addr = (base + y) & 0xFFFF;
                pageCross = ((base ^ addr) & 0xFF00) != 0;
                break;
            }
            case INDX: {                      // (zp,X)：指针本身在零页，也要回绕
                int zp = (rd(pc) + x) & 0xFF; pc = (pc + 1) & 0xFFFF;
                addr = rd(zp) | (rd((zp + 1) & 0xFF) << 8);
                break;
            }
            case INDY: {                      // (zp),Y
                int zp = rd(pc); pc = (pc + 1) & 0xFFFF;
                int base = rd(zp) | (rd((zp + 1) & 0xFF) << 8);
                addr = (base + y) & 0xFFFF;
                pageCross = ((base ^ addr) & 0xFF00) != 0;
                break;
            }
            case REL:
                addr = (pc + (byte) rd(pc) + 1) & 0xFFFF;
                pc = (pc + 1) & 0xFFFF;
                break;
            case IND: {                       // JMP (abs)，故意保留 $xxFF 页边界 bug
                int ptr = rd16(pc); pc = (pc + 2) & 0xFFFF;
                addr = rd(ptr) | (rd((ptr & 0xFF00) | ((ptr + 1) & 0xFF)) << 8);
                break;
            }
        }

        // 读类指令跨页要多吃 1 个周期（写类已在表里算进去了）
        if (pageCross && isPageCrossPenalized(id)) cyc++;

        // ---- 执行 ----
        switch (id) {
            case LDA: a = rd(addr); setZN(a); break;
            case LDX: x = rd(addr); setZN(x); break;
            case LDY: y = rd(addr); setZN(y); break;
            case STA: wr(addr, a); break;
            case STX: wr(addr, x); break;
            case STY: wr(addr, y); break;

            case ORA: a |= rd(addr); setZN(a); break;
            case AND: a &= rd(addr); setZN(a); break;
            case EOR: a ^= rd(addr); setZN(a); break;
            case ADC: adc(rd(addr)); break;
            case SBC: sbc(rd(addr)); break;

            case CMP: cmp(a, rd(addr)); break;
            case CPX: cmp(x, rd(addr)); break;
            case CPY: cmp(y, rd(addr)); break;

            case BIT: {                                   // 只影响 N/V/Z，不写回
                int v = rd(addr);
                p = (p & ~(N | V | Z)) | (v & (N | V)) | ((a & v) == 0 ? Z : 0);
                break;
            }

            case INC: { int v = (rd(addr) + 1) & 0xFF; wr(addr, v); setZN(v); break; }
            case DEC: { int v = (rd(addr) - 1) & 0xFF; wr(addr, v); setZN(v); break; }
            case INX: x = (x + 1) & 0xFF; setZN(x); break;
            case INY: y = (y + 1) & 0xFF; setZN(y); break;
            case DEX: x = (x - 1) & 0xFF; setZN(x); break;
            case DEY: y = (y - 1) & 0xFF; setZN(y); break;

            case ASL: {
                int v = (mode == ACC) ? a : rd(addr);
                setFlag(C, (v & 0x80) != 0);
                v = (v << 1) & 0xFF;
                setZN(v);
                if (mode == ACC) a = v; else wr(addr, v);
                break;
            }
            case LSR: {
                int v = (mode == ACC) ? a : rd(addr);
                setFlag(C, (v & 0x01) != 0);
                v = (v >> 1) & 0xFF;
                setZN(v);
                if (mode == ACC) a = v; else wr(addr, v);
                break;
            }
            case ROL: {
                int v = (mode == ACC) ? a : rd(addr);
                int carryIn = flag(C) ? 1 : 0;
                setFlag(C, (v & 0x80) != 0);
                v = ((v << 1) | carryIn) & 0xFF;
                setZN(v);
                if (mode == ACC) a = v; else wr(addr, v);
                break;
            }
            case ROR: {
                int v = (mode == ACC) ? a : rd(addr);
                int carryIn = flag(C) ? 0x80 : 0;
                setFlag(C, (v & 0x01) != 0);
                v = ((v >> 1) | carryIn) & 0xFF;
                setZN(v);
                if (mode == ACC) a = v; else wr(addr, v);
                break;
            }

            case JMP: pc = addr; break;
            case JSR: {
                int ret = (pc - 1) & 0xFFFF;      // 压入的是"最后一条 JSR 操作数"的地址
                push(ret >> 8);
                push(ret & 0xFF);
                pc = addr;
                break;
            }
            case RTS: pc = ((pull() | (pull() << 8)) + 1) & 0xFFFF; break;
            case RTI: {
                p = (pull() | U) & ~B;            // B 不是真实位，读出后清掉
                pc = pull() | (pull() << 8);
                break;
            }
            case BRK: {
                pc = (pc + 1) & 0xFFFF;           // 跳过签名字节
                push(pc >> 8);
                push(pc & 0xFF);
                push(p | B | U);
                setFlag(I, true);
                pc = rd16(0xFFFE);
                break;
            }

            case BPL: if (!flag(N)) cyc = branch(addr, cyc); break;
            case BMI: if ( flag(N)) cyc = branch(addr, cyc); break;
            case BVC: if (!flag(V)) cyc = branch(addr, cyc); break;
            case BVS: if ( flag(V)) cyc = branch(addr, cyc); break;
            case BCC: if (!flag(C)) cyc = branch(addr, cyc); break;
            case BCS: if ( flag(C)) cyc = branch(addr, cyc); break;
            case BNE: if (!flag(Z)) cyc = branch(addr, cyc); break;
            case BEQ: if ( flag(Z)) cyc = branch(addr, cyc); break;

            case CLC: setFlag(C, false); break;
            case SEC: setFlag(C, true);  break;
            case CLI: setFlag(I, false); break;
            case SEI: setFlag(I, true);  break;
            case CLV: setFlag(V, false); break;
            case CLD: setFlag(D, false); break;
            case SED: setFlag(D, true);  break;

            case TAX: x = a; setZN(x); break;
            case TXA: a = x; setZN(a); break;
            case TAY: y = a; setZN(y); break;
            case TYA: a = y; setZN(a); break;
            case TSX: x = sp; setZN(x); break;
            case TXS: sp = x; break;                 // 不碰标志

            case PHA: push(a); break;
            case PLA: a = pull(); setZN(a); break;
            case PHP: push(p | B | U); break;
            case PLP: p = (pull() | U) & ~B; break;

            case NOP: break;
        }

        cycles += cyc;
        return cyc;
    }

    /** 分支命中：+1 周期；跨页再 +1。 */
    private int branch(int target, int cyc) {
        cyc++;
        if (((target ^ pc) & 0xFF00) != 0) cyc++;
        pc = target;
        return cyc;
    }

    private static boolean isPageCrossPenalized(int id) {
        switch (id) {
            case LDA: case LDX: case LDY:
            case ORA: case AND: case EOR:
            case ADC: case SBC: case CMP:
                return true;
            default:
                return false;
        }
    }

    // ================= 指令 / 寻址模式 / 周期 表 =================
    static final int ILLEGAL = 0;
    static final int ORA = 1, AND = 2, EOR = 3, ADC = 4, STA = 5, LDA = 6, CMP = 7, SBC = 8,
            LDX = 9, LDY = 10, STX = 11, STY = 12, CPX = 13, CPY = 14,
            INC = 15, DEC = 16, INX = 17, INY = 18, DEX = 19, DEY = 20,
            ASL = 21, LSR = 22, ROL = 23, ROR = 24,
            JMP = 25, JSR = 26, RTS = 27, RTI = 28, BRK = 29, BIT = 30,
            BPL = 31, BMI = 32, BVC = 33, BVS = 34, BCC = 35, BCS = 36, BNE = 37, BEQ = 38,
            CLC = 39, SEC = 40, CLI = 41, SEI = 42, CLV = 43, CLD = 44, SED = 45,
            TAX = 46, TXA = 47, TAY = 48, TYA = 49, TSX = 50, TXS = 51,
            PHA = 52, PLA = 53, PHP = 54, PLP = 55, NOP = 56;

    static final int IMP = 0, ACC = 1, IMM = 2, ZP = 3, ZPX = 4, ZPY = 5,
            ABS = 6, ABSX = 7, ABSY = 8, INDX = 9, INDY = 10, REL = 11, IND = 12;

    static final int[] OP   = new int[256];
    static final int[] MODE = new int[256];
    static final int[] CYC  = new int[256];

    private static void def(int opcode, int id, int mode, int cyc) {
        OP[opcode] = id; MODE[opcode] = mode; CYC[opcode] = cyc;
    }

    static {
        // ---- 读-改-逻辑类：8 种寻址各一份 ----
        def(0x09, ORA, IMM, 2); def(0x05, ORA, ZP, 3); def(0x15, ORA, ZPX, 4);
        def(0x01, ORA, INDX, 6); def(0x11, ORA, INDY, 5); def(0x0D, ORA, ABS, 4);
        def(0x1D, ORA, ABSX, 4); def(0x19, ORA, ABSY, 4);

        def(0x29, AND, IMM, 2); def(0x25, AND, ZP, 3); def(0x35, AND, ZPX, 4);
        def(0x21, AND, INDX, 6); def(0x31, AND, INDY, 5); def(0x2D, AND, ABS, 4);
        def(0x3D, AND, ABSX, 4); def(0x39, AND, ABSY, 4);

        def(0x49, EOR, IMM, 2); def(0x45, EOR, ZP, 3); def(0x55, EOR, ZPX, 4);
        def(0x41, EOR, INDX, 6); def(0x51, EOR, INDY, 5); def(0x4D, EOR, ABS, 4);
        def(0x5D, EOR, ABSX, 4); def(0x59, EOR, ABSY, 4);

        def(0x69, ADC, IMM, 2); def(0x65, ADC, ZP, 3); def(0x75, ADC, ZPX, 4);
        def(0x61, ADC, INDX, 6); def(0x71, ADC, INDY, 5); def(0x6D, ADC, ABS, 4);
        def(0x7D, ADC, ABSX, 4); def(0x79, ADC, ABSY, 4);

        def(0xE9, SBC, IMM, 2); def(0xE5, SBC, ZP, 3); def(0xF5, SBC, ZPX, 4);
        def(0xE1, SBC, INDX, 6); def(0xF1, SBC, INDY, 5); def(0xED, SBC, ABS, 4);
        def(0xFD, SBC, ABSX, 4); def(0xF9, SBC, ABSY, 4);

        def(0xC9, CMP, IMM, 2); def(0xC5, CMP, ZP, 3); def(0xD5, CMP, ZPX, 4);
        def(0xC1, CMP, INDX, 6); def(0xD1, CMP, INDY, 5); def(0xCD, CMP, ABS, 4);
        def(0xDD, CMP, ABSX, 4); def(0xD9, CMP, ABSY, 4);

        // ---- 写类（无 IMM，周期已含跨界代价）----
        def(0x85, STA, ZP, 3); def(0x95, STA, ZPX, 4); def(0x81, STA, INDX, 6);
        def(0x91, STA, INDY, 6); def(0x8D, STA, ABS, 4); def(0x9D, STA, ABSX, 5);
        def(0x99, STA, ABSY, 5);

        def(0xA9, LDA, IMM, 2); def(0xA5, LDA, ZP, 3); def(0xB5, LDA, ZPX, 4);
        def(0xA1, LDA, INDX, 6); def(0xB1, LDA, INDY, 5); def(0xAD, LDA, ABS, 4);
        def(0xBD, LDA, ABSX, 4); def(0xB9, LDA, ABSY, 4);

        def(0xA2, LDX, IMM, 2); def(0xA6, LDX, ZP, 3); def(0xB6, LDX, ZPY, 4);
        def(0xAE, LDX, ABS, 4); def(0xBE, LDX, ABSY, 4);

        def(0xA0, LDY, IMM, 2); def(0xA4, LDY, ZP, 3); def(0xB4, LDY, ZPX, 4);
        def(0xAC, LDY, ABS, 4); def(0xBC, LDY, ABSX, 4);

        def(0x86, STX, ZP, 3); def(0x96, STX, ZPY, 4); def(0x8E, STX, ABS, 4);
        def(0x84, STY, ZP, 3); def(0x94, STY, ZPX, 4); def(0x8C, STY, ABS, 4);

        def(0xE0, CPX, IMM, 2); def(0xE4, CPX, ZP, 3); def(0xEC, CPX, ABS, 4);
        def(0xC0, CPY, IMM, 2); def(0xC4, CPY, ZP, 3); def(0xCC, CPY, ABS, 4);

        // ---- 内存/寄存器自增自减 ----
        def(0xE6, INC, ZP, 5); def(0xF6, INC, ZPX, 6); def(0xEE, INC, ABS, 6); def(0xFE, INC, ABSX, 7);
        def(0xC6, DEC, ZP, 5); def(0xD6, DEC, ZPX, 6); def(0xCE, DEC, ABS, 6); def(0xDE, DEC, ABSX, 7);
        def(0xE8, INX, IMP, 2); def(0xC8, INY, IMP, 2);
        def(0xCA, DEX, IMP, 2); def(0x88, DEY, IMP, 2);

        // ---- 移位 ----
        def(0x0A, ASL, ACC, 2); def(0x06, ASL, ZP, 5); def(0x16, ASL, ZPX, 6);
        def(0x0E, ASL, ABS, 6); def(0x1E, ASL, ABSX, 7);
        def(0x4A, LSR, ACC, 2); def(0x46, LSR, ZP, 5); def(0x56, LSR, ZPX, 6);
        def(0x4E, LSR, ABS, 6); def(0x5E, LSR, ABSX, 7);
        def(0x2A, ROL, ACC, 2); def(0x26, ROL, ZP, 5); def(0x36, ROL, ZPX, 6);
        def(0x2E, ROL, ABS, 6); def(0x3E, ROL, ABSX, 7);
        def(0x6A, ROR, ACC, 2); def(0x66, ROR, ZP, 5); def(0x76, ROR, ZPX, 6);
        def(0x6E, ROR, ABS, 6); def(0x7E, ROR, ABSX, 7);

        // ---- 跳转 / 调用 ----
        def(0x4C, JMP, ABS, 3); def(0x6C, JMP, IND, 5);
        def(0x20, JSR, ABS, 6);
        def(0x60, RTS, IMP, 6); def(0x40, RTI, IMP, 6); def(0x00, BRK, IMP, 7);
        def(0x24, BIT, ZP, 3); def(0x2C, BIT, ABS, 4);

        // ---- 分支 ----
        def(0x10, BPL, REL, 2); def(0x30, BMI, REL, 2);
        def(0x50, BVC, REL, 2); def(0x70, BVS, REL, 2);
        def(0x90, BCC, REL, 2); def(0xB0, BCS, REL, 2);
        def(0xD0, BNE, REL, 2); def(0xF0, BEQ, REL, 2);

        // ---- 标志 / 传送 / 栈 ----
        def(0x18, CLC, IMP, 2); def(0x38, SEC, IMP, 2);
        def(0x58, CLI, IMP, 2); def(0x78, SEI, IMP, 2);
        def(0xB8, CLV, IMP, 2); def(0xD8, CLD, IMP, 2); def(0xF8, SED, IMP, 2);

        def(0xAA, TAX, IMP, 2); def(0x8A, TXA, IMP, 2);
        def(0xA8, TAY, IMP, 2); def(0x98, TYA, IMP, 2);
        def(0xBA, TSX, IMP, 2); def(0x9A, TXS, IMP, 2);

        def(0x48, PHA, IMP, 3); def(0x68, PLA, IMP, 4);
        def(0x08, PHP, IMP, 3); def(0x28, PLP, IMP, 4);

        def(0xEA, NOP, IMP, 2);
    }
}
//（注：内容由AI生成）
