package dev.rsl.logic;

import java.util.*;

/** Independent feedback cones can share the same horizontal footprint.
 * Shared combinational terms are placed again on each plane. A dependency on
 * another stored bit always joins the two bits before anything is placed. */
final class RegisterPlanes {
    private static final int HEIGHT=10;
    private final int[] parent;

    private RegisterPlanes(int size) {
        parent=new int[size];
        Arrays.setAll(parent,i->i);
    }

    private int root(int i) {
        while(parent[i]!=i) {
            parent[i]=parent[parent[i]];
            i=parent[i];
        }
        return i;
    }

    private int join(int a,int b) {
        if(a<0)return b;
        if(b<0)return a;
        return parent[root(b)]=root(a);
    }

    static List<StatePlan> split(LogicGraph graph,StatePlan plan) {
        // Keep the single-board mapping for combinational or aliased outputs.
        var ports=new HashSet<Integer>();
        for(var pin:graph.outputs)
            if(!graph.nodes.get(pin.id()).kind().equals("register") || !ports.add(pin.id()))return List.of(plan);
        var groups=new RegisterPlanes(graph.nodes.size());
        var ref=new int[graph.nodes.size()];
        for(int i=0;i<ref.length;i++) {
            var node=graph.nodes.get(i);
            ref[i]=switch(node.kind()) {
                case "register" -> i;
                case "nand" -> groups.join(ref[node.a()],ref[node.b()]);
                default -> -1;
            };
        }
        for(var r:plan.registers())groups.join(r.read(),ref[r.inhibit()]);
        var byRoot=new LinkedHashMap<Integer,List<StatePlan.Register>>();
        for(var r:plan.registers())byRoot.computeIfAbsent(groups.root(r.read()),k->new ArrayList<>()).add(r);
        // The common feed costs time. Preserve the original board when it
        // can meet a tighter output deadline than the layered realization.
        int delay=new Feed(byRoot.size()).delay();
        for(var group:byRoot.values()) {
            int ordinal=0;
            for(var reg:group) {
                int ready=delay+8+2*(++ordinal);
                if(ports.contains(reg.read()) && (ready>plan.timing().get("validAfter") ||
                        ready+2>plan.timing().get("minPeriod")))return List.of(plan);
            }
        }
        return byRoot.values().stream().map(regs->
                new StatePlan(plan.clock(),plan.timing(),List.copyOf(regs),plan.contract())).toList();
    }

    private static final int GAP=3;
    record Tap(int x,dev.rsl.lang.Ast.Node source) {}
    record Feed(int count,int height,int offset) {
        Feed(int count) { this(count,HEIGHT,0); }
        int y(int level) { return height*level; }
        int start(int level) { return -18-GAP*count-level*(height+2)-offset; }
        // One trunk diode per storey. Every branch ends in a diode at the old
        // pin. Include both lateral dust cells in the longest first span.
        private int repeaters(int level) {
            return count-1-level+Math.ceilDiv(1-start(count-1)-offset,12);
        }
        int delay() { return 2*(repeaters(0)+1); }

        void build(Layout board,Map<String,Tap> inputs,String clock) {
            for(var entry:inputs.entrySet()) {
                String name=entry.getKey();
                int x=entry.getValue().x(),bus=x-GAP;
                boolean clk=clock.equals(name);
                int end=clk?-12-offset:-1;
                board.stage(entry.getValue().source(),name,clk?"clock.feed":"input.feed");
                board.port(name,bus,1,start(0),"-X");
                board.wire(bus,1,start(0));
                for(int level=0;level<count;level++) {
                    int z=start(level),y=y(level)+1;
                    board.repeater(x-2,y,z,"west",1);
                    board.line(x-1,y,z,x,z);
                    int length=end-z,diodes=repeaters(level);
                    for(int i=1,k=1;i<=length;i++) {
                        if(i==k*length/diodes) {
                            board.repeater(x,y,z+i,"north",1);
                            k++;
                        } else board.wire(x,y,z+i);
                    }
                    if(level+1==count)break;
                    board.repeater(bus,y,z-1,"south",1);
                    for(int i=0;i<=height;i++)board.wire(bus,y+i,z-2-i);
                }
            }
        }
    }
}
