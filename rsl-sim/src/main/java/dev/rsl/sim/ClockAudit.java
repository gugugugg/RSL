package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.sim.TimingTrace.*;

/** Check each physical receiving clock, including per-bit skew. Boundary and
 * event contracts have different zero offsets. Neither uses fractional ticks. */
final class ClockAudit {
    private final TimingTrace trace;
    private final JsonArray requirements;
    private final Map<String,EdgeSeries> boundaries=new HashMap<>(),transitions=new HashMap<>();
    private final Map<String,JsonObject> upstream=new LinkedHashMap<>();
    private final Map<String,NavigableMap<Long,Stable>> stable=new HashMap<>();
    ClockAudit(TimingTrace trace,JsonArray requirements) {
        this.trace=trace;this.requirements=requirements;
        for(var entry:rows(trace.bp.metadata().getAsJsonObject("traceData"),"networks")) {
            var network=entry.getAsJsonObject();
            if(Set.of("connect","expose").contains(text(network,"kind")))
                upstream.put(text(network,"to"),network);
        }
        // A bus can be permuted. The bound physical lanes take precedence over
        // a grouped connect statement, including when the layout is rebound.
        for(var item:requirements) {
            var link=item.getAsJsonObject();
            if(!ConnectionAudit.applies(link))continue;
            upstream.put(text(link,"destinationPath"),obj("kind","connect","from",link.get("sourcePath"),
                    "to",link.get("destinationPath"),"protocol",link.get("protocol")));
        }
    }
    private EdgeSeries series(String clock,boolean event) {
        return (event?transitions:boundaries).computeIfAbsent(clock,k->trace.series(k,event));
    }
    private static List<String> pins(JsonObject check,String key) {
        return rows(check,key).asList().stream().map(JsonElement::getAsString).toList();
    }
    private record Window(int setup,int hold,int valid,int period,int high,int low) {
        static Window of(JsonObject contract) {
            var window=contract.getAsJsonObject("windowGt");
            if(window==null)throw new Gap("缺少时序窗 "+text(contract,"clock"));
            var result=new Window(number(window,"setup",-1), number(window,"hold",-1),
                    number(window,"validAfter",-1),number(window,"minPeriod",-1),
                    number(window,"minHigh",0),number(window,"minLow",0));
            if(result.valid<0||result.setup<0||result.hold<0||result.period<=result.valid||
                    result.high<0||result.low<0)throw new IllegalArgumentException("时序窗口无效 "+window);
            return result;
        }
    }
    private final class Review {
        final JsonArray findings=new JsonArray(),cycles=new JsonArray();
        final JsonObject proof;
        Judge.Status status=Judge.Status.PASS;
        long first=Long.MAX_VALUE;
        Edge clock;
        Review(String port,boolean physical) {
            proof=obj("trial",trace.id,"clock",port,"observation",physical?"event":"boundary");
        }
        void add(Judge.Status severity,JsonObject diagnostic,long at) {
            if(clock!=null)diagnostic.add("edge",clock.position());
            findings.add(diagnostic);
            if(severity.ordinal()<status.ordinal() || severity==status && at>=first)return;
            status=severity;first=at;
            for(String k:List.of("firstViolationGt","firstViolationPhase","message","expected","actual","edge",
                    "sourcePath","destinationPath","launchClock","receiverClock","port"))
                proof.remove(k);
            for(var entry:diagnostic.entrySet())proof.add(entry.getKey(),entry.getValue());
        }
        void gap(String message) {
            add(Judge.Status.INCONCLUSIVE,obj("status","INCONCLUSIVE","code","TIMING_GAP",
                    "message",message,"responsibility","evidence"),clock==null?0:clock.at());
        }
        void breach(String code,String pin,long at,Object expected,Object actual) {
            boolean external=trace.external(pin);
            var severity=external?Judge.Status.ERROR:Judge.Status.FAIL;
            add(severity,obj("status",severity.name(),"code",code,"port",pin,"firstViolationGt",tick(at),
                    "firstViolationPhase",phase(at),"expected",expected,"actual",actual,
                    "responsibility",external?"input":"candidate"),at);
        }
    }

    JsonObject evaluate(JsonObject check) {
        String name=text(check,"clock");
        boolean event=text(check,"observation").equals("event");
        var audit=new Review(name,event);
        var w=Window.of(check);
        var observed=series(name,event);
        var all=observed.entries;
        var rises=all.stream().filter(Edge::rise).toList();
        if(observed.gap!=null) {
            if(rises.isEmpty())throw new Gap(observed.gap);
            audit.proof.add("observedThrough",coordinate(observed.through));
            audit.gap(observed.gap);
        }
        audit.proof.addProperty("triggerCount",rises.size());
        if(rises.isEmpty()) {
            audit.proof.addProperty("status","UNCOVERED");audit.proof.addProperty("code","NO_CLOCK");
            return audit.proof;
        }
        var inputs=pins(check,"inputs");
        var outputs=pins(check,"outputs");
        var model=check.getAsJsonObject("model");
        var reference=model==null?null:new LogicReference(model);
        long invalidFrom=Long.MAX_VALUE;
        var first=all.getFirst();
        audit.clock=first;
        int initialWidth=first.rise()?w.low:w.high;
        if(initialWidth>0) {
            long requiredFrom=shift(first.at(),-initialWidth);
            String code=first.rise()?"MIN_LOW":"MIN_HIGH";
            try {
                // The first visible transition can end a pulse that started
                // during setup. The phase of the required endpoint matters.
                long before=first.at()-1;
                for(long pos=before;pos>=requiredFrom;pos--) {
                    if((trace.level(name,pos)!=0)==first.rise()) {
                        audit.breach(code,name,first.at(),coordinate(requiredFrom),coordinate(pos));
                        invalidFrom=first.at();
                        break;
                    }
                }
                if(event && invalidFrom>first.at())for(var entry:trace.changes(name).entrySet()) {
                    long at=entry.getKey();
                    if(at>requiredFrom && at<first.at()) {
                        audit.breach(code,name,first.at(),coordinate(requiredFrom),coordinate(at));
                        invalidFrom=first.at();
                        break;
                    }
                }
            } catch(Gap gap) {
                audit.gap(gap.getMessage());
                invalidFrom=first.at();
            }
        }
        for(int i=0;i<all.size();i++) {
            var current=all.get(i);
            audit.clock=current;
            int width=current.rise()?w.high:w.low;
            if(width<=0)continue;
            long end=shift(current.at(),width);
            if(i+1<all.size() && all.get(i+1).at()<end) {
                var next=all.get(i+1);
                audit.breach(current.rise()?"MIN_HIGH":"MIN_LOW",name,next.at(),coordinate(end),next.position());
                invalidFrom=Math.min(invalidFrom,current.rise()?current.at():next.at());
            } else if(i+1==all.size() && end>observed.through) {
                audit.gap("末脉宽未观测到 "+coordinate(end));
                if(current.rise())invalidFrom=Math.min(invalidFrom,current.at());
            }
        }
        boolean referenceKnown=true;
        int eligible=0;
        for(int i=0;i<rises.size();i++) {
            var edge=rises.get(i);
            audit.clock=edge;
            var next=i+1<rises.size()?rises.get(i+1):null;
            long at=edge.at(),start=shift(at,-w.setup),end=shift(at,w.hold),valid=shift(at,w.valid);
            long period=shift(at,w.period);
            var cycle=obj("edge",edge.position(),"setupFrom",coordinate(start),"holdThrough",coordinate(end),
                    "validFrom",coordinate(valid),"periodThrough",coordinate(period));
            audit.cycles.add(cycle);
            if(next!=null) {
                cycle.add("untilExclusive",next.position());
                if(next.at()<period) {
                    audit.breach("MIN_PERIOD",name,next.at(),coordinate(period),next.position());
                    invalidFrom=Math.min(invalidFrom,next.at());
                }
            } else {
                long needed=Math.max(period,end);
                cycle.add("observeThrough",coordinate(needed));
                if(needed>observed.through)audit.gap("末沿观测提前结束，至少到 "+coordinate(needed));
            }
            var input=new LinkedHashMap<String,Boolean>();
            int prior=audit.findings.size();
            for(String port:inputs) {
                if(name.equals(port))continue;
                try {
                    int actual=event?trace.immediate(edge,port,false):trace.level(port,at);
                    input.put(port,actual!=0);
                    inputs(audit,edge,port,actual,start,end,event);
                } catch(Gap gap) { audit.gap(gap.getMessage()); }
            }
            cycle.add("inputs",Json.GSON.toJsonTree(input));
            // A failed stimulus is not a counterexample from this machine. If a
            // sampling precondition is lost, later state cannot simply be guessed.
            if(at>=invalidFrom || prior!=audit.findings.size() || input.size()<inputs.stream().filter(p->!p.equals(name)).count())
                referenceKnown=false;
            if(referenceKnown)eligible++;
            // Domain evidence is a separate obligation. A missing guarantee
            // must not suppress an independently observable output failure.
            for(String port:input.keySet()) {
                try { cascade(cycle,port,start,end,audit,event); }
                catch (Gap missing) { audit.gap(missing.getMessage()); }
            }
            if(cycle.has("cascades"))intersection(cycle,start,end);
            if(reference==null || !referenceKnown || valid>observed.through) {
                if(reference==null)audit.gap("缺少采样状态及输出约定 "+name);
                cycle.addProperty("outputsStatus","UNEXECUTED");
                continue;
            }
            reference.rise(input);
            var expected=reference.outputs(input);
            cycle.add("expected",Json.GSON.toJsonTree(expected));
            var group=new LinkedHashMap<String,Boolean>();
            for(String port:outputs) {
                if(!expected.containsKey(port)) {audit.gap("输出约定未绑定 "+port);continue;}
                try {
                    int actual=event && valid==at?trace.immediate(edge,port,true):trace.level(port,valid);
                    group.put(port,actual!=0);
                    if((actual!=0)!=expected.get(port))
                        audit.breach("OUTPUT_VALID",port,valid,expected.get(port),actual!=0);
                    else outputs(audit,edge,next,port,actual,valid,event,observed.through);
                } catch(Gap gap) { audit.gap(gap.getMessage()); }
            }
            cycle.add("observed",Json.GSON.toJsonTree(group));
        }
        audit.proof.add("cycles",audit.cycles);
        if(eligible!=rises.size()) {
            audit.proof.addProperty("observedTriggers",rises.size());
            audit.proof.addProperty("triggerCount",eligible);
        }
        if(!audit.findings.isEmpty())audit.proof.add("findings",audit.findings);
        audit.proof.addProperty("status",audit.status.name());
        return audit.proof;
    }

    private void inputs(Review audit,Edge edge,String port,int sampled,long start,long end,boolean physical) {
        long e=edge.at();
        if(physical) {
            int after=trace.immediate(edge,port,true);
            if(after!=sampled)audit.breach("HOLD",port,e,sampled,after);
            for(var changes:trace.changes(port).entrySet()) {
                long t=changes.getKey();
                for(var item:changes.getValue()) {
                    int seq=number(item,"seq");
                    boolean before=t<e || t==e && seq<edge.seq();
                    boolean inside=before?start<e && t>start:end>e && t<=end;
                    if(inside) {
                        audit.breach(before?"SETUP":"HOLD",port,t,sampled,obj("seq",seq,"after",item.get("after")));
                        return;
                    }
                }
            }
        }
        long left=physical && start==e?e+1:start;
        long right=physical && end==e?e-1:end;
        int previous=start==e?sampled:trace.level(port,start);
        for(long pos=left;pos<=right;pos=trace.unchangedThrough(pos)+1) {
            int value=trace.level(port,pos);
            if(value!=previous) {
                audit.breach(pos<=e?"SETUP":"HOLD",port,pos,previous,value);
                return;
            }
            previous=value;
        }
        if(start<e && trace.level(port,start)!=sampled)audit.breach("SETUP",port,e,trace.level(port,start),sampled);
    }

    private void outputs(Review audit,Edge edge,Edge next,String port,int expected,long valid,boolean physical,long through) {
        long end=next==null?through+1:next.at();
        if(physical) {
            for(var changes:trace.changes(port).entrySet()) {
                long t=changes.getKey();
                for(var item:changes.getValue()) {
                    int seq=number(item,"seq");
                    boolean beyond=t>valid || t==valid && valid==edge.at() && seq>edge.seq();
                    boolean inside=t<end || t==end && next!=null && seq<next.seq();
                    if(beyond && inside) {
                        audit.breach("OUTPUT_STABILITY",port,t,expected,obj("seq",seq,"after",item.get("after")));
                        return;
                    }
                }
            }
        }
        for(long pos=valid;pos<end;pos=trace.unchangedThrough(pos)+1) {
            int value=trace.level(port,pos);
            if(value!=expected) {
                audit.breach("OUTPUT_STABILITY",port,pos,expected,value);
                return;
            }
        }
    }

    // Bounds are accumulated per lane. A missing or too narrow guarantee
    // requires actual evidence. Only measured instability is a waveform failure.
    private record Stable(long from,long through,boolean invalidated) {}
    private NavigableMap<Long,Stable> intervals(String pin) {
        var result=new TreeMap<Long,Stable>();
        long from=trace.first;
        int previous=-1;
        for(long at=from;at<=trace.last;at++) {
            int current;
            try { current=trace.level(pin,at); }
            catch(Gap missing) { current=-1; }
            if(previous!=current) {
                if(previous>=0)result.put(from,new Stable(from,at-1,current>=0));
                from=at;
                previous=current;
            }
        }
        if(previous>=0)result.put(from,new Stable(from,trace.last,false));
        return result;
    }
    private String root(String port) {
        var seen=new HashSet<String>();
        while(seen.add(port) && upstream.containsKey(port))port=text(upstream.get(port),"from");
        return port;
    }
    /** Keep an observed stable suffix separate from the declared open-ended bound.
     * A sample gap ends the measured interval without inventing a state change. */
    private static void intersection(JsonObject cycle,long start,long end) {
        var lanes=cycle.getAsJsonArray("cascades");
        var shared=new JsonObject();
        cycle.add("intersection",shared);
        for(boolean declared:List.of(false,true)) {
            long left=Long.MIN_VALUE,right=Long.MAX_VALUE;
            String slowest="",firstLost="";
            boolean complete=true;
            for(var item:lanes) {
                var lane=item.getAsJsonObject();
                String from=declared?"from":"stableFrom",until=declared?"untilExclusive":"stableThrough";
                if(!lane.has(from)||!lane.has(until)) {complete=false;break;}
                long l=time(lane.getAsJsonObject(from)),r=time(lane.getAsJsonObject(until));
                if(l>left) {left=l;slowest=text(lane,"destination");}
                if(r<right) {right=r;firstLost=text(lane,"destination");}
            }
            if(!complete)continue;
            shared.add(declared?"guaranteed":"observed",obj("from",coordinate(left),
                    declared?"untilExclusive":"through",coordinate(right),"slowestLane",slowest,
                    "limitingLane",firstLost,"covers",left<=start && (declared?end<right:end<=right)));
        }
    }
    private void cascade(JsonObject cycle,String port,long start,long end,Review audit,boolean event) {
        JsonObject link=upstream.get(port);
        if(link==null)return;
        if(!cycle.has("cascades"))cycle.add("cascades",new JsonArray());
        var row=obj("destination",port,"guarantee","UNKNOWN","evidence","observed-window",
                "requiredFrom",coordinate(start),"requiredThrough",coordinate(end));
        cycle.getAsJsonArray("cascades").add(row);
        if(!event) {
            var segment=stable.computeIfAbsent(port,this::intervals).floorEntry(audit.clock.at());
            if(segment!=null && segment.getValue().through>=audit.clock.at()) {
                var measured=segment.getValue();
                row.add("stableFrom",coordinate(measured.from));
                row.add("stableThrough",coordinate(measured.through));
                if(measured.invalidated)row.add("firstInvalidAt",coordinate(measured.through+1));
            }
        }
        var visited=new HashSet<String>();
        int earliest=0,latest=0;
        boolean bounded=true;
        String source=port;
        while(link!=null && visited.add(source)) {
            source=text(link,"from");
            row.addProperty("source",source);
            var wire=link.has("protocol")?link.getAsJsonObject("protocol"):link;
            boolean alias=text(link,"kind").equals("expose");
            int min=number(wire,"earliestGt",alias?0:-1),max=number(wire,"latestGt",alias?0:-1);
            if(min<0 || max<min || max==Integer.MAX_VALUE)bounded=false;
            if(bounded) {earliest=Math.addExact(earliest,min);latest=Math.addExact(latest,max);}
            link=upstream.get(source);
        }
        for(var item:requirements) {
            var upstreamCheck=item.getAsJsonObject();
            if(!text(upstreamCheck,"operation").equals("timing")||!pins(upstreamCheck,"outputs").contains(source))continue;
            String launchClock=text(upstreamCheck,"clock"),captureClock=text(audit.proof,"clock");
            String launchSource=root(launchClock),captureSource=root(captureClock);
            boolean shared=launchSource.equals(captureSource) || trace.samePosition(launchSource,captureSource);
            boolean disjoint=!shared && trace.external(launchSource) && trace.external(captureSource);
            row.addProperty("launchClock",launchClock);
            row.addProperty("receiverClock",captureClock);
            row.addProperty("launchSource",launchSource);
            row.addProperty("receiverSource",captureSource);
            row.addProperty("domain",shared?"COMMON_SOURCE":disjoint?"INDEPENDENT":"UNRESOLVED");
            if(disjoint) {
                audit.add(Judge.Status.INCONCLUSIVE,obj("status","INCONCLUSIVE","code","CLOCK_DOMAIN_CROSSING",
                        "sourcePath",source,"destinationPath",port,"port",port,"launchClock",launchClock,
                        "receiverClock",captureClock,"responsibility","candidate",
                        "message","两个独立时钟间的直接接收路径缺少同步或握手依据"),audit.clock.at());
            }
            if(!bounded)return;
            var w=Window.of(upstreamCheck);
            var observed=series(text(upstreamCheck,"clock"),text(upstreamCheck,"observation").equals("event"));
            if(observed.through<end)return;
            var list=observed.entries.stream().filter(Edge::rise).toList();
            for(int i=0;i<list.size();i++) {
                long launch=list.get(i).at();
                long left=shift(shift(launch,w.valid),latest);
                long right=shift(i+1==list.size()?shift(launch,w.period):list.get(i+1).at(),earliest);
                if(right<=start)continue;
                row.add("from",coordinate(left));row.add("untilExclusive",coordinate(right));
                row.addProperty("guarantee",left<=start && end<right?"COVERS":"INSUFFICIENT");
                return;
            }
        }
    }
}
