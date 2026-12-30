package dev.rsl.core;

import com.google.gson.*;
import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.core.LogisticsWait.*;

/** Choose actual drops at the production cut, then follow only those units until each due cut. */
final class FlowCollection {
    private final Map<Integer,Integer> deadlines=new HashMap<>();
    private final int delay;
    private int latest=-1;
    private boolean incomplete;
    private final IntSummaryStatistics drops=new IntSummaryStatistics();
    private final DoubleSummaryStatistics ratios=new DoubleSummaryStatistics();

    private FlowCollection(int delay) { this.delay=delay; }
    int through(int seq) { return deadlines.getOrDefault(seq,-1); }

    static JsonObject review(JsonObject history,JsonObject query,JsonObject window,int delay) {
        if(history==null || query==null || !history.has("events") || !history.has("samples") ||
                "false".equals(str(history,"observed","true")))
            return obj("coverage","INCOMPLETE","status","INCONCLUSIVE","reason","MISSING_LOGISTICS_HISTORY");
        if(history.has("semanticRevision") && !Semantics.isV3(Semantics.revision(history)))
            return obj("coverage","INCOMPLETE","status","INCONCLUSIVE","reason","UNSUPPORTED_COLLECTION_REVISION");
        var result=new FlowCollection(delay).run(history,query,window);
        if(delay>=0 && result.has("onTime")) {
            var fixed=new FlowCollection(-1).run(history,query,window);
            result.add("production",fixed);
            if(fixed.has("onTime"))result.add("firstDelivery",fixed.get("onTime"));
        }
        return result;
    }

    private JsonObject run(JsonObject history,JsonObject query,JsonObject window) {
        int start=num(window,"fromGt",0),end=num(window,"toGt",num(history,"completedGt",num(history,"gt",0)));
        int cursor=num(window,"cursorSeq",num(query,"cursorSeq",-1));
        int through=num(window,"throughSeq",-1);
        String phase=str(window,"phase",window==null?"post":"pre");
        var post=new HashMap<Integer,Integer>();
        boolean cutoff=false;
        for(var v:array(history,"samples")) {
            var sample=v.getAsJsonObject();
            int gt=num(sample,"gt",-1),seq=num(sample,"seq",-1);
            if("post".equals(str(sample,"phase","")))post.put(gt,seq);
            if(gt==end && phase.equals(str(sample,"phase","")) && (through==-1 || through==seq)) {
                through=seq;
                cutoff=true;
            }
        }
        if(!cutoff)return obj("coverage","INCOMPLETE","status","INCONCLUSIVE","reason","RATE_END_SAMPLE_MISSING");
        String item=str(query,"item",null);
        var sources=new LinkedHashSet<String>();
        if(query.has("batches"))for(var b:array(query,"batches"))sources.add(b.getAsString());
        else sources.add(str(query,"batch","*"));
        for(var v:array(history,"events")) {
            var event=v.getAsJsonObject();
            int seq=num(event,"seq",-1),gt=num(event,"gt",-1);
            if(seq<=cursor || seq>through || gt<start || gt>end || !"drop".equals(str(event,"kind","")))continue;
            if(item!=null && !item.equals(str(event,"item","")))continue;
            boolean selected=sources.contains("*") || sources.contains(str(event,"batch",""));
            for(var candidate:array(event,"candidateBatches"))selected|=sources.contains(candidate.getAsString());
            if(!selected)continue;
            int due=delay<0?end:Math.addExact(gt,delay);
            latest=Math.max(latest,due);
            int bound=delay<0?through:post.getOrDefault(due,-1);
            if(bound<seq) {
                incomplete=true;
                bound=Integer.MAX_VALUE;
            }
            deadlines.put(seq,bound);
        }
        int observed=num(history,"completedGt",num(history,"gt",0));
        if(observed<end || observed<latest)incomplete=true;
        boolean extend=delay>=0 && latest>=end;
        int last=extend?Math.min(latest,observed):end;
        int cut=extend?post.getOrDefault(last,Integer.MAX_VALUE):through;
        var request=prefix(history,last,cut,!extend && phase.equals("pre"));
        // Preserve the legacy fallback for untagged standalone collection requests.
        if(!request.has("semanticRevision") && !Semantics.isV3())
            request.addProperty("semanticRevision",Semantics.V3);
        var q=obj("id",str(query,"id","collection"),"batches",sources,"cursorSeq",cursor,"dropOnly",true);
        q.add("targets",query.get("targets"));
        if(item!=null)q.addProperty("item",item);
        var queries=new JsonArray();
        queries.add(q);
        request.add("queries",queries);
        var ledger=FlowLedger.review(request,null,this);
        if("ERROR".equals(str(ledger,"status",""))) {
            ledger.addProperty("coverage","INCOMPLETE");
            return ledger;
        }
        var result=ledger.getAsJsonArray("queries").get(0).getAsJsonObject();
        result.add("onTime",incomplete?obj("minimum",0,"maximum",drops.getMax(),"conservative",true):result.get("firstDelivery"));
        result.add("dropped",obj("minimum",drops.getMin(),"maximum",drops.getMax()));
        result.addProperty("deadlineGt",delay);
        if(latest>=0)result.addProperty("latestDeadlineGt",latest);
        result.addProperty("observedThroughGt",last);
        result.addProperty("histories",drops.getCount());
        boolean gap=!"PASS".equals(str(result,"status",""));
        String coverage=incomplete || gap?"INCOMPLETE":drops.getMax()==0?"NO_DROPS":drops.getMin()==0?"POSSIBLE_ZERO":"COVERED";
        result.addProperty("coverage",coverage);
        if(coverage.equals("COVERED")) {
            result.add("collectionRate",obj("minimum",ratios.getMin(),"maximum",ratios.getMax(),"unit","ratio"));
        } else {
            result.addProperty("status","INCONCLUSIVE");
            if(!gap)result.addProperty("reason",incomplete?"MISSING_DELIVERY_DEADLINE":coverage);
        }
        return result;
    }

    void accept(int delivered,int dropped) {
        if(delivered>dropped)throw new IllegalArgumentException("首次送达件数大于同一历史中的实际掉落件数");
        drops.accept(dropped);
        if(dropped>0)ratios.accept((double)delivered/dropped);
    }
}
