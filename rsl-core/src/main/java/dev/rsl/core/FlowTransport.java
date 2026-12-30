package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.core.LogisticsWait.*;

/** Summarize observations without inferring a failed request from a stationary queue. */
final class FlowTransport {
    private FlowTransport() {}

    private static final Set<String> HOPPERS=Set.of("hopper","hopperPull","hopperPickup");
    private record Device(String holder,String instance,String dimension) {}
    private record Route(String kind,String from,String to,Device device) {}
    private record Leg(String from,String fromInstance,String to,String toInstance) {}
    private static final class QueueState {
        final int index;
        int peak,lastGt=-1,outgoing;
        Integer queued;
        QueueState(int index) { this.index=index; }
        void sample(JsonObject event,int end) {
            int gt=num(event,"gt",-1),through=Math.min(num(event,"throughGt",gt),end);
            if(gt<0 || through<gt || !event.has("queued"))return;
            int count=num(event,"queued",0);
            peak=Math.max(peak,Math.max(count,num(event,"queuedBefore",count)));
            if(through>=lastGt) {
                queued=count;
                lastGt=through;
            }
        }
        void report(JsonObject row,int end) {
            row.addProperty("queueIndex",index);
            if(queued==null)return;
            row.addProperty("peakQueued",peak);
            row.addProperty("lastObservedGt",lastGt);
            row.addProperty("lastQueued",queued);
            if(lastGt==end)row.addProperty("unfinished",queued);
        }
    }
    private static boolean rejected(JsonObject event) {
        if(!FlowEvidence.flag(event,"attempted") || str(event,"to",null)==null)return false;
        if(FlowEvidence.flag(event,"fullForFace"))return true;
        for(var v:array(event,"offers")) {
            var offer=v.getAsJsonObject();
            if(offer.has("accepted") && num(offer,"accepted",0)<num(offer,"requested",0))return true;
        }
        return false;
    }
    private static final class Path {
        final JsonArray waits=new JsonArray();
        final JsonObject totals=new JsonObject();
        JsonObject last;
        final Map<Leg,Integer> transfers=new LinkedHashMap<>();
        int accepted,requests,rejected,unlinked;
        int lastGt=-1;
        void sample(JsonObject event,int end) {
            int gt=num(event,"gt",-1);
            int through=Math.min(num(event,"throughGt",gt),end);
            if(gt<0 || through<gt)return;
            int observed=Math.min(num(event,"samples",through-gt+1),through-gt+1);
            int request=num(event,"requested",0),sent=num(event,"accepted",0);
            if(request>0)requests++;
            accepted=Math.addExact(accepted,sent);
            String reason=str(event,"reason","UNKNOWN");
            boolean refused=request>sent && event.has("accepted") && rejected(event) &&
                    Set.of("RECEIVER_REJECTED","NO_COMPATIBLE_SLOT").contains(reason);
            if(refused)rejected++;
            if(sent>0 && !refused || "RECEIVED".equals(str(event,"result",""))) {
                last=null;
                lastGt=through;
                return;
            }
            if(!refused && !Set.of("LOCKED","COOLDOWN","UNLOADED","NOT_TICKING","NO_RECEIVER","NO_INPUT").contains(reason))
                reason="UNKNOWN";
            int seq=num(event,"seq",-1);
            String condition=!refused?null:FlowEvidence.flag(event,"fullForFace")?"FULL_FOR_FACE":"OFFER_REJECTED";
            if(last==null || gt>lastGt+1 || !str(last,"reason","").equals(reason) ||
                    !Objects.equals(str(last,"condition",null),condition)) {
                last=obj("reason",reason,"fromGt",gt,"fromSeq",seq,"ticks",0,"confirmedRejection",refused);
                if(refused)last.addProperty("condition",condition);
                waits.add(last);
            }
            if(gt==lastGt && num(last,"ticks",0)>0)observed--;
            if(observed>0) {
                last.addProperty("ticks",num(last,"ticks",0)+observed);
                totals.addProperty(reason,num(totals,reason,0)+observed);
            }
            last.addProperty("toGt",through);
            last.addProperty("toSeq",seq);
            lastGt=through;
        }
        JsonObject report(Route route,QueueState queue,int end) {
            var row=obj("kind",route.kind,"from",route.from,"to",route.to,"instance",route.device.instance,"dimension",route.device.dimension,
                    "requests",requests,"accepted",accepted,"rejected",rejected,"waits",waits,"observedTicksByReason",totals);
            if(queue!=null) {
                // A queue belongs to the hopper, even when a minecart replaces its usual receiver.
                if(route.kind.equals("hopper") && queue.outgoing==1)queue.report(row,end);
                else row.addProperty("queueIndex",queue.index);
            }
            if(unlinked>0)row.addProperty("unlinkedAccepted",unlinked);
            if(!transfers.isEmpty()) {
                var legs=new JsonArray();
                transfers.forEach((leg,count)->legs.add(obj("from",leg.from,"to",leg.to,"fromInstance",leg.fromInstance,
                        "toInstance",leg.toInstance,"accepted",count)));
                row.add("transfers",legs);
            }
            return row;
        }
    }
    private static String owner(String slot) {
        if(slot==null)return null;
        int i=slot.lastIndexOf('#');
        return i>0?slot.substring(0,i):slot;
    }
    /** Bind the observed slot changes of a single operation. An offer alone proves no slot identity. */
    private static Collection<JsonObject> movements(JsonObject op,Map<Integer,JsonObject> legs) {
        if(legs==null || legs.isEmpty() || num(op,"accepted",0)<=0)return List.of();
        boolean push="hopper".equals(str(op,"kind",""));
        int count=0;
        String recipient=null;
        for(var leg:legs.values()) {
            int n=num(leg,"count",0);
            String from=str(leg,"from",null),to=str(leg,"to",null);
            if(n<=0 || FlowLedger.readbackConflict(leg)!=null || from==null || to==null ||
                    !Objects.equals(leg.get("role"),op.get("kind")) || !Objects.equals(leg.get("gt"),op.get("gt")) ||
                    !holder(from,str(op,"from",null)) || !push && !holder(to,str(op,"to",null)) ||
                    op.has("sourceSlot") && !op.get("sourceSlot").equals(leg.get("from")) ||
                    count==0 && op.has("recipientSlot") && !op.get("recipientSlot").equals(leg.get("to")) ||
                    recipient!=null && !recipient.equals(owner(to)))return List.of();
            for(String field:List.of("fromInstance","toInstance","item","components"))
                if(op.has(field) && !op.get(field).equals(leg.get(field)))return List.of();
            recipient=owner(to);
            count=Math.addExact(count,n);
        }
        return count==num(op,"accepted",0)?legs.values():List.of();
    }
    private static void hopper(JsonObject op,Map<Integer,JsonObject> legs,int end,Map<Device,QueueState> queues,Map<Route,Path> routes) {
        String kind=str(op,"kind","");
        boolean snapshot=kind.equals("hopperQueue"),push=snapshot || kind.equals("hopper");
        var linked=movements(op,legs);
        var source=linked.isEmpty()?op:linked.iterator().next();
        String from=owner(str(source,"from",null)),to=owner(str(source,"to",null));
        String instance=str(source,push?"fromInstance":"toInstance",null);
        var device=new Device(push?from:to,instance,str(op,"dimension",null));
        if(device.holder==null)return;
        // Failed pulls may have no instance evidence. A nearby successful transfer cannot
        // establish which generation of a replaced hopper was present for that attempt.
        if(push || instance!=null)
            queues.computeIfAbsent(device,k->new QueueState(queues.size())).sample(op,end);
        if(snapshot || from==null)return;
        var route=new Route(kind,from,to,device);
        var path=routes.computeIfAbsent(route,k->{
            if(push)queues.get(device).outgoing++;
            return new Path();
        });
        path.sample(op,end);
        if(linked.isEmpty())path.unlinked=Math.addExact(path.unlinked,num(op,"accepted",0));
        for(var row:linked) {
            var leg=new Leg(str(row,"from",null),str(row,"fromInstance",null),str(row,"to",null),str(row,"toInstance",null));
            path.transfers.merge(leg,num(row,"count",0),Math::addExact);
        }
    }
    private static boolean holder(String slot,String owner) {
        return slot!=null && owner!=null && (slot.equals(owner) || slot.startsWith(owner+"#"));
    }
    private static boolean external(String holder) {
        return holder!=null && (holder.startsWith("fixture:") || holder.startsWith("player:"));
    }
    private static boolean receipt(JsonObject leg,JsonObject operation) {
        if(!holder(str(leg,"from",null),str(operation,"from",null)) ||
                !holder(str(leg,"to",null),str(operation,"to",null)))return false;
        for(String field:List.of("requestSeq","item","components","actor"))
            if(operation.has(field) && !operation.get(field).equals(leg.get(field)))return false;
        int count=num(leg,"count",-1);
        if(count<0 || count!=num(leg,"accepted",count))return false;
        if(!leg.has("fromBefore") || !leg.has("fromAfter") ||
                num(leg,"fromBefore",0)-num(leg,"fromAfter",0)!=count)return false;
        if(!leg.has("toBefore") || !leg.has("toAfter") ||
                num(leg,"toAfter",0)-num(leg,"toBefore",0)!=count)return false;
        for(String field:List.of("sourceBefore","sourceAfter","recipientBefore","recipientAfter"))if(operation.has(field)) {
            var image=operation.getAsJsonObject(field);
            String side=field.startsWith("source")?"from":"to";
            String key=side+(field.endsWith("Before")?"Before":"After");
            if(!Objects.equals(image.get("holder"),leg.get(side)) || !Objects.equals(image.get("count"),leg.get(key)))return false;
            if(image.has("instance") && !image.get("instance").equals(leg.get(side+"Instance")))return false;
            for(String name:List.of("item","components"))if(image.has(name) && !image.get(name).equals(leg.get(name)))return false;
        }
        return true;
    }
    private static JsonArray stationary(JsonObject history) {
        var result=new JsonArray();
        var previous=new LinkedHashMap<String,JsonObject>();
        for(var value:array(history,"events")) {
            var e=value.getAsJsonObject();
            previous.remove(str(e,"from",null));
            previous.remove(str(e,"to",null));
            if(!Set.of("inventory","sample").contains(str(e,"kind","")))continue;
            String at=str(e,"at",null);
            if(at==null)continue;
            var prior=previous.put(at,e);
            if(prior==null || num(prior,"gt",0)>=num(e,"gt",0) || num(e,"count",0)<=0)continue;
            if(!Objects.equals(e.get("item"),prior.get("item")) || !Objects.equals(e.get("components"),prior.get("components"))
                    || !Objects.equals(e.get("instance"),prior.get("instance")) || !Objects.equals(e.get("count"),prior.get("count")))continue;
            result.add(obj("holder",at,"fromGt",prior.get("gt"),"toGt",e.get("gt"),"count",e.get("count"),
                    "item",e.get("item"),"reason","UNKNOWN","evidence","UNCHANGED_SAMPLES"));
        }
        return result;
    }
    static JsonObject describe(JsonObject history) {
        var cuts=array(history,"samples");
        var last=cuts.isEmpty()?null:cuts.get(cuts.size()-1);
        int sample=last==null?Integer.MAX_VALUE:last.isJsonPrimitive()?last.getAsInt():num(last.getAsJsonObject(),"gt",Integer.MAX_VALUE);
        int end=num(history,"completedGt",num(history,"gt",sample));
        var operators=new LinkedHashMap<String,Map<Integer,JsonObject>>();
        var transfers=new HashMap<String,Map<Integer,JsonObject>>();
        for(var value:array(history,"events")) {
            var e=value.getAsJsonObject();
            if(num(e,"gt",0)>end || !e.has("operation"))continue;
            if(!Set.of("move","pickup","transfer").contains(str(e,"kind","")))continue;
            boolean hopper=HOPPERS.contains(str(e,"role",""));
            if(!hopper && (!external(str(e,"to",null)) || !"take".equals(str(e,"role","take"))))continue;
            (hopper?transfers:operators).computeIfAbsent(str(e,"operation",""),k->new LinkedHashMap<>())
                    .putIfAbsent(num(e,"step",num(e,"seq",0)),e);
        }
        var routes=new LinkedHashMap<Route,Path>();
        var queues=new LinkedHashMap<Device,QueueState>();
        int requests=0,accepted=0,unverified=0;
        var settled=new HashSet<String>();
        var sampled=new HashSet<String>();
        for(var value:array(history,"operations")) {
            var e=value.getAsJsonObject();
            if(num(e,"gt",0)>end)continue;
            String kind=str(e,"kind",""),key=str(e,"operation",null);
            if(HOPPERS.contains(kind) || kind.equals("hopperQueue")) {
                if(key==null || sampled.add(key+"/"+num(e,"step",0)))hopper(e,transfers.get(key),end,queues,routes);
                continue;
            }
            if(!"take".equals(kind) || !external(str(e,"to",null)) || num(e,"requested",0)<=0)continue;
            if(key!=null && !settled.add(key))continue;
            requests++;
            int taken=num(e,"accepted",-1);
            int received=0;
            if(key!=null)for(var leg:operators.getOrDefault(key,Map.of()).values()) {
                if(!receipt(leg,e))continue;
                received=Math.addExact(received,num(leg,"count",0));
            }
            boolean transferred="TRANSFERRED".equals(str(e,"result",""));
            if(taken<0 || taken!=received || taken>num(e,"requested",0) || key==null || transferred!=(taken>0))unverified++;
            else accepted=Math.addExact(accepted,taken);
        }
        var paths=new JsonArray();
        routes.forEach((route,path)->paths.add(path.report(route,queues.get(route.device),end)));
        var levels=new JsonArray();
        queues.forEach((device,queue)->{
            var row=obj("holder",device.holder,"instance",device.instance,"dimension",device.dimension);
            queue.report(row,end);
            levels.add(row);
        });
        operators.keySet().removeAll(settled);
        return obj("observed",history!=null && history.has("operations") && !"false".equals(str(history,"observed","true")),
                "paths",paths,"queues",levels,"unchanged",stationary(history),"withdrawals",obj("requests",requests,"accepted",accepted,
                        "unverified",unverified,"withoutRequest",operators.size()));
    }
}
