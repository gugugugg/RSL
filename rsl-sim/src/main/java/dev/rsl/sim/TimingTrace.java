package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.history.TrialArchive;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Coordinates are exact boundary positions. Event order is only compared within a
 * boundary and never converted into a fraction of a game tick. */
final class TimingTrace {
    static final class Gap extends RuntimeException { Gap(String message) { super(message); } }
    static final class Contradiction extends RuntimeException { Contradiction(String message) { super(message); } }
    record Edge(long at,boolean rise,JsonObject event) {
        int gt() { return tick(at); }
        String phase() { return TimingTrace.phase(at); }
        int seq() { return event==null?-1:number(event,"seq"); }
        JsonObject position() {
            var row=coordinate(at);
            if(event!=null) {
                row.add("seq",event.get("seq"));
                row.add("nativePhase",event.get("phase"));
                for(String k:List.of("world","dimension","part","actionSeq","requestId","responseId"))
                    if(event.has(k))row.add(k,event.get(k));
            }
            return row;
        }
    }
    static String text(JsonObject data,String key) {
        return data!=null && data.has(key) && !data.get(key).isJsonNull()?data.get(key).getAsString():"";
    }
    static int number(JsonObject row,String key) { return row.get(key).getAsInt(); }
    static int number(JsonObject row,String key,int fallback) {
        return row!=null && row.has(key) && !row.get(key).isJsonNull()?number(row,key):fallback;
    }
    static JsonArray rows(JsonObject row,String key) {
        return row!=null && row.has(key)&&row.get(key).isJsonArray()?row.getAsJsonArray(key):new JsonArray();
    }
    static long boundary(int gt,String phase) {
        return 2L*gt+switch(phase) {
            case "pre","tick" -> 0;
            case "post","action" -> 1;
            default -> throw new Gap("缺少有效相位 "+gt+" "+phase);
        };
    }
    static long time(JsonObject row) {
        return boundary(number(row,"gt"),TrialArchive.samplePhase(row,text(row,"phase")));
    }
    static int tick(long at) { return Math.toIntExact(Math.floorDiv(at,2)); }
    static String phase(long at) { return (at&1)==0?"pre":"post"; }
    static JsonObject coordinate(long at) { return obj("gt",tick(at),"phase",phase(at)); }
    static long shift(long at,int gt) { return at+2L*gt; }

    private static final class Span {
        final JsonObject row;
        long through;
        Span(JsonObject row,long at) { this.row=row; through=at; }
        boolean sameLevels(JsonObject other) {
            return row.get("values")==other.get("values") && row.get("contacts")==other.get("contacts");
        }
    }
    private final NavigableMap<Long,Span> samples=new TreeMap<>();
    private final Map<String,Pos> positions=new HashMap<>();
    private final Map<String,String> parts=new HashMap<>();
    private final Map<String,String> types=new HashMap<>();
    private final Map<String,SortedMap<Integer,String>> lanes=new HashMap<>();
    private final Set<String> externalInputs=new HashSet<>();
    private final Installation placement;
    private final Map<Long,List<JsonObject>> events=new TreeMap<>();
    private final Map<String,Map<Long,List<JsonObject>>> changes=new HashMap<>();
    final String id;
    final long last;
    final long first;
    final boolean eventCoverage;
    final Blueprint bp;

    TimingTrace(Blueprint bp,Scenario spec,JsonObject raw,JsonObject actual,Scenario.Trial plan) {
        this.bp=bp;
        placement=Installation.of(bp,spec);
        id=plan.id(); first=boundary(-plan.warmup(),"pre"); last=boundary(plan.duration(),"post");
        for (var port:rows(bp.metadata().getAsJsonObject("traceData"),"ports")) {
            var p=port.getAsJsonObject();
            if (p.has("pos")&&p.has("part")) register(text(p,"name"),text(p,"type"),text(p,"part"),
                    Json.GSON.fromJson(p.get("pos"),Pos.class),number(p,"lane",-1)>=0?number(p,"lane"):null);
        }
        for (var p:bp.ports()) {
            register(p.name(),p.type(),p.part(),p.pos(),p.lane());
            if (Set.of("input","inout").contains(p.direction())) externalInputs.add(p.name());
        }
        for (var sample:rows(actual,"samples")) {
            var row=sample.getAsJsonObject();
            long at=time(row);
            var previous=samples.floorEntry(at);
            if(previous!=null && previous.getValue().through>=at)throw new Contradiction("重复边界 "+at);
            // Never bridge a missing boundary. Event coverage and order are
            // checked separately even when both surrounding snapshots agree.
            if(previous!=null && previous.getValue().through==at-1 && previous.getValue().sameLevels(row))
                previous.getValue().through=at;
            else samples.put(at,new Span(row,at));
        }
        var source=rows(actual,"events");
        var counts=raw.getAsJsonObject("eventCounts");
        boolean valid=actual.has("events") && counts!=null && number(counts,id,-1)==source.size();
        int seq=0;
        long before=Long.MIN_VALUE;
        for (var item:source) {
            var event=item.getAsJsonObject();
            if (!event.has("gt") || !Set.of("action","tick").contains(text(event,"phase"))) { valid=false;continue; }
            long at=time(event);
            boolean setup=text(event,"stage").equals("setup");
            if (number(event,"seq",-1)!=++seq || !setup && at<before)valid=false;
            if(!setup) before=at;
            if(setup&&at>=0)continue;
            events.computeIfAbsent(at,k->new ArrayList<>()).add(event);
        }
        eventCoverage=valid;
    }
    private void register(String name,String type,String part,Pos point,Integer lane) {
        positions.put(name,placement.world(part,point));
        types.put(name,type);
        parts.put(name,part);
        if(lane!=null && name.endsWith("["+lane+"]")) {
            String aggregate=name.substring(0,name.lastIndexOf('['));
            lanes.computeIfAbsent(aggregate,k->new TreeMap<>()).put(lane,name);
        }
    }
    boolean samePosition(String first,String second) {
        return positions.containsKey(first) && positions.get(first).equals(positions.get(second)) &&
                Objects.equals(parts.get(first),parts.get(second));
    }
    boolean external(String port) {
        return externalInputs.contains(port) || externalInputs.stream().anyMatch(p->samePosition(port,p));
    }
    private int read(JsonObject values,String port) {
        if(values==null)return -1;
        JsonElement value=values.get(port);
        if(value==null && !externalInputs.contains(port))
            for(var entry:values.entrySet()) if(samePosition(entry.getKey(),port)) {value=entry.getValue();break;}
        if(value==null || value.isJsonNull())return -1;
        int strength=value.getAsInt();
        return strength<0 || strength>15?-1:strength;
    }
    private int signal(String port,int level) {
        return "Signal<Power>".equals(types.get(port)) || level==0?level:1;
    }
    int level(String name,long at) {
        if(lanes.containsKey(name)) {
            var pins=lanes.get(name);
            int i=0,active=0;
            for(var pin:pins.entrySet()) {
                if(pin.getKey()!=i++)throw new Gap("未取得完整位序 "+name);
                if(level(pin.getValue(),at)!=0)active=1;
            }
            return active;
        }
        return signal(name,rawLevel(name,at));
    }
    long unchangedThrough(long at) {
        var entry=samples.floorEntry(at);
        return entry==null?at:Math.max(at,entry.getValue().through);
    }
    int rawLevel(String name,long at) {
        var entry=samples.floorEntry(at);
        if(entry!=null && at<=entry.getValue().through) {
            var row=entry.getValue().row;
            int actual=read(row.getAsJsonObject("values"),name);
            if(actual<0)actual=read(row.getAsJsonObject("contacts"),name);
            if(actual>=0)return actual;
        }
        throw new Gap("缺少 "+name+" @ "+phase(at)+"("+tick(at)+")");
    }
    int immediate(Edge edge,String name,boolean after) {
        if(edge.event==null) throw new Gap("缺少实际采样事件 "+edge.position());
        int value=read(edge.event.getAsJsonObject(after?"afterValues":"beforeValues"),name);
        if(value<0)throw new Gap("缺少事件 "+edge.seq()+" "+(after?"后":"前")+"的 "+name);
        return signal(name,value);
    }
    /** The key is sampled on the same edge as its request/response. Preserve all
     * bus bits in lane order. A nonzero aggregate only describes an edge. */
    JsonElement messageKey(String port,Edge edge,boolean onEvent) {
        if(lanes.containsKey(port)) {
            var bits=lanes.get(port);
            if(bits.size()<2)throw new Gap("标识端口缺少多位读数 "+port);
            var value=new JsonArray();
            for(var bit:bits.entrySet()) {
                if(bit.getKey()!=value.size())throw new Gap("标识位缺失 "+port+"["+value.size()+"]");
                int level=onEvent?immediate(edge,bit.getValue(),true):level(bit.getValue(),edge.at());
                value.add(level!=0);
            }
            return value;
        }
        if(!"Signal<Power>".equals(types.get(port)))throw new Gap("缺少可区分请求的标识端口 "+port);
        return new JsonPrimitive(onEvent?immediate(edge,port,true):rawLevel(port,edge.at()));
    }
    private boolean belongs(String name,JsonObject event) {
        if (!event.has("before") || !event.has("after") || text(event,"kind").equals("drive"))return false;
        if (event.has("part") && !Objects.equals(parts.get(name),text(event,"part")))return false;
        if (event.has("dimension") && parts.containsKey(name) &&
                !placement.dimension(parts.get(name)).equals(text(event,"dimension")))return false;
        if (event.has("world") && positions.containsKey(name))
            return positions.get(name).equals(Json.GSON.fromJson(event.get("world"),Pos.class));
        return name.equals(text(event,"port"));
    }
    record Settling(int began,int settled) {}
    /** For a boundary level, distinguish the first departure from the previous
     * strength from the final value of the contact. During dust decay the far
     * end can reach zero while the sending dust is still settling. */
    Settling settling(String name,long at) {
        if(!eventCoverage)throw new Gap("缺少触点变化顺序 "+name);
        int initial=rawLevel(name,at-1),prior=initial,began=-1,settled=-1;
        for(var event:events.getOrDefault(at,List.of())) {
            if(!belongs(name,event))continue;
            int before=number(event,"before"),after=number(event,"after");
            if(before==after)continue;
            if(before!=prior)throw new Gap("触点强度变化不连续 "+name+" @ "+coordinate(at));
            int seq=number(event,"seq");
            if(after==initial)began=-1;
            else if(began<0)began=seq;
            settled=seq;
            prior=after;
        }
        if(began<0 || prior!=rawLevel(name,at))throw new Gap("缺少触点变化 "+name+" @ "+coordinate(at));
        return new Settling(began,settled);
    }
    Map<Long,List<JsonObject>> changes(String name) {
        if(!eventCoverage)throw new Gap("事件总数、相位或序号不完整 "+id);
        return changes.computeIfAbsent(name,k->{
            var found=new TreeMap<Long,List<JsonObject>>();
            for (var entry:events.entrySet()) for(var event:entry.getValue())
                if (belongs(k,event) && signal(k,number(event,"before"))!=signal(k,number(event,"after")))
                    found.computeIfAbsent(entry.getKey(),key->new ArrayList<>()).add(event);
            return found;
        });
    }
    /** Last wholly observed boundary. A later gap must not discard an earlier,
     * already decisive counterexample, or turn a partial deadline into a timeout. */
    static final class EdgeSeries {
        final List<Edge> entries=new ArrayList<>();
        long through=-1;
        String gap;
    }
    EdgeSeries series(String name,boolean eventOnly) {
        var result=new EdgeSeries();
        try {
            if(lanes.containsKey(name))bus(name,eventOnly,result);
            else single(name,eventOnly,result);
        } catch(Gap missing) {
            if(result.through<0)throw missing;
            result.gap=missing.getMessage();
            while(!result.entries.isEmpty() && result.entries.getLast().at()>result.through)result.entries.removeLast();
        }
        return result;
    }
    private void single(String name,boolean eventOnly,EdgeSeries series) {
        var result=series.entries;
        var byTime=eventCoverage||eventOnly?changes(name):Map.<Long,List<JsonObject>>of();
        int old=level(name,0);
        series.through=0;
        for(long at=1;at<=last;at++) {
            int current=level(name,at);
            var writes=byTime.getOrDefault(at,List.of());
            int prior=old;
            JsonObject visible=null;
            for(var event:writes) {
                int before=signal(name,number(event,"before")),after=signal(name,number(event,"after"));
                if(eventOnly && prior!=before)throw new Gap("事件链中断 "+name+" #"+number(event,"seq"));
                if((before==0)!=(after==0)) {
                    if(eventOnly)result.add(new Edge(at,after!=0,event));
                    if((after==0)==(current==0))visible=event;
                }
                prior=after;
            }
            if(eventOnly && prior!=current)throw new Gap("事件与采样不连续 "+name+" @ "+coordinate(at));
            if(!eventOnly && (old==0)!=(current==0))result.add(new Edge(at,current!=0,visible));
            old=current;
            series.through=at;
        }
    }

    private record LaneEvent(String pin,JsonObject item) {}
    private void bus(String name,boolean eventOnly,EdgeSeries series) {
        var result=series.entries;
        var updates=new HashMap<Long,List<LaneEvent>>();
        var states=new LinkedHashMap<String,Integer>();
        for(String pin:lanes.get(name).values()) {
            states.put(pin,level(pin,0));
            if(eventCoverage || eventOnly)for(var group:changes(pin).entrySet())
                for(var e:group.getValue())updates.computeIfAbsent(group.getKey(),key->new ArrayList<>()).add(new LaneEvent(pin,e));
        }
        int prior=level(name,0);
        series.through=0;
        for(long at=1;at<=last;at++) {
            int current=level(name,at);
            boolean consistent=true;
            JsonObject visible=null;
            var batch=updates.get(at);
            if(batch!=null) {
                batch.sort(Comparator.comparingInt(x->number(x.item,"seq")));
                boolean high=prior!=0;
                for(var change:batch) {
                    var event=change.item;
                    if(states.get(change.pin)!=signal(change.pin,number(event,"before")))consistent=false;
                    states.put(change.pin,signal(change.pin,number(event,"after")));
                    boolean next=states.values().stream().anyMatch(v->v!=0);
                    if(next!=high) {
                        if(eventOnly)result.add(new Edge(at,next,event));
                        if(next==(current!=0))visible=event;
                    }
                    high=next;
                }
            }
            for(var pin:states.entrySet()) {
                int observed=level(pin.getKey(),at);
                if(pin.getValue()!=observed)consistent=false;
                pin.setValue(observed);
            }
            if(!consistent && eventOnly)throw new Gap("采样与总线事件不连续 "+name+" @ "+coordinate(at));
            if(!eventOnly && current!=prior)result.add(new Edge(at,current!=0,consistent?visible:null));
            prior=current;
            series.through=at;
        }
    }
}
