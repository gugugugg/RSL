package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.Blueprint;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.core.Json;
import dev.rsl.core.Pos;
import dev.rsl.core.TrialArchive;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** A wire has no delay of its own. Follow a unique physical input through dust, and, when
 * looking at a recording, check the observed transition of every hop at that boundary. */
public final class PowerTrace {
    private static final String DUST="minecraft:redstone_wire", REPEATER="minecraft:repeater";
    private static final List<Pos> SIDES=List.of(Pos.dir("+X"),Pos.dir("-X"),Pos.dir("+Z"),Pos.dir("-Z"));
    private record Hop(Cell cell,JsonObject event) {}
    private record At(Cell cell,int gt,String phase,String stage) {}
    private final SourceIndex index;
    private record World(String dimension,Pos pos) {}
    private final Map<World,Cell> machine=new HashMap<>();
    private final Map<Pos,List<Cell>> legacyWorld=new HashMap<>();
    private final Map<String,String> dimensions=new HashMap<>();
    private final Map<Cell,Pos> installed=new HashMap<>();
    private final Map<At,List<JsonObject>> changes=new HashMap<>();
    private final Map<Integer,JsonObject> readbacks=new HashMap<>();
    private final Map<Integer,JsonObject> drives=new HashMap<>();
    private final boolean observed;
    private boolean complete;
    private static String text(JsonObject o,String k) {
        return o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"";
    }
    private static Pos pos(JsonElement e) { return Json.GSON.fromJson(e,Pos.class); }
    private static String stage(JsonObject event) {
        return event.has("stage")?text(event,"stage"):event.get("gt").getAsInt()<0?"setup":"timeline";
    }

    public PowerTrace(SourceIndex index) {
        this.index=index;
        observed=false;
    }

    public PowerTrace(SourceIndex index,JsonObject raw,JsonObject trial) {
        this.index=index;
        observed=true;
        boolean checked=raw.has("profileCheck");
        if(trial!=null)raw=TrialArchive.observationsFor(raw,text(trial,"id"));
        var mounts=raw.getAsJsonObject("mounts");
        var actual=raw.getAsJsonObject("dimensions");
        for(var part:index.blueprint().parts())dimensions.put(part.id(),
                actual!=null && actual.has(part.id())?text(actual,part.id()):part.dimension());
        if((checked || raw.has("profileCheck")) && !InstallationEvidence.compatible(raw,index.blueprint()))return;
        var conflicts=new HashSet<World>();
        if (raw.has("cells")) for (var e:raw.getAsJsonArray("cells")) {
            var row=e.getAsJsonObject();
            String part=text(row,"part");
            var cell=index.cell(part,pos(row.get("local")));
            if (cell==null || !cell.block().equals(text(row,"block"))) continue;
            if (row.has("owner") && !Objects.equals(cell.owner(),text(row,"owner"))) continue;
            if(row.has("actualState") && !text(row,"actualState").startsWith("Block{"+cell.block()+"}"))continue;
            if(row.has("canSurvive") && !new JsonPrimitive(true).equals(row.get("canSurvive")))continue;
            if (cell.block().equals(REPEATER) && row.has("actualState")) {
                var installedState=text(row,"actualState");
                if (!installedState.contains("delay="+cell.state().get("delay")) ||
                        !installedState.contains("facing="+cell.state().get("facing"))) continue;
            }
            Pos world=pos(row.get("world"));
            if (world==null) continue;
            if (mounts!=null && mounts.has(part)) {
                var base=pos(mounts.get(part)).sub(index.blueprint().part(part).anchor());
                if (!world.equals(base.add(cell.pos()))) continue;
            }
            var address=new World(dimension(dimensions.get(part)),world);
            if(row.has("dimension") && !address.dimension.equals(dimension(text(row,"dimension"))))continue;
            if (machine.putIfAbsent(address,cell)!=null) conflicts.add(address);
            else installed.put(cell,world);
        }
        for (var p:conflicts) installed.remove(machine.remove(p));
        installed.forEach((cell,where)->legacyWorld.computeIfAbsent(where,k->new ArrayList<>()).add(cell));
        if (trial==null || !trial.has("events")) return;
        if (trial.has("driveReadbacks")) for (var e:trial.getAsJsonArray("driveReadbacks")) {
            var row=e.getAsJsonObject();
            if (row.has("requestSeq")) readbacks.put(row.get("requestSeq").getAsInt(),row);
        }
        var events=trial.getAsJsonArray("events");
        var counts=raw.getAsJsonObject("eventCounts");
        String id=text(trial,"id");
        complete=counts==null?!trial.has("setupSamples"):counts.has(id)&&counts.get(id).getAsInt()==events.size();
        int seq=0;
        for (var e:events) {
            var event=e.getAsJsonObject();
            if (!event.has("seq")||event.get("seq").getAsInt()!=++seq) complete=false;
            if (text(event,"kind").equals("drive")) drives.put(seq,event);
            Cell c=at(event);
            if (c==null || !event.has("before") || !event.has("after") || !event.has("gt")) continue;
            if (!kind(c).equals(text(event,"kind"))) continue;
            var key=new At(c,event.get("gt").getAsInt(),text(event,"phase"),stage(event));
            changes.computeIfAbsent(key,k->new ArrayList<>()).add(event);
        }
    }

    private static String dimension(String value) { return value.contains(":")?value:"minecraft:"+value; }
    public Cell at(JsonObject event) {
        var point=pos(event.get("world"));
        Cell c;
        if(event.has("dimension"))c=machine.get(new World(dimension(text(event,"dimension")),point));
        else {
            var candidates=legacyWorld.getOrDefault(point,List.of());
            c=candidates.size()==1?candidates.getFirst():null;
        }
        if(c!=null && event.has("part") && !c.part().equals(text(event,"part")))return null;
        return c!=null && (!event.has("block")||c.block().equals(text(event,"block")))?c:null;
    }
    public Pos world(Cell c) { return installed.get(c); }
    public String dimension(Cell c) { return dimensions.get(c.part()); }
    public boolean complete() { return complete; }
    /** The driver lives outside the machine. Only the recorded request identifies its author. */
    public JsonObject drive(JsonObject event) {
        var result=obj("sourceStatus","UNKNOWN");
        if (!complete || !text(event,"kind").equals("drive") || !event.has("seq")) return result;
        var row=readbacks.get(event.get("seq").getAsInt());
        if (row==null || !Objects.equals(row.get("port"),event.get("port")) ||
                !Objects.equals(row.get("gt"),event.get("gt")) ||
                !Objects.equals(row.get("driverWorld"),event.get("world"))) return result;
        result.add("driveReadback",row);
        if (row.has("source")) {
            result.add("source",row.get("source"));
            result.addProperty("sourceStatus","KNOWN");
        }
        return result;
    }
    private static String kind(Cell c) {
        return switch(c.block()) { case DUST -> "power"; case REPEATER -> "repeater"; default -> "state"; };
    }
    private static boolean rise(JsonObject event) { return event.get("after").getAsInt()!=0; }
    private static boolean transition(JsonObject event) {
        return event.has("before") && event.has("after") &&
                (event.get("before").getAsInt()==0)!= (event.get("after").getAsInt()==0);
    }
    public JsonObject edge(Cell c,int gt,String phase,boolean rise) {
        return edge(c,gt,phase,rise,gt<0?"setup":"timeline");
    }
    public JsonObject edge(Cell c,int gt,String phase,boolean rise,String stage) {
        if (c==null || !complete) return null;
        var matches=changes.getOrDefault(new At(c,gt,phase,stage),List.of()).stream()
                .filter(PowerTrace::transition).toList();
        return matches.size()==1 && rise(matches.getFirst())==rise?matches.getFirst():null;
    }

    /** A passing measurement has no failure diagnostic. Select related writes from the
     * observed path as well, including when the requested page precedes the output edge. */
    public Set<Integer> upstreamEvents(Blueprint.Port port) {
        if (!complete) return Set.of();
        var contact=index.cell(port.part(),port.pos());
        if (contact==null) return Set.of();
        var related=new HashSet<Integer>();
        for (var entry:changes.entrySet()) {
            var at=entry.getKey();
            if (!contact.equals(at.cell)) continue;
            for (var change:entry.getValue()) {
                if (!transition(change)) continue;
                var detail=obj();
                upstream(detail,contact,change);
                if (!detail.has("upstreamPath")) continue;
                for (var hop:detail.getAsJsonArray("upstreamPath")) {
                    var row=hop.getAsJsonObject();
                    if (row.has("seq")) related.add(row.get("seq").getAsInt());
                }
            }
        }
        return related;
    }

    private static Pos facing(Cell c) {
        var facing=c.state().get("facing");
        return facing==null?null:Pos.dir(facing);
    }
    private static boolean feeds(Cell driver,Cell receiver) {
        if (driver==null) return false;
        return driver.block().equals(DUST) || driver.block().equals(REPEATER) &&
                facing(driver)!=null && driver.pos().sub(facing(driver)).equals(receiver.pos());
    }
    private JsonObject wireInput(Hop wire,Cell upstream) {
        var e=wire.event;
        var match=edge(upstream,e.get("gt").getAsInt(),text(e,"phase"),rise(e),stage(e));
        if (match==null) return null;
        String powered=rise(e)?"after":"before";
        int loss=upstream.block().equals(DUST)?1:0;
        return match.get(powered).getAsInt()==e.get(powered).getAsInt()+loss?match:null;
    }

    private void inputRequest(JsonArray path,Hop contact) {
        var event=contact.event();
        if (event==null || !text(event,"phase").equals("action") || !index.input(contact.cell)) return;
        JsonObject found=null;
        for (var entry:drives.entrySet()) {
            var request=entry.getValue();
            if (!Objects.equals(request.get("gt"),event.get("gt")) || !stage(request).equals(stage(event)) || !transition(request) ||
                    rise(request)!=rise(event) || entry.getKey()>=event.get("seq").getAsInt()) continue;
            if(request.has("dimension") && event.has("dimension") &&
                    !dimension(text(request,"dimension")).equals(dimension(text(event,"dimension"))))continue;
            var detail=drive(request);
            if (!detail.has("driveReadback")) continue;
            var readback=detail.getAsJsonObject("driveReadback");
            if (!Objects.equals(event.get("world"),readback.get("contactWorld"))) continue;
            if (found!=null) return;
            found=request.deepCopy();
            if (detail.has("source")) found.add("source",detail.get("source"));
        }
        if (found!=null) path.add(found);
    }

    /** Return a unique feeder. Neither the nearest device nor the last event wins a tie. */
    private List<Hop> feeder(Hop first) {
        var pending=new ArrayDeque<Hop>();
        var parent=new HashMap<Cell,Hop>();
        pending.add(first);
        parent.put(first.cell,null);
        Hop end=null;
        while (!pending.isEmpty()) {
            Hop here=pending.removeFirst();
            if (here.cell.block().equals(REPEATER) || index.input(here.cell)) {
                if (end!=null) return null;
                end=here;
                continue;
            }
            for (var side:SIDES) {
                Cell other=index.cell(here.cell.part(),here.cell.pos().add(side));
                if (!feeds(other,here.cell) || parent.containsKey(other)) continue;
                var event=observed?wireInput(here,other):null;
                if (observed && event==null) continue;
                parent.put(other,here);
                pending.addLast(new Hop(other,event));
            }
        }
        var path=new ArrayList<Hop>();
        for (Hop h=end;h!=null;h=parent.get(h.cell)) path.add(h);
        Collections.reverse(path);
        if (observed) for (int i=1;i<path.size();i++)
            if (path.get(i).event.get("seq").getAsInt()>=path.get(i-1).event.get("seq").getAsInt()) return List.of();
        return path;
    }

    private Hop preceding(Hop repeater) {
        Pos dir=facing(repeater.cell);
        if (dir==null || "true".equals(repeater.cell.state().get("locked"))) return null;
        Cell prior=index.cell(repeater.cell.part(),repeater.cell.pos().add(dir));
        if (!feeds(prior,repeater.cell)) return null;
        if (!observed) return new Hop(prior,null);
        var event=repeater.event;
        String delay=repeater.cell.state().get("delay");
        if (delay==null) return null;
        int gt=event.get("gt").getAsInt()-2*Integer.parseInt(delay);
        // Preparation and the test share a tick number at the handover. A
        // repeater fired later can have been scheduled by either action batch.
        var stages=gt==0?List.of("setup","timeline"):List.of(gt<0?"setup":"timeline");
        Hop found=null;
        for(String stage:stages)for(String phase:List.of("tick","action")) {
            JsonObject change=edge(prior,gt,phase,rise(event),stage);
            if(change==null)continue;
            if(found!=null)return null;
            found=new Hop(prior,change);
        }
        return found;
    }

    private JsonObject item(Hop h) {
        var cell=h.cell;
        boolean timing=cell.block().equals(REPEATER);
        var row=obj("partId",cell.part(),"machinePos",cell.pos(),"owner",cell.owner(),"block",cell.block());
        if (h.event!=null) for (String k:List.of("seq","gt","phase","world","kind","before","after"))
            if (h.event.has(k)) row.add(k,h.event.get(k));
        var source=cell.sources().get(timing?"delay":"block");
        if (source!=null) row.add("source",Json.GSON.toJsonTree(source));
        if (timing && cell.state().containsKey("delay")) row.addProperty("effectiveValue",cell.state().get("delay")+"rt");
        return row;
    }

    public void upstream(JsonObject result,Cell start,JsonObject event) {
        result.addProperty("upstreamStatus","UNKNOWN");
        if (start==null || !(start.block().equals(DUST) || start.block().equals(REPEATER))) return;
        if (observed && (!complete || event==null || !transition(event) || !start.equals(at(event)) ||
                !kind(start).equals(text(event,"kind")))) return;
        var path=new JsonArray();
        var visited=new HashSet<Cell>();
        Hop tail=null;
        for (Hop h=new Hop(start,event);h!=null && !visited.contains(h.cell);) {
            List<Hop> segment=h.cell.block().equals(DUST)?feeder(h):List.of(h);
            if (segment==null) {
                if (tail==null) result.addProperty("upstreamStatus","AMBIGUOUS");
                break;
            }
            if (segment.isEmpty()) break;
            for (var hop:segment) if (visited.add(hop.cell)) path.add(item(hop));
            var driver=segment.getLast();
            if (!driver.cell.block().equals(REPEATER)) {
                inputRequest(path,driver);
                break;
            }
            if (tail==null) tail=driver;
            h=preceding(driver);
        }
        result.add("upstreamPath",path);
        if (tail==null) return;
        var detail=index.describe(tail.cell,"delay",null);
        result.addProperty("upstreamStatus",observed?"OBSERVED":"TOPOLOGY");
        result.addProperty("upstream",tail.cell.owner());
        result.add("upstreamMachinePos",detail.get("machinePos"));
        result.add("upstreamProvenance",detail.get("provenance"));
        if (detail.has("source")) result.add("upstreamSource",detail.get("source"));
        if (detail.has("effectiveValue")) result.add("upstreamValue",detail.get("effectiveValue"));
        if (observed) {
            result.add("upstreamWorld",tail.event.get("world"));
            result.add("upstreamEvent",tail.event.get("seq"));
        }
    }
}
