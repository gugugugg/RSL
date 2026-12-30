package dev.rsl.logic;

import dev.rsl.core.Json;
import dev.rsl.core.Semantics;
import dev.rsl.lang.SyntaxError;

import java.util.*;

/** Fan-out along +Z, isolated repeater taps and eastbound bridges three cells above every other bus. */
final class GateArray {
    private static final int PITCH=14;
    private static final int RESTORE=12;
    private static final int ROW=6;
    private final LogicGraph graph;
    private final Layout board;
    private final Map<Integer,Lane> lanes=new LinkedHashMap<>();
    private final List<Object> ir=new ArrayList<>();
    private final List<Object> probes=new ArrayList<>();
    private final StatePlan plan;
    private final Map<Integer,StatePlan.Register> bank=new LinkedHashMap<>();
    private final List<Object> storage=new ArrayList<>();
    private int rows;
    private int settle;
    private int control;
    private int baseY;
    private int inputDelay;
    private boolean keepPlanes;
    private int widest;
    private final Map<String,RegisterPlanes.Tap> inputs=new LinkedHashMap<>();
    private static final class Lane {
        final int id,x,z;
        int last,ready;
        int earliestRegisterChange=Integer.MAX_VALUE;
        Lane(int id,int x,int z) { this.id=id; this.x=x; this.z=z; last=z; }
        void reach(int end) { last=Math.max(last,end); }
        int arrival(int tap) { return ready+2*(tap/RESTORE-z/RESTORE); }
    }

    private GateArray(LogicGraph graph,String instance,StatePlan plan) {
        this(graph,new Layout(instance,graph.channels),plan);
    }

    private GateArray(LogicGraph graph,Layout board,StatePlan plan) {
        this.graph=graph;
        this.board=board;
        widest=plan==null?0:plan.registers().size();
        this.plan=plan;
        if(plan!=null)for(var reg:plan.registers())bank.put(reg.read(),reg);
    }

    static Synthesizer.Template lower(LogicGraph graph,String instance) {
        return new GateArray(graph,instance,null).assemble(instance);
    }
    static Synthesizer.Template lower(LogicGraph graph,String instance,StatePlan plan) {
        var array=new GateArray(graph,instance,plan);
        if(plan!=null && !graph.roms.isEmpty()) {
            var outputs=new HashSet<Integer>();
            for(var out:graph.outputs) {
                array.mark(out.id(),outputs);
                for(int id:outputs) {
                    var node=graph.nodes.get(id);
                    if(node.kind().equals("input"))
                        throw Synthesizer.error(out.origin(),"MIXED_CLOCK_PATH "+node.name()+" -> "+out.name());
                }
            }
            return GridArray.lower(graph,instance,plan);
        }
        try { return array.assemble(instance); }
        catch(SyntaxError original) {
            if(plan==null || !Semantics.isV4() || !original.code().equals("TIMING_UNSAT"))throw original;
            return GridArray.lower(graph,instance,plan);
        }
    }

    static Synthesizer.Template stacked(LogicGraph graph,String instance,StatePlan plan) {
        var array=new GateArray(graph,instance,plan);
        array.keepPlanes=true;
        return array.assemble(instance);
    }

    private void mark(int id,Set<Integer> used) {
        if(!used.add(id))return;
        var n=graph.nodes.get(id);
        if(n.kind().equals("nand")) {mark(n.a(),used);mark(n.b(),used);}
    }

    private Synthesizer.Template assemble(String instance) {
        List<StatePlan> planes=plan!=null && Semantics.isV4()?RegisterPlanes.split(graph,plan):List.of();
        if(planes.size()<2) {
            planLanes();
            checkClock(List.of(this));
            place();
        } else {
            var feed=new RegisterPlanes.Feed(planes.size());
            inputDelay=feed.delay();
            widest=0;
            var boards=new ArrayList<GateArray>();
            for(int i=0;i<planes.size();i++) {
                var plane=new GateArray(graph,board,planes.get(i));
                plane.inputDelay=inputDelay;
                plane.baseY=feed.y(i);
                widest=Math.max(widest,plane.bank.size());
                plane.planLanes();
                boards.add(plane);
            }
            checkClock(boards);
            if(!keepPlanes && GridArray.reducesHeight(graph,plan,feed.y(planes.size()-1)+8)) {
                try { return GridArray.lower(graph,instance,plan); }
                catch(SyntaxError e) {
                    if(!Set.of("TIMING_UNSAT","ROUTING_INCOMPLETE").contains(e.code()))throw e;
                }
            }
            for(var plane:boards) {
                board.baseY(plane.baseY);
                plane.place();
                control=Math.max(control,plane.control);
                settle=Math.max(settle,plane.settle);
                ir.addAll(plane.ir);
                probes.addAll(plane.probes);
                storage.addAll(plane.storage);
                if(plane.baseY==0)inputs.putAll(plane.inputs);
                else if(!inputs.equals(plane.inputs))throw Synthesizer.error(plan.contract(),"LOGIC_PORT 分层输入未对齐");
            }
            board.baseY(0);
            feed.build(board,inputs,plan.clock());
        }
        return finish(instance,planes.size());
    }

    private void planLanes() {
        var used=new HashSet<Integer>();
        for(var out:graph.outputs) {
            if(inputDelay>0 && !bank.containsKey(out.id()))continue;
            mark(out.id(),used);
            if(plan!=null && Semantics.isV4()) for(int id:used) {
                var node=graph.nodes.get(id);
                if(node.kind().equals("input"))
                    throw Synthesizer.error(out.origin(),"MIXED_CLOCK_PATH "+node.name()+" -> "+out.name()+
                            " 直通输出需要独立的组合部件或显式寄存读");
            }
        }
        if(inputDelay==0)for(var selector:graph.selectors)mark(selector.result(),used);
        else { used.add(0);used.add(1); } // Keep all input and clock columns aligned.
        for(var reg:bank.values()) {mark(reg.read(),used);mark(reg.inhibit(),used);}
        // A different constant-folding result must not move the input edge of a
        // free combinational board. Keep IDs and evaluation order unchanged.
        boolean inputEdge=plan==null && Semantics.isV4() &&
                graph.ports.values().stream().noneMatch(p->p.at()!=null);
        int nextInput=0, nextInternal=0;
        if(inputEdge)for(var node:graph.nodes)if(node.kind().equals("input"))nextInternal++;
        int clockTaps=0;
        for(int i=0;i<graph.nodes.size();i++) {
            var n=graph.nodes.get(i);
            if(plan!=null && n.kind().equals("input") && plan.clock().equals(n.name())) {
                if(used.contains(i))throw Synthesizer.error(n.origin(),"CLOCK_AS_DATA "+n.name());
                continue;
            }
            if(!used.contains(i) && !n.kind().equals("input"))continue;
            int z=n.kind().equals("nand")?ROW*(rows++)+2:0;
            int column=inputEdge?(n.kind().equals("input")?nextInput++:nextInternal++):lanes.size();
            var line=new Lane(i,column*PITCH,z);
            lanes.put(i,line);
            if(bank.containsKey(i))line.earliestRegisterChange=line.ready=2*(++clockTaps)+8;
            if(!n.kind().equals("nand"))continue;
            var a=lanes.get(n.a());
            var b=lanes.get(n.b());
            a.reach(z);
            b.reach(z+3);
            line.reach(z+3);
            line.ready=Math.max(delay(a,line,z),delay(b,line,z+3));
            line.earliestRegisterChange=Math.min(earliest(a,line,z),earliest(b,line,z+3));
        }
        int returnRow=ROW*(rows+1)+2;
        for(var reg:bank.values()) {
            lanes.get(reg.inhibit()).reach(returnRow);
            returnRow+=ROW;
        }
    }

    /** Find the limiting receiver across every plane before allocating bridge or fan-out cells. */
    private void checkClock(List<GateArray> boards) {
        if(plan==null || !Semantics.isV4())return;
        StatePlan.Register critical=null;
        int longest=0;
        for(var plane:boards)for(var reg:plane.bank.values()) {
            int time=plane.feedback(plane.lanes.get(reg.inhibit()),plane.lanes.get(reg.read()),false);
            if(time>longest) { longest=time; critical=reg; }
        }
        if(critical!=null) {
            try { ClockContracts.satisfy(plan.timing(),minimum(longest)); }
            catch(IllegalArgumentException ex) {
                throw Synthesizer.error(critical.source(),ex.getMessage()+" clockedCopperNand "+
                        graph.nodes.get(critical.read()).name()+" feedback="+longest+"gt");
            }
        }
    }

    private void place() {
        for(var lane:lanes.values())build(lane);
        if(plan!=null)registerClock();
        var offset=new HashMap<Integer,Integer>();
        for(var o:graph.outputs) {
            if(inputDelay>0 && !bank.containsKey(o.id()))continue;
            var line=lanes.get(o.id());
            if(bank.containsKey(line.id) && !offset.containsKey(line.id)) {
                board.port(o.name(),line.x,1,0,"-X");
                probes.add(Json.obj("name",o.name(),"node",o.id(),"estimatedValidAfterGt",line.ready+inputDelay));
                offset.put(o.id(),1);
                settle=Math.max(settle,line.ready+inputDelay);
                continue;
            }
            int z=line.last;
            int k=offset.merge(o.id(),1,Integer::sum);
            board.stage(o.origin(),o.name(),"output");
            // Distinct pins for an aliased expression. Continue the same signal beyond the final tap.
            int extension=(z+3)%RESTORE==0?4:3;
            for(int j=1;j<=extension;j++) {
                int next=z+j;
                if(next%RESTORE==0)board.repeater(line.x,1,next,"north",1);
                else board.wire(line.x,1,next);
            }
            line.last=z+extension;
            board.port(o.name(),line.x,1,line.last,"+X");
            int ready=line.arrival(line.last);
            probes.add(Json.obj("name",o.name(),"node",o.id(),"tap",k,"estimatedValidAfterGt",ready));
            settle=Math.max(settle,ready);
        }
    }

    private Synthesizer.Template finish(String instance,int planes) {
        var result=Json.obj("kind",plan==null?"combinational":"stateMachine","instance",instance,
                "implementation",plan==null?"isolatedNand":"clockedCopperNand",
                "nodes",ir,"outputs",probes,"estimatedSettleGt",settle,"warmupGt",Math.max(settle,control+inputDelay)+4);
        if(inputDelay>0) {
            result.addProperty("planes",planes);
            result.addProperty("inputDelayGt",inputDelay);
        }
        if(!graph.selectors.isEmpty())result.add("selectors",Json.GSON.toJsonTree(graph.selectors));
        if(plan!=null) {
            var minimum=minimum(control);
            try { ClockContracts.satisfy(plan.timing(),minimum); }
            catch(IllegalArgumentException e) { throw Synthesizer.error(plan.contract(),e.getMessage()+" "+minimum); }
            result.add("registers",Json.GSON.toJsonTree(storage));
            result.addProperty("clock",plan.clock());
            result.add("timingGt",Json.GSON.toJsonTree(plan.timing()));
            result.add("estimatedRequiredGt",Json.GSON.toJsonTree(minimum));
        }
        return board.finish(result);
    }

    private Map<String,Integer> minimum(int feedback) {
        return Map.of("setup",feedback+2,"hold",2*widest+10,"validAfter",settle,
                "minPeriod",Math.max(settle+2,feedback+2),"minHigh",5,"minLow",5);
    }

    // A three-tick input diode sustains both phases long enough to prevent
    // eight torch turn-offs in sixty game ticks, including on reconvergent paths.
    static int inverterDelay() { return Semantics.isV4()?3:1; }
    private static int delay(Lane source,Lane target,int z) {
        // One tap repeater, one repeater per bridge span, an input diode and a torch.
        return source.arrival(z)+2*((target.x-source.x)/PITCH+2+inverterDelay());
    }

    private static int earliest(Lane source,Lane target,int z) {
        return source.earliestRegisterChange==Integer.MAX_VALUE?Integer.MAX_VALUE:
                source.earliestRegisterChange+(delay(source,target,z)-source.ready);
    }

    private void build(Lane lane) {
        var n=graph.nodes.get(lane.id);
        board.stage(n.origin(),n.name(),n.kind());
        switch(n.kind()) {
            case "input" -> {
                if(inputDelay==0)board.port(n.name(),lane.x,1,0,"-Z");
                else inputs.put(n.name(),new RegisterPlanes.Tap(lane.x,n.origin()));
            }
            case "constant" -> {
                if(lane.id==1)board.put(lane.x,1,-1,"redstone_block",Map.of());
            }
            case "register" -> {
                var reg=bank.get(lane.id);
                board.put(lane.x,1,-2,"waxed_copper_bulb",Map.of("lit",Boolean.toString(reg.initial()),"powered","false"));
                board.comparator(lane.x,1,-1,"north","compare");
            }
            case "nand" -> {
                bridge(lanes.get(n.a()),lane,lane.z);
                if(n.a()!=n.b())bridge(lanes.get(n.b()),lane,lane.z+3);
            }
            default -> throw Synthesizer.error(n.origin(),"STORAGE_MISSING "+n.name());
        }
        board.stage(n.origin(),n.name(),"fanout");
        for(int z=lane.z;z<=lane.last;z++) {
            if(z!=0 && z%RESTORE==0)board.repeater(lane.x,1,z,"north",1);
            else board.wire(lane.x,1,z);
        }
        var node=Json.obj("id",lane.id,"op",n.kind(),"name",n.name(),"in",
                n.kind().equals("nand")?List.of(n.a(),n.b()):List.of(),
                "busX",lane.x,"firstZ",lane.z,"lastTapZ",lane.last,"estimatedReadyGt",lane.ready+inputDelay,
                "source",n.origin().span());
        if(inputDelay>0)node.addProperty("busY",baseY+1);
        ir.add(node);
    }

    private void registerClock() {
        int first=lanes.get(plan.registers().getFirst().read()).x;
        int last=lanes.get(plan.registers().getLast().read()).x;
        var clk=graph.ports.get(plan.clock());
        board.stage(clk,clk.name(),"clock.distribute");
        if(inputDelay==0)board.port(clk,first-6,1,-11,"-Z");
        else inputs.put(clk.name(),new RegisterPlanes.Tap(first-6,clk));
        for(int x=first-6;x<=last;x++) {
            if((x-first+4)%PITCH==0)board.repeater(x,1,-11,"west",1);
            else board.wire(x,1,-11);
        }
        for(var reg:bank.values()) {
            var read=lanes.get(reg.read());
            int x=read.x;
            board.stage(reg.source(),graph.nodes.get(read.id).name(),"clock.rising");
            board.wire(x,1,-10);
            board.repeater(x,1,-9,"north",1);
            if(Semantics.isV4())GridClock.edgeDelay(board,x,1);
            else {
                board.line(x-2,1,-10,x-2,-8);
                board.repeater(x-1,1,-8,"west",3);
            }
            board.comparator(x,1,-8,"north","subtract");
            board.line(x,1,-7,x,-4);
            board.comparator(x,1,-3,"north","subtract");
            board.stage(reg.source(),graph.nodes.get(read.id).name(),"register.inhibit");
            var inhibit=lanes.get(reg.inhibit());
            int delay=feedback(inhibit,read,true);
            control=Math.max(control,delay);
            // The previous cycle must have settled before the next pulse, and the newly stored
            // bits must not return to any inhibit input while that pulse can still write a bulb.
            int period=plan.timing().get("minPeriod");
            long nextChange=inhibit.earliestRegisterChange==Integer.MAX_VALUE?Long.MAX_VALUE:
                    (long)period+inhibit.earliestRegisterChange+(delay-inhibit.ready);
            if(delay+2<=period) {
                try {
                    ClockContracts.transfer(plan.clock(),plan.clock(),new ClockContracts.Window(delay,nextChange-1),
                            period,2,read.ready+2,0,0);
                } catch(IllegalArgumentException ex) {
                    throw Synthesizer.error(reg.source(),ex.getMessage());
                }
            }
            storage.add(Json.obj("old",reg.read(),"next",reg.next(),"inhibit",reg.inhibit(),"initial",reg.initial(),
                    "storage",List.of(x,baseY+1,-2),"readGt",read.ready+inputDelay,"estimatedFeedbackGt",delay,"source",reg.source().span()));
        }
    }

    /** Return high above the feed-forward network, then descend to a full-strength subtractor side pin. */
    private int feedback(Lane source,Lane target,boolean emit) {
        int x=source.x,z=source.last,end=target.x+4;
        int delay=source.arrival(z);
        if(emit) {
            board.repeater(x-1,1,z,"east",1);
            for(int i=0;i<=3;i++)board.wire(x-2-i,i+1,z);
        }
        for(int p=x-6;p>=end;p--) {
            if((x-p-6)%PITCH==0) {
                if(emit)board.repeater(p,4,z,"east",1);
                delay+=2;
            } else if(emit)board.wire(p,4,z);
        }
        if(emit)for(int i=1;i<=3;i++)board.wire(end,4+i,z-i);
        for(int row=z-4;row>=3;row--) {
            if(row==4 || row>6 && (z-4-row)%RESTORE==0) {
                if(emit)board.repeater(end,7,row,"south",1);
                delay+=2;
            } else if(emit)board.wire(end,7,row);
        }
        if(emit) {
            for(int i=1;i<=6;i++)board.wire(end,7-i,3-i);
            board.wire(end-1,1,-3);
            board.wire(end-2,1,-3);
            board.repeater(end-3,1,-3,"east",1);
        }
        return delay+4; // fixed repeaters at both ends
    }

    private void bridge(Lane from,Lane to,int z) {
        int x=from.x;
        int end=to.x;
        board.repeater(x+1,1,z,"west",1);
        for(int i=0;i<=3;i++)board.wire(x+2+i,i+1,z);
        for(int p=x+6;p<=end-7;p++) {
            if((p-x-6)%PITCH==0)board.repeater(p,4,z,"west",1);
            else board.wire(p,4,z);
        }
        for(int i=1;i<=3;i++)board.wire(end-7+i,4-i,z);
        board.repeater(end-3,1,z,"west",inverterDelay());
        board.stone(end-2,1,z);
        board.torch(end-1,1,z,"east");
    }
}
