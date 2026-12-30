package dev.rsl.logic;

import java.util.Map;

/** A pulse is shaped at each receiver, after equalising the clock.
 * One diode per vertical step, per twelve-block column, and a compensating
 * number in the branch. No combinational connection between storage planes. */
final class GridClock {
    private final StatePlan plan;
    private final LogicGraph graph;
    private final LogicGrid grid;
    private final RegisterPlanes.Feed feed;
    private final int columns,rows,length,base,firstY,stride;
    GridClock(LogicGrid grid,LogicGraph graph,StatePlan plan) {
        this.grid=grid;
        this.plan=plan;
        this.graph=graph;
        int count=plan.registers().size();
        columns=Math.min(grid.columns(),count);
        rows=Math.ceilDiv(count,columns);
        stride=Math.min(4,grid.height/rows);
        firstY=(grid.height-1-(rows-1)*stride)/2;
        length=columns+Math.ceilDiv(columns,10)+2;
        base=Math.ceilDiv(length+9,12);
        feed=new RegisterPlanes.Feed(rows,stride*3,length+1);
    }
    int pad(int index) { return grid.point(2+2*(index%columns),firstY+(index/columns)*stride,0); }
    int rows() { return rows; }
    int delay() { return feed.delay()+2*(columns+base); }
    int read() { return delay()+8; }

    /** The 6gt delayed branch must transmit a legal 5gt low as well.
     * A single 3rt repeater can swallow it after a long high. */
    static void edgeDelay(Layout board,int x,int y) {
        board.wire(x-2,y,-10);
        board.repeater(x-2,y,-9,"north",1);
        board.wire(x-2,y,-8);
        board.repeater(x-1,y,-8,"west",2);
    }

    void build(Layout board) {
        var clk=graph.ports.get(plan.clock());
        int trunk=-12-length;
        board.baseY(firstY*3);
        feed.build(board,Map.of(plan.clock(),new RegisterPlanes.Tap(6,clk)),plan.clock());
        board.baseY(0);
        for(int row=0;row<rows;row++) {
            int count=Math.min(columns,plan.registers().size()-row*columns);
            int y=1+3*(firstY+row*stride);
            board.stage(clk,clk.name(),"clock.distribute");
            for(int x=6;x<=count*12;x++) {
                if(x%12==8)board.repeater(x,y,trunk,"west",1);
                else board.wire(x,y,trunk);
            }
            for(int j=0;j<count;j++) {
                int x=12*(j+1);
                var reg=plan.registers().get(row*columns+j);
                var read=graph.nodes.get(reg.read());
                board.stage(reg.source(),read.name(),"clock.compensate");
                int diodes=columns-1-j+base;
                for(int i=1,k=1;i<=length;i++) {
                    if(i==k*length/diodes) {
                        board.repeater(x,y,trunk+i,"north",1);
                        k++;
                    } else board.wire(x,y,trunk+i);
                }
                board.stage(reg.source(),read.name(),"clock.rising");
                board.line(x-2,y,-11,x,-11);
                board.wire(x,y,-10);
                board.repeater(x,y,-9,"north",1);
                edgeDelay(board,x,y);
                board.comparator(x,y,-8,"north","subtract");
                board.line(x,y,-7,x,-4);
                board.comparator(x,y,-3,"north","subtract");
                board.stage(read.origin(),read.name(),"register");
                board.put(x,y,-2,"waxed_copper_bulb",Map.of("lit",Boolean.toString(reg.initial()),"powered","false"));
                board.comparator(x,y,-1,"north","compare");
                board.stage(reg.source(),graph.nodes.get(reg.inhibit()).name(),"register.inhibit");
                board.line(x+6,y,-1,x+6,-3);
                board.line(x+5,y,-3,x+2,-3);
                board.repeater(x+1,y,-3,"east",1);
            }
        }
    }
}
