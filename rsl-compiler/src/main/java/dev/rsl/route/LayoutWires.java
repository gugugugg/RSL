package dev.rsl.route;

import dev.rsl.logic.PortContracts;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.*;
import dev.rsl.core.Pos;
import dev.rsl.core.Semantics;
import java.util.*;

import static dev.rsl.route.Layout.*;
import static dev.rsl.route.PlacementSearch.*;
import static dev.rsl.route.WorkBudget.Kind.*;

/** Routes a fanout tree by extending powered dust taps. Component cells are never ripped up. */
final class LayoutWires {
    static final String DUST="minecraft:redstone_wire", DIODE="minecraft:repeater", STONE="minecraft:stone";
    static final Pos UP=Pos.dir("+Y"), DOWN=Pos.dir("-Y");
    static final List<Pos> HORIZONTAL=List.of(Pos.dir("+X"),Pos.dir("+Z"),Pos.dir("-X"),Pos.dir("-Z"));
    static String routeOwner(String network) { return "connect[" + network + "]"; }
    static boolean signal(Cell c) { return c!=null && (DUST.equals(c.block()) || DIODE.equals(c.block())); }
    record Routed(World world,JsonObject evidence,int maxGt) {}
    record Tap(Pos pos,int power,int delay,boolean launch) {}
    private final Layout layout;
    private final WorkBudget work;
    private final Blueprint parent;
    private final Feedback feedback;
    private final Set<String> rewire;
    private final boolean materialFirst;
    private final Set<Pos> congestion=new HashSet<>();
    private final Map<Pos,String> approaches=new HashMap<>();
    private final Map<String,List<Link>> trees=new LinkedHashMap<>();
    private final Set<String> sinks=new HashSet<>();
    private RouteReuse reuse;
    private String active;

    LayoutWires(Layout layout,WorkBudget work,Blueprint parent,Feedback feedback,Set<String> rewire) {
        this.layout=layout; this.work=work; this.parent=parent; this.feedback=feedback;
        this.rewire=rewire;
        materialFirst=materialFirst(layout);
    }

    static boolean materialFirst(Layout layout) {
        if(!Semantics.isV4() || layout.order!=Order.PRIORITY)return false;
        if(layout.preferences.isEmpty())return !layout.objectives.isEmpty() &&
                layout.objectives.keySet().iterator().next().equals("materials") && !layout.maximize.contains("materials");
        var first=layout.preferences.getFirst().terms().getFirst();
        return first.name().equals("materials") && first.factor()>0;
    }

    static void checkDriver(Port from,Port to,Map<PortContracts.Pin,String> drivers,Link link,String using) {
        var s=link.source();
        String location=s==null?"":" ("+s.file()+":"+s.line()+":"+s.column()+")";
        try { PortContracts.connection(from,to,drivers,true,using); }
        catch(IllegalArgumentException e) { throw new IllegalArgumentException(e.getMessage()+location,e); }
        if(s!=null)drivers.put(new PortContracts.Pin(to.part(),to.owner(),to.pos(),Pos.dir(to.face())),from.name()+location);
    }

    Routed route(World placed) {
        World prepared=new World(placed);
        var drivers=new HashMap<PortContracts.Pin,String>();
        for (Link link:layout.links) {
            Port from=placed.port(link.from()),to=placed.port(link.to());
            if (!from.part().equals(to.part())) throw hard("Connection requires a cross-part implementation");
            sinks.add(link.to());
            try {
                checkDriver(from,to,drivers,link,layout.using.get(link.to()));
                Connectors.Plan plan=layout.connectors.plan(new Connectors.Request(from,to,layout.using.get(link.to()),
                        prepared.cells,layout.bounds,link.timing(),work));
                if (!plan.redstoneTree()) {
                    installMedium(prepared,link,plan);
                    continue;
                }
            } catch (IllegalArgumentException e) {
                throw hard(link.from() + " -> " + link.to() + ": " + e.getMessage());
            }
            if (!signal(placed.cells.get(from.pos())) || !signal(placed.cells.get(to.pos()))
                    || Pos.dir(from.face()).y()!=0 || Pos.dir(to.face()).y()!=0) {
                throw hard("Redstone needs horizontal signal terminals " + link.from() + " -> " + link.to());
            }
            Timing t=link.timing();
            if (t.earliestGt()>t.latestGt() || t.minimumPower()>15 || t.minimumPower()<1) {
                throw hard("Contradictory path contract " + link.to());
            }
            long lower=lowerBound(placed,link);
            if (lower>t.latestGt()) throw hard(link.to() + " needs at least " + lower + "gt, deadline " + t.latestGt() + "gt");
            if(!from.outside().equals(to.pos())||!to.outside().equals(from.pos())) {
                for(Pos mandatory:List.of(from.outside(),to.outside())) {
                    String prior=approaches.putIfAbsent(mandatory,link.from());
                    if(prior!=null&&!prior.equals(link.from()))throw hard("Conflicting terminal contacts at " + mandatory.key());
                }
            }
            trees.computeIfAbsent(link.from(),key->new ArrayList<>()).add(link);
        }
        World base=feedback==null ? prepared : restore(prepared);
        List<String> order=new ArrayList<>();
        for (var entry:trees.entrySet()) {
            List<Link> branches=entry.getValue();
            if (branches.stream().anyMatch(l->l.timing().maxFanout()<branches.size())) throw hard("Fanout exceeded " + entry.getKey());
            branches.sort(Comparator.comparingLong(l->slack(placed,l)));
            if (feedback==null || rewire.contains(entry.getKey())) order.add(entry.getKey());
        }
        order.sort(Comparator.comparingLong(n->slack(placed,trees.get(n).getFirst())));
        if(feedback==null && (!trees.isEmpty() || layout.incrementalFrom!=null))
            reuse=new RouteReuse(layout,base,trees,approaches,work);
        return lay(base,order);
    }

    private Routed lay(World base,List<String> order) {
        // Rip-up priorities cannot outrank a true upstream dependency.
        List<String> priority=dependencyOrder(order);
        Set<List<String>> tried=new HashSet<>();
        boolean reversed=false;
        while (tried.add(List.copyOf(priority))) {
            World w=new World(base);
            List<String> done=new ArrayList<>();
            try {
                for (String network:priority) {
                    active=network;
                    tree(w,network,trees.get(network));
                    done.add(network);
                }
                var checked=new SignalAudit(layout,w,trees,sinks,work).check();
                if(reuse!=null)w.reuse=reuse.report(checked);
                return checked;
            } catch (Conflict e) {
                if(reuse!=null)reuse.retry(e.getMessage());
                if (!e.heuristic || priority.isEmpty()) throw e;
                for (String net:done) {
                    work.spend(RIPUP,"rip up " + net);
                    w.cells.forEach((p,c)->{if (routeOwner(net).equals(c.owner())) congestion.add(p);});
                }
                if (done.isEmpty()) {
                    if (reversed || trees.get(active).size()<2) throw e;
                    Collections.reverse(trees.get(active));
                    tried.clear();
                    reversed=true;
                    work.spend(BACKTRACK,"reverse branch order");
                } else {
                    priority.remove(active);
                    priority.addFirst(active);
                    priority=dependencyOrder(priority);
                    if (tried.contains(priority)) throw e;
                }
            }
        }
        throw stalled("No distinct routing priority remains for " + active);
    }

    private void installMedium(World world,Link link,Connectors.Plan plan) {
        for (Connectors.Piece piece:plan.pieces()) {
            work.spend(PLACEMENT,"install " + plan.implementation());
            Cell existing=world.cells.get(piece.pos());
            if (existing!=null && piece.role()==Connectors.Role.SUPPORT && existing.block().equals(piece.block())
                    && existing.state().entrySet().containsAll(piece.state().entrySet())) continue;
            if (existing!=null && piece.role()==Connectors.Role.CLEARANCE && Blueprint.AIR.equals(existing.block())) continue;
            Map<String,String> state=layout.profile==null || piece.role()==Connectors.Role.CLEARANCE ? piece.state()
                    : layout.profile.block(piece.block(),piece.state());
            add(world,piece.pos(),piece.block(),state,routeOwner(link.from()),link,
                    plan.implementation()+" "+piece.role().name().toLowerCase(Locale.ROOT));
        }
        world.fits(layout.bounds,plan.implementation());
        world.media.put(link.to(),plan);
    }

    private List<String> dependencyOrder(List<String> order) {
        List<String> pending=new ArrayList<>(order), result=new ArrayList<>();
        while (!pending.isEmpty()) {
            String ready=null;
            for (String candidate:pending) {
                boolean waits=false;
                for (String other:pending) {
                    if (other.equals(candidate)) continue;
                    if (trees.get(other).stream().anyMatch(link->owner(link.to()).equals(owner(candidate)))) { waits=true; break; }
                }
                if (!waits) { ready=candidate; break; }
            }
            if (ready==null) {
                if(reuse!=null)reuse.cycle(pending);
                result.addAll(pending);
                break;
            }
            pending.remove(ready);
            result.add(ready);
        }
        return result;
    }
    private static int horizontal(Pos a,Pos b) { return Math.abs(a.x()-b.x())+Math.abs(a.z()-b.z()); }
    private static long lowerBound(World w,Link link) {
        Port source=w.port(link.from()),receiver=w.port(link.to());
        int power=DIODE.equals(w.cells.get(source.pos()).block())?16:15;
        int distance=horizontal(source.pos(),receiver.pos());
        return Math.max(link.timing().earliestGt(),2L*Circuit.restorers(distance,power-link.timing().minimumPower()+1));
    }
    private int deadline(World w,Link link) {
        int latest=link.timing().latestGt();
        if(feedback!=null && feedback.failure()==Failure.LATE && feedback.network().equals(link.from())
                && w.port(link.to()).pos().equals(feedback.observed())) {
            int previous=parent.metadata().getAsJsonObject("layout").getAsJsonObject("timing")
                    .getAsJsonObject(link.to()).get("gt").getAsInt();
            latest=Math.min(latest,previous-feedback.lateByGt());
        }
        return latest;
    }
    private long slack(World w,Link l) {
        return deadline(w,l)-lowerBound(w,l);
    }
    private World restore(World placed) {
        if (!trees.containsKey(feedback.network())) throw hard("Unknown feedback network " + feedback.network());
        String changed=routeOwner(feedback.network());
        if (feedback.failure()==Failure.CROSSTALK) {
            Cell c=parent.cell(Blueprint.MAIN,feedback.observed()).orElseThrow(()->hard("No observed wire"));
            if (!changed.equals(c.owner()) || !DUST.equals(c.block()) || feedback.interference()==null
                    || horizontal(feedback.observed(),feedback.interference())!=1
                    || feedback.observed().y()!=feedback.interference().y()) throw hard("Invalid physical feedback contact");
        }
        World w=new World(placed);
        work.spend(REPAIR,rewire.size()==1?"local repair " + changed:"expand to authorized trees " + rewire);
        Set<String> changedOwners=new HashSet<>();
        for(String network:rewire)changedOwners.add(routeOwner(network));
        for (Cell c:parent.cells()) {
            if (c.owner().startsWith("connect[") && !changedOwners.contains(c.owner()) && !c.equals(w.cells.get(c.pos()))) w.add(c,c.owner());
        }
        return w;
    }
    private void tree(World w,String network,List<Link> branches) {
        Port source=w.port(network);
        List<Tap> taps=new ArrayList<>();
        int power=SignalAudit.drivenPower(w,sinks,source);
        if (DIODE.equals(w.cells.get(source.pos()).block())) power=16;
        // Restore only at the exact point of a cold solve. Earlier trees, changed or
        // otherwise, are already present and later trees cannot constrain this search.
        if(reuse!=null && reuse.begin(w,network,branches,power))return;
        taps.add(new Tap(source.pos(),power,0,true));
        // A stricter receiver can constrain the first branch, even when it is declared last.
        long skew=Integer.MAX_VALUE, slowest=0, earliestDeadline=Integer.MAX_VALUE;
        for(var link:branches) {
            skew=Math.min(skew,link.timing().maxSkewGt());
            slowest=Math.max(slowest,lowerBound(w,link));
            earliestDeadline=Math.min(earliestDeadline,deadline(w,link));
        }
        if(slowest-earliestDeadline>skew)throw hard("Receiver windows on "+network+" require at least "
                +(slowest-earliestDeadline)+"gt skew, allowed "+skew+"gt");
        for (Link branch:branches) {
            Port sink=w.port(branch.to());
            Timing limits=branch.timing();
            int low=(int)Math.max(limits.earliestGt(),slowest-skew);
            int high=(int)Math.min(deadline(w,branch),earliestDeadline+skew);
            if (low>high) throw stalled("No arrival margin on " + branch.to());
            List<Tap> choices=new ArrayList<>(taps);
            // Every routed branch must reach the outside face before entering its
            // receiver. Ranking by the cell behind it can force a costly U-turn.
            Pos approach=materialFirst?sink.outside():sink.pos();
            choices.sort(Comparator.comparingInt(t->horizontal(t.pos(),approach)+t.delay()));
            boolean connected=false;
            for (Tap tap:choices) {
                if (tap.delay()>high) continue;
                boolean threshold=!source.type().equals(sink.type());
                if (tap.launch() && threshold && source.outside().equals(sink.pos()))continue;
                if (tap.launch() && source.outside().equals(sink.pos()) && sink.outside().equals(source.pos())) {
                    if (tap.power()-1<limits.minimumPower() || low>0) continue;
                    connected=true;
                    earliestDeadline=0;
                    break;
                }
                Circuit.Trace trace=connect(w,tap,source,sink,Math.max(0,low-tap.delay()),high-tap.delay(),limits);
                if (trace==null) continue;
                install(w,branch,tap,trace,taps);
                connected=true;
                int arrival=tap.delay()+trace.delayGt();
                slowest=Math.max(slowest,arrival);
                earliestDeadline=Math.min(earliestDeadline,arrival);
                break;
            }
            if (!connected) {
                String detail="No clear timed route " + network + " -> " + branch.to();
                if(Semantics.isV3())for(var at:List.of(source.outside(),sink.outside())) {
                    if(at.equals(source.pos()) || at.equals(sink.pos()))continue;
                    var obstacle=obstacle(w,at,routeOwner(network));
                    if(obstacle!=null) {
                        detail+=" at "+obstacle.key()+w.conflict(branch.source(),obstacle,w.motion.contains(obstacle));
                        break;
                    }
                }
                throw stalled(detail);
            }
            if(reuse!=null)reuse.branch(w,branch);
        }
        if(reuse!=null)reuse.finish();
    }
    /** A fanout tap that already belongs to this tree can itself be the next launch point. */
    private static Pos obstacle(World w,Pos at,String owner) {
        for(var p:List.of(at,at.add(DOWN),at.add(UP))) {
            if(w.motion.contains(p))return p;
            var cell=w.cells.get(p);
            if(cell==null || owner.equals(cell.owner()))continue;
            if(p.y()<at.y() && STONE.equals(cell.block()) || p.y()>at.y() && Blueprint.AIR.equals(cell.block()))continue;
            return p;
        }
        return null;
    }
    private static Circuit.Dir direction(Pos vector) {
        for (Circuit.Dir d:Circuit.DIRECTIONS) if (d.dx==vector.x() && d.dz==vector.z()) return d;
        throw hard("Non-horizontal redstone contact");
    }
    private static Circuit.Pos point(Pos p) { return new Circuit.Pos(p.x(),p.y(),p.z()); }
    private static Pos world(Circuit.Pos p) { return new Pos(p.x(),p.y(),p.z()); }

    // Draw a shared trunk towards the receiver bank before passing the first tap.
    // The two lanes leave the same one-cell electrical gap required by open().
    private record Trunk(boolean alongX,int lane) {
        int distance(Pos p) { return Math.abs((alongX?p.z():p.x())-lane); }
    }
    private Trunk trunk(World w,Port source,Tap tap) {
        var branches=trees.get(active);
        if(!materialFirst || !tap.launch() || branches.size()<2)return null;
        boolean alongX=Pos.dir(source.face()).x()!=0;
        int low=Integer.MAX_VALUE, high=Integer.MIN_VALUE;
        for(var branch:branches) {
            Pos receiver=w.port(branch.to()).pos();
            int lane=alongX?receiver.z():receiver.x();
            low=Math.min(low,lane);
            high=Math.max(high,lane);
        }
        int start=alongX?tap.pos().z():tap.pos().x();
        if(start<low-2)return new Trunk(alongX,low-2);
        if(start>high+2)return new Trunk(alongX,high+2);
        return null;
    }
    // Look for an existing deck at the destination level. Charge only the
    // estimated approach to it: accumulating a discount for each supported step
    // also advances repeaters unnecessarily and can reduce the delivered power.
    private long guidance(World w,Pos p,Pos goal,Trunk trunk) {
        long guide=trunk==null ? 0 : 10L*trunk.distance(p);
        if(p.y()==goal.y())return guide;
        Pos floor=new Pos(p.x(),goal.y()-1,p.z());
        if(reuse!=null)reuse.probe(floor);
        Cell support=w.cells.get(floor);
        return support!=null && STONE.equals(support.block()) ? guide+4L*Math.abs(p.y()-goal.y()) : guide;
    }

    private Circuit.Trace connect(World w,Tap tap,Port src,Port dst,int earliest,int latest,Timing timing) {
        Pos start=tap.pos(),goal=dst.pos();
        if (start.equals(goal) || 2L*Circuit.restorers(horizontal(start,goal),tap.power()-timing.minimumPower()+1)>latest) return null;
        if (!start.equals(dst.outside()) && !open(w,dst.outside(),start,src,dst,tap.launch())) return null;
        if (tap.launch() && (goal.equals(src.outside()) || !open(w,src.outside(),start,src,dst,true))) return null;
        Region known=w.runtime.plus(start).plus(goal);
        Trunk trunk=trunk(w,src,tap);
        int margin=0;
        while (true) {
            work.spend(WIDEN,"route shell " + margin);
            // One upper deck is immediately usable when an existing lane spans the working area.
            Region scope=layout.bounds!=null ? layout.bounds
                    : new Region(known.min().add(-margin,-margin,-margin),known.max().add(margin,margin+3,margin));
            Pos offset=scope.min().add(0,-1,0);
            Pos span=scope.max().sub(offset);
            Circuit.Box box=new Circuit.Box(span.x(),span.y()+1,span.z());
            Circuit.Pos source=point(start.sub(offset)),end=point(goal.sub(offset));
            Circuit.Net segment=new Circuit.Net(active,source,List.of(source),List.of(end),earliest,latest,timing.pulseGt());
            boolean[] clipped={false};
            Router.Channel channel=new Router.Channel(
                    local->open(w,world(local).add(offset),start,src,dst,tap.launch()),
                    local->congestion.contains(world(local).add(offset)) ? 5 : 0,
                    materialFirst ? local->guidance(w,world(local).add(offset),goal,trunk) : null,
                    tap.launch()? direction(Pos.dir(src.face())) : null,direction(Pos.dir(dst.face()).scale(-1)),
                    tap.power(),timing.minimumPower(),!src.type().equals(dst.type()),local->{
                        clipped[0]=true;
                        if(reuse!=null)reuse.probe(world(local).add(offset));
                    });
            Circuit.Trace trace=Router.branch(segment,box,new Circuit.Budget(work),channel);
            if (trace!=null) {
                List<Circuit.Block> mapped=new ArrayList<>();
                for (Circuit.Block b:trace.components()) mapped.add(new Circuit.Block(point(world(b.pos()).add(offset)),
                        b.kind(),b.facing(),b.delay(),active,false));
                return new Circuit.Trace(segment,point(goal),mapped);
            }
            if (layout.bounds!=null || !clipped[0]) return null;
            // A route with r one-tick repeaters can add at most 16r steps before exhaustion.
            long available=(long)tap.power()-timing.minimumPower()+16L*(latest/2);
            if (Math.max(horizontal(start,goal),2L*(margin+1))>available) return null;
            margin=margin==0 ? 1 : margin*2;
        }
    }
    private boolean open(World w,Pos p,Pos start,Port src,Port dst,boolean launch) {
        if(reuse!=null)reuse.probe(p);
        if (p.equals(dst.pos())) return true;
        // A later network must retain both its mandatory port cells and their electrical separation.
        if(!active.equals(approaches.getOrDefault(p,active)))return false;
        if (feedback!=null && feedback.failure()==Failure.CROSSTALK && horizontal(p,feedback.interference())<=1
                && Math.abs(p.y()-feedback.interference().y())<=1) return false;
        Pos floor=p.add(DOWN), air=p.add(UP);
        if (w.motion.contains(p)||w.motion.contains(floor)||w.motion.contains(air)) return false;
        for(Region box:w.entitySpace)if(box.contains(p)||box.contains(floor))return false;
        if (layout.bounds!=null && !layout.bounds.contains(floor)) return false;
        if (w.cells.containsKey(p) || w.site.occupied().contains(p) || w.site.occupied().contains(floor) || w.site.occupied().contains(air)) return false;
        Cell below=w.cells.get(floor), above=w.cells.get(air);
        if (below!=null && !STONE.equals(below.block()) || above!=null && !Blueprint.AIR.equals(above.block())) return false;
        if (signal(w.cells.get(floor.add(DOWN))) || signal(w.cells.get(air.add(UP)))) return false;
        for (Pos step:HORIZONTAL) {
            for (int dy=-1;dy<=1;dy++) {
                Pos q=p.add(step).add(0,dy,0);
                if(!active.equals(approaches.getOrDefault(q,active)))return false;
                Cell neighbor=w.cells.get(q);
                if(dy==0 && neighbor!=null && Semantics.isV4()) {
                    if(reuse!=null && STONE.equals(neighbor.block()))reuse.probe(q);
                    if(SignalAudit.powerSource(w.cells,neighbor,null)!=null)return false;
                }
                if (!signal(neighbor)) continue;
                if (q.equals(start) && (!launch || p.equals(src.outside()))) continue;
                if (q.equals(dst.pos()) && p.equals(dst.outside())) continue;
                return false;
            }
        }
        return true;
    }
    private void install(World w,Link link,Tap tap,Circuit.Trace trace,List<Tap> taps) {
        int power=tap.power(),gt=tap.delay();
        String owner=routeOwner(link.from());
        List<Circuit.Block> chain=trace.components();
        for (int i=1;i<chain.size()-1;i++) {
            Circuit.Block b=chain.get(i);
            Pos p=world(b.pos());
            if (!w.cells.containsKey(p.add(DOWN))) add(w,p.add(DOWN),STONE,Map.of(),owner,link,"signal support");
            if (b.kind()==Circuit.Kind.repeater) {
                String why=i==1 && tap.launch() && !w.port(link.from()).type().equals(w.port(link.to()).type())
                        ?"Threshold(1) regenerate any positive power":trace.repeaterReason(i,power,link.timing().minimumPower());
                power=16;
                gt+=2*b.delay();
                add(w,p,DIODE,Map.of("facing",b.facing().name().toLowerCase(Locale.ROOT),"delay",""+b.delay(),
                        "locked","false","powered","false"),owner,link,why);
            } else {
                power--;
                add(w,p,DUST,Map.of("power","0","north","side","east","side","south","side","west","side"),
                        owner,link,"automatic dust");
                taps.add(new Tap(p,power,gt,false));
            }
        }
    }
    private void add(World w,Pos p,String block,Map<String,String> state,String owner,Link link,String why) {
        add(w,p,block,state,owner,link,why,reuse);
    }
    static void add(World w,Pos p,String block,Map<String,String> state,String owner,Link link,String why,RouteReuse reuse) {
        Source s=link.source();
        List<String> chain=new ArrayList<>(s.chain());
        chain.add("connect " + link.from() + " -> " + link.to());
        chain.add("layout "+p.key());
        Source origin=new Source(s.file(),s.line(),s.column(),s.start(),s.end(),s.path(),why,chain);
        Map<String,Source> sources=new HashMap<>();
        sources.put("block",origin);
        state.keySet().forEach(key->sources.put(key,origin));
        w.add(new Cell(Blueprint.MAIN,p,block,state,owner,sources),owner);
        if(reuse!=null)reuse.installed(p);
    }
}
