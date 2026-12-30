package dev.rsl.logic;

import dev.rsl.lang.Ast;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Fixed 256 x 16 read-only board. The west edge meets the grid on a six-block pitch.
 * Address bits 0..3 select a row, 4..7 select a floor. Only the code torches vary. */
final class GridRom {
    static final int ADDRESS=8, BITS=16, WORDS=1<<ADDRESS;
    // Worst paths through the fully populated board are 36 and 38 two-tick stages.
    // The interface allows 84 gt from the last address pad to settled output dust.
    static final int DELAY=84;
    private static final int PITCH=6, FIRST_ROW=14, DATA=8*PITCH;
    private static final String BASE="light_gray_concrete", DARK="gray_concrete", LIGHT="sea_lantern";
    private static final String[] GROUP={"white_concrete","cyan_concrete","yellow_concrete","red_concrete"};
    // Names give the direction of propagation. A repeater's facing points back to its input.
    private static final String EAST="west", WEST="east", SOUTH="north", NORTH="south";

    private final Layout board;
    private final int x0,y0,z0;
    private final Ast.Node source;
    private final String name;

    private GridRom(Layout board,int x0,int y0,int z0,Ast.Node source) {
        this.board=board;
        this.x0=x0;
        this.y0=y0;
        this.z0=z0;
        this.source=source;
        Ast.Node table=source instanceof Ast.Call call?call.args().getFirst().value():source;
        name=table instanceof Ast.Name n?n.name():"rom";
    }

    static void emit(Layout board,int x0,int y0,int z0,List<BigInteger> words,Ast.Node source) {
        var rom=new GridRom(board,x0,y0,z0,source);
        for(int i=0;i<24;i++)rom.tower(i);
        for(int bit=0;bit<4;bit++)rom.address(-4,bit);
        for(int row=0;row<16;row++)rom.selectRow(row);
        for(int floor=-8;floor<8;floor++) {
            rom.selectPage(floor);
            for(int bit=0;bit<16;bit++)rom.data(8*floor,bit);
        }
        // Keep even the emission order of every fixed support and wire independent of the image.
        for(int a=0;a<256;a++)rom.word(a);
        for(int a=0;a<256;a++)rom.code(a,words.get(a));
    }

    private static int rowX(int a) { return FIRST_ROW+3*(a&15); }
    private static int pageY(int a) { return 8*((a>>4)-(a>=128?16:0)); }

    static List<Integer> slot(int x0,int y0,int z0,int address,int bit) {
        return List.of(x0+rowX(address)+1,y0+pageY(address)-3,z0+DATA+PITCH*bit);
    }

    private void block(int x,int y,int z,String material) {
        board.put(x0+x,y0+y,z0+z,material,Map.of());
    }
    private void torch(int x,int y,int z,String facing) {
        board.torch(x0+x,y0+y,z0+z,facing);
    }
    private void wire(int x,int y,int z) { line(x,y,z,null,BASE); }
    private void line(int x,int y,int z,String facing) { line(x,y,z,facing,BASE); }
    private void line(int x,int y,int z,String facing,String base) {
        block(x,y-1,z,base);
        if(facing==null)block(x,y,z,"redstone_wire");
        else board.put(x0+x,y0+y,z0+z,"repeater",Map.of("facing",facing,"delay","1"));
    }

    /** Inputs fan out from the middle floor. Outputs converge on the same level. */
    private void tower(int i) {
        int z=i*PITCH;
        boolean read=i>=8;
        String pin=read?".data["+(i-8)+"]":".address["+i+"]";
        board.stage(source,name+pin,read?"rom.data":"rom.address");
        line(0,0,z,read?WEST:EAST,read?GROUP[(i-8)/4]:"lime_concrete");
        if(i<4) {
            for(int x=1;x<=7;x++)wire(x,Math.max(-4,1-x),z);
            return;
        }
        wire(1,0,z);
        wire(1,0,z-1);
        for(int x=1;x<=6;x++)wire(x,0,z-2);
        wire(6,0,z-1);
        for(int floor=-8;floor<8;floor++) {
            int y=floor*8;
            wire(6,y,z);
            line(7,y,z,read?WEST:null);
            if(floor==7)break;
            for(int step=1;step<=3;step++)wire(6-step,y+step,z);
            wire(3,y+4,z+1);
            wire(3,y+5,z+2);
            wire(5,y+5,z+2);
            wire(6,y+6,z+2);
            wire(6,y+7,z+1);
            line(4,y+5,z+2,(floor<0)==read?EAST:WEST);
        }
    }

    /** True and complemented rails for one address bit. The low rails serve all rows. */
    private void address(int y,int bit) {
        board.stage(source,name+".address["+bit+"]","rom.address");
        int z=bit*PITCH,sign=bit<4?1:-1;
        wire(8,y,z);
        wire(8,y,z+sign);
        block(8,y,z+2*sign,BASE);
        torch(8,y,z+3*sign,bit<4?"south":"north");
        line(9,y,z,EAST);
        wire(9,y,z+3*sign);
        for(int x=10;x<=(bit<4?rowX(15):11);x++) {
            String relay=x==22 || x==37 || x==52?EAST:null;
            line(x,y,z,relay,"green_concrete");
            line(x,y,z+3*sign,relay,"blue_concrete");
        }
    }

    private void selectRow(int index) {
        board.stage(source,name+".row["+index+"]","rom.row");
        int x=rowX(index);
        for(int bit=0;bit<4;bit++)
            torch(x,-5,bit*PITCH+((index&(1<<bit))!=0?1:4),"south");
        for(int z=1;z<=37;z++)line(x,-6,z,z==15 || z==31?SOUTH:null);
        for(int floor=-8;floor<8;floor++) {
            int y=floor*8-2;
            wire(x,y,42);
            if(floor==7)break;
            for(int k=1;k<=4;k++)wire(x,y+k,42-k);
            wire(x+1,y+5,38);
            line(x+1,y+5,39,floor < -1?NORTH:SOUTH);
            for(int k=0;k<3;k++)wire(x+1,y+5+k,40+k);
        }
    }

    private void selectPage(int floor) {
        int y=floor*8;
        for(int bit=4;bit<8;bit++) {
            address(y,bit);
            torch(11,y-1,bit*PITCH-((floor&(1<<(bit-4)))!=0?1:4),"north");
        }
        board.stage(source,name+".page["+(floor&15)+"]","rom.page");
        for(int z=20;z<=42;z++)line(11,y-2,z,z==30 || z==42?SOUTH:null);
        block(11,y-2,43,BASE);
        torch(11,y-2,44,"south");
        for(int x=11;x<=rowX(15);x++)line(x,y,44,x==25 || x==40 || x==55?EAST:null);
    }

    private void data(int y,int bit) {
        board.stage(source,name+".data["+bit+"]","rom.data");
        int z=DATA+PITCH*bit;
        for(int x=8;x<=11;x++)wire(x,y+8-x,z);
        for(int x=12;x<=rowX(15)+1;x++)line(x,y-4,z,x==16 || x==31 || x==46?WEST:null);
    }

    /** Either mismatch powers the row and suppresses every populated slot on it. */
    private void word(int a) {
        int x=rowX(a),y=pageY(a);
        board.stage(source,name+"["+a+"]","rom.word");
        torch(x,y-1,45,"south");
        for(int z=43;z<DATA+16*PITCH;z++) {
            String base=BASE;
            if(z>=DATA) {
                int bit=(z-DATA)/PITCH,offset=(z-DATA)%PITCH;
                if(offset==0)base=GROUP[bit/4];
                else if(offset<=4)base=offset==1+bit%4?LIGHT:DARK;
                else base="black_concrete";
            }
            boolean relay=z==43 || z>=59 && (z-59)%15==0;
            line(x,y-2,z,relay?SOUTH:null,base);
        }
        for(int bit=0;bit<8;bit++) {
            String color=bit<4?"lime_concrete":"orange_concrete";
            block(x,y-3,144+bit,(a&(1<<bit))!=0?color:DARK);
        }
        block(x,y-3,152,LIGHT);
    }

    private void code(int a,BigInteger word) {
        for(int bit=0;bit<16;bit++)if(word.testBit(bit)) {
            var p=slot(x0,y0,z0,a,bit);
            board.stage(source,name+"["+a+"]["+bit+"]","rom.slot");
            board.torch(p.get(0),p.get(1),p.get(2),"east");
        }
    }
}
