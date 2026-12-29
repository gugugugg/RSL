package dev.rsl.sim;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.*;

/** Receiver-side measurements for actual electrical connections. Static route
 * estimates are descriptive only. A hard deadline comes from the protocol. */
final class ConnectionAudit {
    private record Path(String from,String to,JsonObject protocol) {}
    private record Change(long at,int expected) {}
    private final TimingTrace trace;
    private final Map<Path,JsonObject> proofs=new LinkedHashMap<>();
    private final Map<JsonObject,Path> byCheck=new IdentityHashMap<>();
    private final Map<String,Map<Path,JsonObject>> groups=new LinkedHashMap<>();

    static boolean applies(JsonObject check) {
        if(!"connection".equals(text(check,"operation")) || !"PASS".equals(text(check,"status")))return false;
        var rule=check.getAsJsonObject("protocol");
        return Set.of("DIGITAL","ANALOG","PULSE","CLOCK").contains(text(rule,"medium"));
    }
    private static String base(String path) {
        return path.endsWith("]") && path.contains("[")?path.substring(0,path.lastIndexOf('[')):path;
    }
    ConnectionAudit(TimingTrace trace,JsonArray checks) {
        this.trace=trace;
        for(var item:checks) {
            var check=item.getAsJsonObject();
            if(!applies(check))continue;
            var rule=check.getAsJsonObject("protocol");
            var link=new Path(text(check,"sourcePath"),text(check,"destinationPath"),rule);
            byCheck.put(check,link);
            var proof=proofs.computeIfAbsent(link,this::observe);
            if(number(rule,"destinationLane",number(check,"destinationLane",-1))>=0) {
                var key=base(link.to);
                groups.computeIfAbsent(key,k->new LinkedHashMap<>()).put(link,proof);
            }
        }
        for(var e:groups.entrySet())if(e.getValue().size()>1)skew(e.getKey(),e.getValue());
    }
    JsonObject evaluate(JsonObject check) {
        return proofs.get(byCheck.get(check));
    }
    private JsonObject violation(JsonObject row,String code,String pin,long when,Object expected,Object actual) {
        boolean stimulus=trace.external(pin);
        row.addProperty("status",stimulus?"ERROR":"FAIL");
        row.addProperty("responsibility",stimulus?"input":"candidate");
        row.addProperty("code",code);
        row.addProperty("port",pin);
        row.addProperty("firstViolationGt",tick(when));
        row.addProperty("firstViolationPhase",phase(when));
        row.add("expected",dev.rsl.core.Json.GSON.toJsonTree(expected));
        row.add("actual",dev.rsl.core.Json.GSON.toJsonTree(actual));
        return row;
    }
    private JsonObject gap(JsonObject row,String reason) {
        row.addProperty("status","INCONCLUSIVE");
        row.addProperty("code","RECEIVER_GAP");
        row.addProperty("message",reason);
        return row;
    }
    private static int signal(int strength,boolean analog) { return analog||strength==0?strength:1; }
    private static int transformed(JsonObject rule,int raw,boolean analog) {
        int level=signal(raw,analog);
        return switch(text(rule,"relation").toLowerCase(Locale.ROOT)) {
            case "level","identity","exact","power","equalpower","orderedbits","pulse","pulseedges",
                    "clock","clockedges","" -> level;
            case "inverted" -> (analog?15:1)-level;
            case "threshold" -> raw>=number(rule,"threshold",1)?1:0;
            default -> throw new Gap("未覆盖的传输关系 "+text(rule,"relation"));
        };
    }
    private int seq(String name,long at) {
        var changes=trace.changes(name).getOrDefault(at,List.of());
        if(changes.isEmpty())throw new Gap("同相位连接缺少触点先后 "+name+" @ "+coordinate(at));
        return number(changes.getLast(),"seq");
    }
    // Propagation delay is the difference of the two boundary numbers. A
    // repeater driven during action(0) can deliver at tick(2) after exactly 2gt.
    // Ordering within the same boundary is tested separately below.
    private static long deadline(long from,int gt) { return shift(from,gt)|1L; }
    private JsonObject observe(Path path) {
        var proof=obj("trial",trace.id,"sourcePath",path.from,"destinationPath",path.to,
                "protocolId",path.protocol.get("protocolId"),"status","PASS","triggerCount",0);
        for(String key:List.of("sourceLane","destinationLane","relation","earliestGt","latestGt",
                "minPeriodGt","minHighGt","minLowGt","minimumPower","threshold","stableGt","maxSkewGt")) {
            if(path.protocol.has(key) && !path.protocol.get(key).isJsonNull() &&
                    !Integer.toString(Integer.MAX_VALUE).equals(text(path.protocol,key)))proof.add(key,path.protocol.get(key));
        }
        var arrivals=new JsonArray();
        proof.add("arrivals",arrivals);
        try {
            var rule=path.protocol;
            boolean analog=text(rule,"medium").equals("ANALOG") || text(rule,"sourceType").equals("Signal<Power>");
            boolean exact=analog && !text(rule,"relation").equalsIgnoreCase("threshold");
            int earliest=number(rule,"earliestGt",0),latest=number(rule,"latestGt",Integer.MAX_VALUE);
            int pulse=number(rule,"pulseGt",0);
            int high=Math.max(pulse==Integer.MAX_VALUE?0:pulse,number(rule,"minHighGt",0));
            int low=number(rule,"minLowGt",0),period=number(rule,"minPeriodGt",0);
            int minimum=number(rule,"minimumPower",1),stable=number(rule,"stableGt",0);
            var queue=new ArrayDeque<Change>();
            Long lastChange=null,lastRise=null;
            int before=-1,prior=-1;
            for(long at=0;at<=trace.last;at++) {
                int source=trace.rawLevel(path.from,at),received=trace.rawLevel(path.to,at);
                int expected=transformed(rule,source,analog),value=signal(received,exact);
                if(at==0) {
                    proof.add("baseline",obj("sourcePower",source,"receiverPower",received,"expected",expected,"observed",value));
                    if(expected!=value)queue.add(new Change(at,expected));
                } else if(expected!=before) {
                    queue.add(new Change(at,expected));
                    proof.addProperty("triggerCount",number(proof,"triggerCount")+1);
                }
                if(!queue.isEmpty() && latest!=Integer.MAX_VALUE && at>deadline(queue.getFirst().at,latest))
                    return violation(proof,"RECEIVER_LATE",path.to,deadline(queue.getFirst().at,latest),queue.getFirst().expected,prior);
                if(received!=0 && received<minimum)return violation(proof,"RECEIVER_POWER",path.to,at,minimum,received);
                if(at>0 && value!=prior) {
                    Change change=queue.pollFirst();
                    if(change==null)return violation(proof,"RECEIVER_EXTRA",path.to,at,expected,value);
                    if(change.expected!=value)return violation(proof,"RECEIVER_VALUE",path.to,at,change.expected,value);
                    if(tick(at)-tick(change.at)<earliest)
                        return violation(proof,"RECEIVER_EARLY",path.to,at,coordinate(shift(change.at,earliest)&~1L),coordinate(at));
                    var item=obj("source",coordinate(change.at),"destination",coordinate(at),"expected",change.expected,
                            "receiverPower",received,"latencyGt",tick(at)-tick(change.at));
                    arrivals.add(item);
                    if(at==change.at && !path.from.equals(path.to)) {
                        if("event".equals(text(rule,"observation")) || Set.of("PULSE","CLOCK").contains(text(rule,"medium"))) {
                            int request=seq(path.from,at),response=seq(path.to,at);
                            if(request>=response)return violation(proof,"RECEIVER_ORDER",path.to,at,request,response);
                            item.addProperty("sourceSeq",request);item.addProperty("destinationSeq",response);
                            item.addProperty("orderBasis","edge");
                        } else {
                            var launch=trace.settling(path.from,at);
                            var reception=trace.settling(path.to,at);
                            item.addProperty("sourceBeganSeq",launch.began());
                            item.addProperty("destinationBeganSeq",reception.began());
                            item.addProperty("sourceSettledSeq",launch.settled());
                            item.addProperty("destinationSettledSeq",reception.settled());
                            item.addProperty("orderBasis","boundaryLevel");
                            if(launch.began()>=reception.began())
                                return violation(proof,"RECEIVER_ORDER",path.to,at,launch.began(),reception.began());
                        }
                    }
                    if(lastChange!=null) {
                        int needed=Math.max(prior==0?low:high,stable);
                        if(at<shift(lastChange,needed))return violation(proof,"RECEIVER_WIDTH",path.to,at,
                                coordinate(shift(lastChange,needed)),coordinate(at));
                        var previous=arrivals.get(arrivals.size()-2).getAsJsonObject();
                        previous.add("stableThrough",coordinate(at-1));
                    }
                    if(prior==0 && value>0) {
                        if(lastRise!=null && at<shift(lastRise,period))
                            return violation(proof,"RECEIVER_PERIOD",path.to,at,coordinate(shift(lastRise,period)),coordinate(at));
                        lastRise=at;
                    }
                    lastChange=at;
                }
                before=expected;prior=value;
            }
            if(!queue.isEmpty()) {
                var pending=queue.getFirst();
                proof.addProperty("outstanding",queue.size());
                if(latest!=Integer.MAX_VALUE && trace.last>=deadline(pending.at,latest))
                    return violation(proof,"RECEIVER_MISSING",path.to,deadline(pending.at,latest),pending.expected,prior);
                return gap(proof,"未观测到完整接收响应 "+path.to+" @ "+coordinate(pending.at));
            }
            if(lastChange!=null) {
                var tail=arrivals.get(arrivals.size()-1).getAsJsonObject();
                tail.add("stableThrough",coordinate(trace.last));
                if(trace.last<shift(lastChange,Math.max(prior==0?low:high,stable)))return gap(proof,"接收端末次保持窗口不完整 "+path.to);
            }
            proof.addProperty("observation",arrivals.isEmpty()?"QUIET":"TRANSFER");
            return proof;
        } catch(Gap missing) {return gap(proof,missing.getMessage());}
    }

    private void skew(String bus,Map<Path,JsonObject> paths) {
        var vectors=new TreeMap<Long,Map<Path,JsonObject>>();
        var windows=new LinkedHashMap<Path,long[]>();
        int maxSkew=Integer.MAX_VALUE,stable=0;
        for(var entry:paths.entrySet()) {
            var rule=entry.getKey().protocol;
            maxSkew=Math.min(maxSkew,number(rule,"maxSkewGt",Integer.MAX_VALUE));
            stable=Math.max(stable,number(rule,"stableGt",0));
            var row=entry.getValue();
            if(!text(row,"status").equals("PASS"))return;
            var arrivals=rows(row,"arrivals");
            long initialEnd=arrivals.isEmpty()?trace.last:time(arrivals.get(0).getAsJsonObject().getAsJsonObject("destination"))-1;
            windows.put(entry.getKey(),new long[]{0,initialEnd});
            for(var arrival:arrivals) {
                var bit=arrival.getAsJsonObject();
                vectors.computeIfAbsent(time(bit.getAsJsonObject("source")),t->new LinkedHashMap<>()).put(entry.getKey(),bit);
            }
        }
        for(var changes:vectors.values()) {
            long first=Long.MAX_VALUE,last=Long.MIN_VALUE;
            for(var entry:changes.entrySet()) {
                var item=entry.getValue();
                long at=time(item.getAsJsonObject("destination"));
                first=Math.min(first,at);last=Math.max(last,at);
                windows.put(entry.getKey(),new long[]{at,time(item.getAsJsonObject("stableThrough"))});
            }
            // A bit which did not toggle still belongs to the word. Its old
            // value must be valid when the last changing lane finally arrives.
            long valid=0,through=trace.last;
            for(var interval:windows.values()) {
                valid=Math.max(valid,interval[0]);
                through=Math.min(through,interval[1]);
            }
            for(var entry:changes.entrySet()) {
                var proof=paths.get(entry.getKey());
                if(!text(proof,"status").equals("PASS"))continue;
                var item=entry.getValue();
                item.add("groupValid",coordinate(valid));item.add("groupStableThrough",coordinate(through));
                if(last>shift(first,maxSkew))violation(proof,"RECEIVER_SKEW",bus,last,
                        coordinate(shift(first,maxSkew)),coordinate(last));
                else if(through<shift(valid,stable)) {
                    if(through==trace.last)gap(proof,"接收位组末次保持窗口不完整 "+bus);
                    else violation(proof,"RECEIVER_GROUP",bus,through+1,coordinate(shift(valid,stable)),coordinate(through));
                }
            }
        }
    }
}
