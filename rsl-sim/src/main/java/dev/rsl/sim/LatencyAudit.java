package dev.rsl.sim;

import com.google.gson.*;
import dev.rsl.core.*;
import java.util.*;
import static dev.rsl.sim.TimingTrace.*;
import static dev.rsl.core.Json.obj;

/** Pair physical requests once per protocol, then evaluate every frozen predicate over
 * that result. A response consumed by one request cannot be reassigned by a later test. */
final class LatencyAudit {
    private record Protocol(String id,String source,String destination,String from,String to,
                            String pairing,String key,String requestKey,String responseKey,boolean event) {
        static Protocol of(JsonObject request) {
            String from=text(request,"sourcePath"), to=text(request,"destinationPath");
            String id=text(request,"protocolId");
            if (id.isBlank()) id="signal.edge.v1";
            String mode=text(request,"pairing").toUpperCase(Locale.ROOT);
            if (mode.isEmpty()) mode="FIFO";
            return new Protocol(id,from,to,edgeKind(text(request,"from")),edgeKind(text(request,"to")),mode,
                    text(request,"matchKey"),text(request,"requestKey"),text(request,"responseKey"),
                    text(request,"observation").equals("event"));
        }
        private static String edgeKind(String value) {
            return switch(value) { case "rise"->"rising";case "fall"->"falling";case "both"->"change";default->value; };
        }
        private static boolean direction(Edge e,String kind) {
            return switch(kind) {
                case "rise","rising" -> e.rise();
                case "fall","falling" -> !e.rise();
                case "both","change" -> true;
                default -> throw new Gap("未知边沿 "+kind);
            };
        }
        List<Edge> observed(EdgeSeries series,String kind,long through) {
            return series.entries.stream().filter(e->e.at()<=through && direction(e,kind)).toList();
        }
        JsonElement readKey(TimingTrace trace,Edge edge,boolean request) {
            if(!pairing.equals("KEYED"))return null;
            String port=request?requestKey:responseKey;
            if(!port.isEmpty())return trace.messageKey(port,edge,event);
            String field=!key.isEmpty()?key:request?"requestId":"responseId";
            if(edge.event()==null || !edge.event().has(field) || edge.event().get(field).isJsonNull())
                throw new Gap("缺少协议配对键 "+id+" "+field+" @ "+edge.position());
            return edge.event().get(field);
        }
    }

    private static final class Request {
        final Edge trigger;
        final long expires;
        Edge response,late;
        JsonElement key,reply;
        Request(Edge trigger,long expires) { this.trigger=trigger;this.expires=expires; }
        JsonObject describe(int i) {
            var row=obj("index",i,"trigger",trigger.position(),"matched",response!=null);
            if(key!=null)row.add("requestKey",key);
            if(expires!=Long.MAX_VALUE)row.addProperty("deadlineGt",expires);
            if(response!=null) {
                if(reply!=null)row.add("responseKey",reply);
                row.add("response",response.position());
                row.addProperty("latencyGt",response.gt()-trigger.gt());
            }
            if(late!=null) {
                if(reply!=null)row.add("lateKey",reply);
                row.add("lateObservation",late.position());
                row.addProperty("observedLatencyGt",late.gt()-trigger.gt());
            }
            return row;
        }
    }
    private static final class Group {
        final Protocol protocol;
        final int ordinal;
        final List<Request> requests=new ArrayList<>();
        final List<Edge> extras=new ArrayList<>();
        final Map<Edge,JsonElement> responseKeys=new IdentityHashMap<>();
        int responseCount;
        long horizon=-1;
        String gap;
        String gapCode;
        JsonObject keyEvidence;
        String trailingGap;
        long through;
        Group(Protocol key,int index) { protocol=key;ordinal=index; }
        void extend(JsonObject check,JsonObject measurement) {
            int window=number(measurement,"matchWindowGt",number(check,"matchWindowGt",-1));
            if(window<0 && Set.of("<=","<","==","").contains(text(check,"comparison")))
                window=number(check,"limitGt",-1);
            horizon=window<0?Long.MAX_VALUE:Math.max(horizon,window);
        }
        static boolean later(Edge response,Edge trigger) {
            if(response.at()!=trigger.at())return response.at()>trigger.at();
            if(response.seq()<0||trigger.seq()<0)throw new Gap("同相位响应缺少原生先后证据");
            return response.seq()>trigger.seq();
        }
        JsonElement readKey(TimingTrace trace,Edge edge,boolean request) {
            try { return protocol.readKey(trace,edge,request); }
            catch(Gap gap) {
                gapCode="LATENCY_KEY_GAP";
                keyEvidence=obj("edge",edge.position(),"port",request?protocol.requestKey:protocol.responseKey,
                        "side",request?"request":"response");
                throw gap;
            }
        }
        void admit(TimingTrace trace,Request request,Deque<Request> pending,Deque<Request> expired) {
            while(!pending.isEmpty() && pending.peekFirst().expires<request.trigger.gt())
                expired.addLast(pending.removeFirst());
            request.key=readKey(trace,request.trigger,true);
            if(request.key!=null)for(var other:pending)if(request.key.equals(other.key)) {
                gapCode="LATENCY_AMBIGUOUS_KEY";
                keyEvidence=obj("key",request.key,"port",protocol.requestKey,
                        "first",other.trigger.position(),"second",request.trigger.position());
                throw new Gap("同时待响应的请求标识重复 "+request.key+" @ "+other.trigger.position()+" 与 "+request.trigger.position());
            }
            pending.addLast(request);
        }
        void pair(TimingTrace trace) {
            if (!Set.of("FIFO","KEYED","MERGE","BROADCAST").contains(protocol.pairing))
                throw new Gap("未定义的配对关系 "+protocol.pairing);
            var source=trace.series(protocol.source,protocol.event);
            var target=trace.series(protocol.destination,protocol.event);
            through=Math.min(source.through,target.through);
            trailingGap=source.through<target.through?source.gap:target.gap;
            var triggers=protocol.observed(source,protocol.from,through);
            var responses=protocol.observed(target,protocol.to,through);
            responseCount=responses.size();
            for(var e:triggers) requests.add(new Request(e,horizon==Long.MAX_VALUE?horizon:e.gt()+horizon));
            int next=0;
            var pending=new ArrayDeque<Request>();
            var expired=new ArrayDeque<Request>();
            for(var response:responses) {
                while(next<requests.size() && later(response,requests.get(next).trigger))
                    admit(trace,requests.get(next++),pending,expired);
                var key=readKey(trace,response,false);
                if(key!=null)responseKeys.put(response,key);
                // Deadline is inclusive through post(deadline), even for a pre trigger.
                while(!pending.isEmpty() && pending.peekFirst().expires<response.gt())expired.addLast(pending.removeFirst());
                boolean used=false;
                for(var it=pending.iterator();it.hasNext();) {
                    var request=it.next();
                    if(!Objects.equals(request.key,key))continue;
                    request.response=response;
                    request.reply=key;
                    it.remove();
                    used=true;
                    if(!protocol.pairing.equals("MERGE") && !protocol.pairing.equals("BROADCAST"))break;
                }
                if(!used) {
                    // A late transition is still a measurement. It is not a successful match.
                    for(var it=expired.iterator();it.hasNext();) {
                        var request=it.next();
                        if(!Objects.equals(request.key,key))continue;
                        request.late=response;
                        request.reply=key;
                        it.remove();
                        used=true;
                        break;
                    }
                }
                if(!used)extras.add(response);
            }
            while(next<requests.size())admit(trace,requests.get(next++),pending,expired);
        }
        JsonObject report(TimingTrace trace) {
            var p=protocol;
            var row=obj("trial",trace.id,"group",ordinal,"protocolId",p.id,"pairing",p.pairing,
                    "source",p.source,"destination",p.destination,"from",p.from,"to",p.to,
                    "observation",p.event?"event":"boundary");
            if(!p.requestKey.isBlank())row.addProperty("requestKey",p.requestKey);
            if(!p.responseKey.isBlank())row.addProperty("responseKey",p.responseKey);
            if(gap!=null) {
                row.addProperty("gap",gap);
                if(gapCode!=null)row.addProperty("code",gapCode);
                if(keyEvidence!=null)row.add("keyEvidence",keyEvidence);
                return row;
            }
            if(trailingGap!=null) {
                row.add("observedThrough",coordinate(through));
                row.addProperty("gap",trailingGap);
            }
            if(horizon!=Long.MAX_VALUE)row.addProperty("matchWindowGt",horizon);
            var entries=new JsonArray();
            for(int i=0;i<requests.size();i++)entries.add(requests.get(i).describe(i));
            row.add("pairs",entries);
            row.addProperty("triggerCount",requests.size());
            row.addProperty("responseCount",responseCount);
            row.addProperty("matchedCount",requests.stream().filter(r->r.response!=null).count());
            var unpaired=new JsonArray();
            for(var extra:extras) {
                var position=extra.position();
                if(responseKeys.containsKey(extra))position.add("responseKey",responseKeys.get(extra));
                unpaired.add(position);
            }
            row.add("extraResponses",unpaired);
            return row;
        }
    }

    private final Map<Protocol,Group> groups=new LinkedHashMap<>();
    private final Map<JsonObject,List<Group>> measurements=new IdentityHashMap<>();
    private final TimingTrace trace;

    LatencyAudit(TimingTrace trace,JsonArray obligations,JsonArray results) {
        this.trace=trace;
        for(var item:obligations) {
            var check=item.getAsJsonObject();
            if(!applies(check))continue;
            var used=new ArrayList<Group>();
            var entries=rows(check,"measurements");
            if(entries.isEmpty()) {
                entries=new JsonArray();
                entries.add(check);
            }
            for(var entry:entries) {
                var m=entry.getAsJsonObject();
                if(m.has("kind")&&!text(m,"kind").equals("latency")) {used.add(null);continue;}
                var metadata=check.deepCopy();
                for(var field:m.entrySet())metadata.add(field.getKey(),field.getValue());
                var protocol=Protocol.of(metadata);
                var group=groups.computeIfAbsent(protocol,key->new Group(key,groups.size()));
                group.extend(check,metadata);
                used.add(group);
            }
            measurements.put(check,used);
        }
        for(var group:groups.values()) {
            try { group.pair(trace); }
            catch(Gap gap) { group.gap=gap.getMessage(); }
            results.add(group.report(trace));
        }
    }
    static boolean applies(JsonObject check) {
        // A completed geometry guard can short-circuit a mixed requirement.
        // An old acceptance result cannot establish this for a new layout.
        if("require".equals(text(check,"operation")) && "PASS".equals(text(check,"status"))
                && "assembled cells and partition bounds".equals(text(check,"basis")))return false;
        return text(check,"operation").equals("latency") ||
                rows(check,"measurements").asList().stream().anyMatch(m->text(m.getAsJsonObject(),"kind").equals("latency"));
    }
    private static Object expression(JsonObject e,List<Group> groups,JsonArray measures,int index) {
        if(e.has("measurement")) {
            int slot=number(e,"measurement");
            var group=groups.get(slot);
            if(group==null) {
                var measure=measures.get(slot).getAsJsonObject();
                if(measure.has("measuredValue"))return Aggregates.decode(measure.get("measuredValue"));
                throw new Gap("未取得组合约束的其他测量");
            }
            if(group.gap!=null)throw new Gap(group.gap);
            if(index>=group.requests.size())throw new Gap("组合约束各端口请求未一一对应");
            var request=group.requests.get(index);
            if(request.response==null)throw new Gap("未配对的延时请求");
            return Numbers.duration(request.response.gt()-request.trigger.gt());
        }
        if(e.has("value")) return Aggregates.decode(e.get("value"));
        if(e.has("condition")) {
            boolean selected=Numbers.bool(expression(e.getAsJsonObject("condition"),groups,measures,index));
            return expression(e.getAsJsonObject(selected?"ifTrue":"ifFalse"),groups,measures,index);
        }
        String op=text(e,"operator");
        if(e.has("operand"))return Numbers.unary(op,expression(e.getAsJsonObject("operand"),groups,measures,index));
        if(!e.has("left")||!e.has("right"))throw new Gap("组合判据仍有未绑定项");
        Object left=expression(e.getAsJsonObject("left"),groups,measures,index);
        if(op.equals("&&")&&!Numbers.bool(left))return false;
        if(op.equals("||")&&Numbers.bool(left))return true;
        return Numbers.binary(op,left,expression(e.getAsJsonObject("right"),groups,measures,index));
    }

    JsonObject evaluate(JsonObject check) {
        var linked=measurements.get(check);
        var group=linked.stream().filter(Objects::nonNull).findFirst().orElseThrow();
        if(group.gap!=null) {
            if(group.gapCode==null)throw new Gap(group.gap);
            return obj("trial",trace.id,"group",group.ordinal,"protocolId",group.protocol.id,
                    "status","INCONCLUSIVE","code",group.gapCode,"message",group.gap,
                    "keyEvidence",group.keyEvidence,"observedTriggers",group.requests.size());
        }
        var details=new JsonArray();
        var proof=obj("trial",trace.id,"group",group.ordinal,"protocolId",group.protocol.id,"triggerCount",group.requests.size());
        if (group.requests.isEmpty()) {
            if(!group.extras.isEmpty()) {
                proof.addProperty("status","FAIL");
                proof.addProperty("code","EXTRA_RESPONSE");
                proof.addProperty("firstViolationGt",group.extras.getFirst().gt());
                return proof;
            }
            if(group.trailingGap!=null)throw new Gap(group.trailingGap);
            proof.addProperty("status","UNCOVERED");
            proof.addProperty("code","NO_TRIGGER");
            return proof;
        }
        String op=text(check,"comparison");
        if(op.isEmpty())op="<=";
        int limit=number(check,"limitGt",-1);
        boolean upper=limit>=0 && Set.of("<=","<","==").contains(op);
        String verdict="PASS";
        for(int i=0;i<group.requests.size();i++) {
            var request=group.requests.get(i);
            var result=obj("index",i,"triggerGt",request.trigger.gt(),"status","PASS");
            long deadline=(long)request.trigger.gt()+limit;
            if(upper)result.addProperty("deadlineGt",deadline);
            try {
                if(request.response==null) {
                    if(request.late!=null)result.addProperty("observedLatencyGt",request.late.gt()-request.trigger.gt());
                    if(upper && group.through>=2L*deadline+1) {
                        result.addProperty("status","FAIL");
                        result.addProperty("code",request.late!=null?"LATENCY_EXCEEDED":"MISSING_RESPONSE");
                        result.addProperty("firstViolationGt",deadline);
                    } else throw new Gap("请求尚无可用响应且未采满截止边界");
                } else {
                    int delay=request.response.gt()-request.trigger.gt();
                    result.addProperty("latencyGt",delay);
                    result.addProperty("responseGt",request.response.gt());
                    boolean pass=check.has("predicate")?Numbers.bool(expression(check.getAsJsonObject("predicate"),linked,rows(check,"measurements"),i)):
                            Numbers.bool(Numbers.binary(op,Numbers.duration(delay),Numbers.duration(limit)));
                    if(!pass) {
                        result.addProperty("status","FAIL");
                        result.addProperty("code",upper&&delay>limit?"LATENCY_EXCEEDED":"LATENCY_VIOLATION");
                        result.addProperty("firstViolationGt",upper?Math.min(deadline,request.response.gt()):request.response.gt());
                    } else verifyReceiver(check,group.protocol,request,result);
                }
            } catch(Gap gap) {
                result.addProperty("status","INCONCLUSIVE");result.addProperty("code","LATENCY_GAP");
                result.addProperty("message",gap.getMessage());
            }
            String status=text(result,"status");
            if("FAIL".equals(status) && !verdict.equals("FAIL") || status.equals("INCONCLUSIVE")&&verdict.equals("PASS")) {
                verdict=status;
                for(String k:List.of("code","firstViolationGt","firstViolationPhase","port","triggerGt","responseGt","latencyGt",
                        "observedLatencyGt","deadlineGt","message")) {
                    if(result.has(k))proof.add(k,result.get(k));
                    else proof.remove(k);
                }
            }
            details.add(result);
        }
        if(!group.extras.isEmpty() &&
                (!verdict.equals("FAIL") || group.extras.getFirst().gt()<number(proof,"firstViolationGt",Integer.MAX_VALUE))) {
            verdict="FAIL";
            for(String k:List.of("triggerGt","responseGt","latencyGt","observedLatencyGt","deadlineGt","message","port"))
                proof.remove(k);
            proof.addProperty("code","EXTRA_RESPONSE");
            proof.addProperty("firstViolationGt",group.extras.getFirst().gt());
            proof.addProperty("firstViolationPhase",group.extras.getFirst().phase());
        }
        if(verdict.equals("PASS") && group.trailingGap!=null) {
            verdict="INCONCLUSIVE";
            proof.addProperty("code","LATENCY_GAP");
            proof.addProperty("message",group.trailingGap);
        }
        proof.addProperty("status",verdict);
        proof.add("requests",details);
        return proof;
    }

    /** Stable data is checked on all receiving contacts, in the frozen lane order. */
    private void verifyReceiver(JsonObject check,Protocol protocol,Request request,JsonObject proof) {
        int stable=number(check,"stableGt",0);
        var mapping=rows(check,"laneMap");
        if(stable<=0 && mapping.isEmpty())return;
        var expected=new LinkedHashMap<String,Integer>();
        for(var e:mapping) {
            var row=e.getAsJsonObject();
            String src=text(row,"source"),dest=text(row,"destination");
            if(src.isBlank()||dest.isBlank()||expected.containsKey(dest))throw new Gap("缺少唯一的接收位映射");
            expected.put(dest,trace.level(src,request.trigger.at()));
        }
        if(expected.isEmpty())expected.put(protocol.destination,trace.level(protocol.destination,request.response.at()));
        long until=shift(request.response.at(),stable);
        for(long pos=request.response.at();pos<=until;pos++)for(var lane:expected.entrySet())
            if(trace.level(lane.getKey(),pos)!=lane.getValue()) {
                proof.addProperty("status","FAIL");
                proof.addProperty("code",pos==request.response.at()?"LANE_MAPPING":"UNSTABLE_RECEIVER");
                proof.addProperty("port",lane.getKey());
                proof.addProperty("firstViolationGt",tick(pos));
                proof.addProperty("firstViolationPhase",phase(pos));
                return;
            }
        proof.add("stableThrough",coordinate(until));
    }
}
