package dev.rsl.logic;

import dev.rsl.core.Json;
import java.util.*;

/** Physical realization of the existing NAND graph. The only state elements are
 * the recorded copper bulbs. All timing numbers come from the routed trees. */
final class GridArray {
    private final LogicGraph graph;
    private final StatePlan plan;
    private final String instance;
    private final BitSet live=new BitSet();
    private final List<LogicGrid.Site> outputs=new ArrayList<>();
    private final Map<Integer,LogicGrid.Site> reads=new LinkedHashMap<>();
    private final Map<Integer,LogicGrid.Site> feedback=new LinkedHashMap<>();
    private final List<Object> nodes=new ArrayList<>(),pins=new ArrayList<>(),storage=new ArrayList<>();
    private final Map<Integer,LogicGraph.Rom> bankOutputs=new HashMap<>();
    private final Map<LogicGraph.Rom,Integer> bankStarts=new LinkedHashMap<>();
    private final BitSet displays=new BitSet(),localReads=new BitSet();
    private LogicGrid grid;
    private GridClock clock;
    private Layout board;
    private int[] ready,earliest,steps;
    private boolean[] padSink;
    private int settle,control,segments;
    private int gates,io;
    private static final int NEVER=Integer.MAX_VALUE;

    private GridArray(LogicGraph graph,String instance,StatePlan plan) {
        this.graph=graph;
        this.instance=instance;
        this.plan=plan;
        for(var reg:plan.registers()) {
            live.set(reg.read());
            live.set(reg.inhibit());
        }
        for(var bank:graph.roms) {
            for(int id:bank.data()) { bankOutputs.put(id,bank);live.set(id); }
            for(int id:bank.address())live.set(id);
        }
        for(var output:graph.outputs)live.set(output.id());
        for(var selector:graph.selectors)live.set(selector.result());
        io=graph.outputs.size();
        for(int id=graph.nodes.size()-1;id>=0;id--) {
            var node=graph.nodes.get(id);
            if(node.kind().equals("input") && !node.name().equals(plan.clock())) {
                live.set(id);
                io++;
            }
            if(!live.get(id) || bankOutputs.containsKey(id))continue;
            if(node.kind().equals("nand")) {
                live.set(node.a());
                live.set(node.b());
                gates++;
            } else if(node.kind().equals("constant"))gates++;
        }
    }

    static boolean reducesHeight(LogicGraph graph,StatePlan plan,int current) {
        var array=new GridArray(graph,"",plan);
        var grid=new LogicGrid(array.gates,plan.registers().size(),array.io,0);
        return grid.height*3<current && new GridClock(grid,graph,plan).read()+2<=plan.timing().get("hold");
    }

    static Synthesizer.Template lower(LogicGraph graph,String instance,StatePlan plan) {
        var array=new GridArray(graph,instance,plan);
        return array.route();
    }

    private Synthesizer.Template route() {
        try {
            place(0);
        } catch(GridRouter.Unrouted tight) {
            try { place(1); }
            catch(GridRouter.Unrouted wider) {
                throw Synthesizer.error(plan.contract(),"ROUTING_INCOMPLETE "+wider.getMessage());
            }
        }
        return build();
    }

    private int ioPad(int i) {
        int col=i%grid.columns(),row=i/grid.columns();
        int rows=Math.ceilDiv(io,grid.columns());
        return grid.point(1+2*col,(2*row+1)*grid.height/(2*rows),grid.depth-1);
    }
    private void place(int widen) {
        reads.clear();
        feedback.clear();
        outputs.clear();
        bankStarts.clear();
        grid=new LogicGrid(gates,plan.registers().size(),io,widen,graph.roms.size());
        int z=1;
        for(var bank:graph.roms) {
            bankStarts.put(bank,grid.point(grid.width-1,(grid.height-1)/2,z));
            z+=27;
        }
        clock=new GridClock(grid,graph,plan);
        // Even a zero-length data route cannot shorten the clock tree or the bulb pulse.
        try {
            ClockContracts.satisfy(plan.timing(),Map.of("hold",clock.read()+2,"minHigh",5,"minLow",5,
                    "setup",0,"minPeriod",0,"validAfter",0));
        } catch(IllegalArgumentException e) { throw Synthesizer.error(plan.contract(),e.getMessage()); }
        var address=new HashMap<Integer,Integer>();
        int number=0;
        for(var reg:plan.registers())address.put(reg.read(),clock.pad(number++));
        int pad=0;
        for(int id=live.nextSetBit(0);id>=0;id=live.nextSetBit(id+1)) {
            var n=graph.nodes.get(id);
            var bank=bankOutputs.get(id);
            if(bank!=null) {
                int port=GridRom.ADDRESS+bank.data().indexOf(id);
                grid.add(id,bankStarts.get(bank)+grid.width*port);
                continue;
            }
            switch(n.kind()) {
                case "input" -> {
                    if(plan.clock().equals(n.name()))throw Synthesizer.error(n.origin(),"CLOCK_AS_DATA "+n.name());
                    grid.add(id,ioPad(pad++));
                }
                case "register" -> reads.put(id,grid.add(id,address.get(id)));
                case "constant" -> grid.add(id,-1);
                case "nand" -> grid.add(id,-1,n.a()==n.b()?new int[]{n.a()}:new int[]{n.a(),n.b()});
                default -> throw Synthesizer.error(n.origin(),"STORAGE_MISSING "+n.name());
            }
        }
        int sink=graph.nodes.size();
        for(var entry:bankStarts.entrySet()) {
            int pin=entry.getValue();
            for(int id:entry.getKey().address()) {
                grid.add(sink++,pin,id);
                pin+=grid.width;
            }
        }
        for(var reg:plan.registers())
            feedback.put(reg.read(),grid.add(sink++,address.get(reg.read())+1,reg.inhibit()));
        for(var out:graph.outputs)outputs.add(localReads.get(outputs.size()) ?
                reads.get(out.id()):grid.add(sink++,ioPad(pad++),out.id()));
        grid.layOut(instance);
    }

    private int x(int p) { return 6*grid.x(p); }
    private int y(int p) { return 1+3*grid.y(p); }
    private int z(int p) { return 6*grid.z(p); }
    private static int after(int time,int delay) { return time==NEVER?NEVER:time+delay; }

    private Synthesizer.Template build() {
        ready=new int[grid.volume];
        earliest=new int[grid.volume];
        Arrays.fill(earliest,NEVER);
        steps=new int[grid.volume];
        padSink=new boolean[grid.volume];
        for(int first:bankStarts.values())for(int i=0;i<GridRom.ADDRESS;i++)padSink[first+grid.width*i]=true;
        for(int i=0;i<outputs.size();i++) {
            if(localReads.get(i))continue;
            var pin=outputs.get(i);
            padSink[pin.center]=true;
            if(!bankStarts.isEmpty())displays.set(pin.center);
        }
        for(var pin:feedback.values())padSink[pin.center]=true;
        // First traverse the exact same geometry without allocating any blocks.
        for(var site:grid.sites)if(site.id<graph.nodes.size())emit(site);
        for(int i=0;i<outputs.size();i++) {
            var out=graph.outputs.get(i);
            int p=outputs.get(i).center;
            settle=Math.max(settle,ready[p]);
            pins.add(Json.obj("name",out.name(),"node",out.id(),"estimatedValidAfterGt",ready[p]));
        }
        // A second comparator can read a bulb independently of its feedback
        // bus. If crossing the board costs the output window, move that pin
        // next to storage and solve again without the obsolete output tree.
        if(localReads.isEmpty() && settle>plan.timing().get("validAfter")) {
            var nearby=new GridArray(graph,instance,plan);
            var tapped=new HashSet<Integer>();
            for(int i=0;i<outputs.size();i++) {
                int id=graph.outputs.get(i).id();
                if(reads.containsKey(id) && tapped.add(id))nearby.localReads.set(i);
            }
            if(!nearby.localReads.isEmpty()) {
                nearby.io-=nearby.localReads.cardinality();
                return nearby.route();
            }
        }
        var timing=checkClock();
        board=new Layout(instance,graph.channels);
        for(var site:grid.sites)if(site.id<graph.nodes.size())emit(site);
        clock.build(board);
        var roms=new ArrayList<Object>();
        for(var entry:bankStarts.entrySet()) {
            var bank=entry.getKey();
            int first=entry.getValue(),x=x(first)+1,y=y(first),z=z(first);
            GridRom.emit(board,x,y,z,bank.words(),new dev.rsl.lang.Ast.Name(bank.name(),bank.source()));
            var locations=new ArrayList<List<Integer>>();
            for(int address=0;address<GridRom.WORDS;address++)
                for(int bit=0;bit<GridRom.BITS;bit++)locations.add(GridRom.slot(x,y,z,address,bit));
            roms.add(Json.obj("name",bank.name(),"source",bank.source(),"origin",List.of(x,y,z),
                    "depth",GridRom.WORDS,"width",GridRom.BITS,"address",bank.address(),"data",bank.data(),
                    "words",bank.words(),"slotOrder","address,lsb-first","slots",locations,"accessGt",GridRom.DELAY));
        }
        for(int i=0;i<outputs.size();i++) {
            var out=graph.outputs.get(i);
            int p=outputs.get(i).center;
            if(localReads.get(i)) {
                board.stage(out.origin(),out.name(),"register.output");
                board.comparator(x(p)-1,y(p),-2,"east","compare");
                output(x(p)-2,y(p),-2,!bankStarts.isEmpty());
                board.port(out.name(),x(p)-2,y(p),-2,"-X");
            } else board.port(out.name(),x(p),y(p),z(p),"+Z");
        }
        var result=Json.obj("kind","stateMachine","instance",instance,"implementation","clockedCopperNand",
                "fabric","latticeNand","grid",List.of(grid.width,grid.height,grid.depth),"planes",clock.rows(),
                "clockDelayGt",clock.delay(),"clockSkewGt",0,"wireSegments",segments,
                "routingPasses",grid.passes,"routingVisits",grid.visits,"nodes",nodes,"outputs",pins,
                "estimatedSettleGt",settle,"warmupGt",Math.max(settle,control)+4,"registers",storage,
                "clock",plan.clock(),"timingGt",plan.timing(),"estimatedRequiredGt",timing);
        if(!roms.isEmpty()) {
            result.add("roms",Json.GSON.toJsonTree(roms));
            result.addProperty("outputLampBelow",true);
        }
        if(!graph.selectors.isEmpty())result.add("selectors",Json.GSON.toJsonTree(graph.selectors));
        return board.finish(result);
    }

    private Map<String,Integer> checkClock() {
        int period=plan.timing().get("minPeriod");
        StatePlan.Register critical=null;
        for(var reg:plan.registers()) {
            int p=feedback.get(reg.read()).center,q=reads.get(reg.read()).center;
            int delay=ready[p]+2; // Last full-strength repeater into the subtractor.
            if(delay>control) {
                critical=reg;
                control=delay;
            }
            long next=earliest[p]==NEVER?Long.MAX_VALUE:(long)period+earliest[p]+2;
            if(delay+2<=period) {
                try {
                    ClockContracts.transfer(plan.clock(),plan.clock(),new ClockContracts.Window(delay,next-1),
                            period,2,clock.read()+2,0,0);
                } catch(IllegalArgumentException e) { throw Synthesizer.error(reg.source(),e.getMessage()); }
            }
            storage.add(Json.obj("old",reg.read(),"next",reg.next(),"inhibit",reg.inhibit(),"initial",reg.initial(),
                    "storage",List.of(x(q),y(q),-2),"readGt",clock.read(),"estimatedFeedbackGt",delay,
                    "source",reg.source().span()));
        }
        var timing=Map.of("setup",control+2,"hold",clock.read()+2,"validAfter",settle,
                "minPeriod",Math.max(settle,control)+2,"minHigh",5,"minLow",5);
        try { ClockContracts.satisfy(plan.timing(),timing); }
        catch(IllegalArgumentException e) {
            throw Synthesizer.error(critical.source(),e.getMessage()+" latticeNand "+
                    graph.nodes.get(critical.read()).name()+" feedback="+control+"gt");
        }
        return timing;
    }

    private void emit(LogicGrid.Site site) {
        int p=site.center;
        var n=graph.nodes.get(site.id);
        if(board!=null)board.stage(n.origin(),n.name(),n.kind());
        if(n.kind().equals("register"))ready[p]=earliest[p]=clock.read();
        var bank=bankOutputs.get(site.id);
        if(bank!=null) {
            int first=bankStarts.get(bank);
            for(int i=0;i<GridRom.ADDRESS;i++) {
                int tap=first+i*grid.width;
                ready[p]=Math.max(ready[p],ready[tap]+GridRom.DELAY);
                earliest[p]=Math.min(earliest[p],earliest[tap]);
            }
        }
        if(!site.pad)for(int pin:site.inlet) {
            segment(pin,p,true);
            int delay=2*(1+GateArray.inverterDelay());
            ready[p]=Math.max(ready[p],ready[pin]+delay);
            earliest[p]=Math.min(earliest[p],after(earliest[pin],delay));
        }
        if(board!=null) {
            if(n.kind().equals("constant"))board.put(x(p),y(p),z(p),site.id==1?"redstone_block":"stone",Map.of());
            else board.wire(x(p),y(p),z(p));
            if(n.kind().equals("input"))board.port(n.name(),x(p),y(p),z(p),"+Z");
            nodes.add(Json.obj("id",site.id,"op",bank==null?n.kind():"rom.read","name",n.name(),"in",
                    bank!=null?bank.address():n.kind().equals("nand")?List.of(n.a(),n.b()):List.of(),"busX",x(p),"busY",y(p),
                    "firstZ",z(p),"lastTapZ",z(p),"estimatedReadyGt",ready[p],"source",n.origin().span()));
            board.stage(n.origin(),n.name(),"fanout");
        }
        if(!site.pad && !site.fan.isEmpty())segment(p,site.out,false);
        for(var link:site.wires)segment(link.from(),link.to(),false);
    }

    /** A terminal step has an isolated diode, a strong block and a wall torch.
     * Their outputs meet on central dust, giving !a | !b. Intermediate runs
     * refresh on alternating steps. A terminal pad always receives full power. */
    private void segment(int from,int to,boolean invert) {
        boolean refresh=padSink[to] || (steps[from]&1)!=0;
        if(!invert) {
            steps[to]=steps[from]+1;
            ready[to]=after(ready[from],refresh?2:0);
            earliest[to]=after(earliest[from],refresh?2:0);
        }
        if(board==null)return;
        segments++;
        int dx=grid.x(to)-grid.x(from),dy=grid.y(to)-grid.y(from),dz=grid.z(to)-grid.z(from);
        String direction=dx>0?"east":dx<0?"west":dz>0?"south":"north";
        String back=dx>0?"west":dx<0?"east":dz>0?"north":"south";
        for(int k=1;k<=5;k++) {
            int x=x(from)+dx*k,y=y(from)+dy*Math.min(3,k-1),z=z(from)+dz*k;
            if(invert && k==5)board.torch(x,y,z,direction);
            else if(invert && k==4)board.stone(x,y,z);
            else if(invert?k==3:k==5 && refresh)board.repeater(x,y,z,back,invert?GateArray.inverterDelay():1);
            else board.wire(x,y,z);
        }
        if(!invert)output(x(to),y(to),z(to),displays.get(to));
    }

    private void output(int x,int y,int z,boolean lamp) {
        if(lamp) {
            board.put(x,y-1,z,"redstone_lamp",Map.of());
            board.put(x,y,z,"redstone_wire",Map.of());
        } else board.wire(x,y,z);
    }
}
