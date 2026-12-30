package dev.rsl.core;

import com.google.gson.*;
import dev.rsl.core.Scenario.Action;
import dev.rsl.core.Scenario.Check;
import dev.rsl.core.Scenario.Trial;
import java.io.IOException;
import java.util.*;

import static dev.rsl.core.Json.obj;

/** Interpreter for a frozen test. Native execution and evidence replay supply their own
 * reads and effects. A wait hands control back at a sealed boundary, never mid-tick. */
public final class TrialScript {
    public record Position(int gt,int seq) implements Comparable<Position> {
        @Override public int compareTo(Position b) {
            int order=Integer.compare(gt,b.gt);
            return order!=0?order:Integer.compare(seq,b.seq);
        }
    }
    public interface Effects {
        /** Last event strictly before the operation became effective, or null for a read. */
        Position perform(Action step) throws IOException;
        default Position perform(int actionIndex,Action step) throws IOException { return perform(step); }
        JsonObject history();
    }
    private final Trial plan;
    private final JsonObject script;
    private final ActionValues values;
    private final Blueprint bp;
    private AssertionRead reads;
    private final ArrayList<Action> issued=new ArrayList<>();
    private final ArrayList<Check> checks=new ArrayList<>();
    private final List<JsonObject> feedback=new ArrayList<>();
    private final List<JsonObject> events=new ArrayList<>();
    private final List<JsonObject> skipped=new ArrayList<>();
    private final Map<Integer,Position> returns=new HashMap<>();
    private final Set<Integer> gaps=new HashSet<>();
    private Position cursor=new Position(0,0);
    private JsonArray program;
    private String stage;
    private int pc,until,start=-1,warmup,duration;
    private boolean end;
    private final Set<String> missingDeaths=new LinkedHashSet<>();
    private int groupFirst;
    private String pending;
    private String inputFailure;
    private Position pendingStart;

    public static boolean available(Scenario spec, Trial trial) {
        var policy=spec.dependencies().getAsJsonObject("inputPolicy");
        return policy!=null && policy.getAsJsonObject("trials").getAsJsonObject(trial.id()).has("script");
    }
    public TrialScript(Blueprint bp,Scenario scenario,Trial plan,ActionValues values) {
        this.bp=bp;
        this.plan=plan;
        this.values=values;
        this.reads=new AssertionRead(bp,values);
        script=scenario.dependencies().getAsJsonObject("inputPolicy").getAsJsonObject("trials")
                .getAsJsonObject(plan.id()).getAsJsonObject("script");
        stage=script.getAsJsonArray("setup").isEmpty()?"timeline":"setup";
        reads.setup(setup());
        program=script.getAsJsonArray(stage);
    }
    public boolean setup() { return stage.equals("setup"); }
    public boolean done() { return end; }
    public int warmup() { return warmup; }
    public int duration() { return duration; }
    public List<JsonObject> feedback() { return feedback; }
    public List<JsonObject> skipped() { return skipped; }
    public void eventsComplete(boolean complete) { reads.eventsComplete(complete); }
    public void sample(int gt,String phase,Map<String,Integer> levels) {
        reads.sample(gt,phase,levels);
        values.sample(gt,phase,levels);
    }
    public void spatial(int gt,String phase,JsonObject sample) { reads.spatial(gt,phase,sample); }
    public void event(JsonObject row) {
        events.add(row);
        reads.event(row);
    }
    public int sequence() { return events.size(); }
    public JsonObject checkpoint() {
        return obj("pc",pc,"stage",stage,"until",until,"start",start,"eventSeq",events.size(),
                "cursor",cursor,"returns",returns,"pending",pending,"pendingStart",pendingStart);
    }
    public void initialSubscriptions(Effects effects) throws IOException {
        if(setup() || inputFailure!=null)return;
        while(pc<program.size()) {
            var step=program.get(pc).getAsJsonObject();
            if(!step.has("action") || step.has("when"))break;
            var action=plan.actions().get(number(step,"action"));
            if(!action.kind().equals("observe"))break;
            effects.perform(number(step,"action"),action);
            issued.add(action);
            pc++;
        }
    }

    private static int number(JsonObject row,String field) { return row.get(field).getAsInt(); }
    private static Action at(Action action,int gt,boolean post) {
        var data=action.data();
        if (post && action.kind().equals("evaluate")) {
            data=data.deepCopy();
            data.addProperty("phase","post");
        }
        return new Action(gt,action.kind(),action.port(),data,action.source());
    }
    private static int eventGt(List<JsonObject> events,int sequence,int fallback) {
        return sequence>0 && sequence<=events.size()?number(events.get(sequence-1),"gt"):fallback;
    }
    private static boolean eventTerm(JsonElement element) {
        if(element.isJsonObject()) {
            var node=element.getAsJsonObject();
            if(node.has("op") && node.get("op").isJsonPrimitive()) {
                String op=node.get("op").getAsString();
                if(Set.of("rise","fall","atEvent","ordered").contains(op))return true;
                if(op.equals("logistics") && Set.of("entered","killedIn").contains(node.get("name").getAsString()))return true;
            }
            for(var item:node.entrySet())if(eventTerm(item.getValue()))return true;
        } else if(element.isJsonArray())for(var item:element.getAsJsonArray())if(eventTerm(item))return true;
        return false;
    }
    /** dt is stage-local. Setup history is rebased once its actual duration is known. */
    public void run(int dt,boolean post,Effects effects) throws IOException {
        if(end || dt<until)return;
        if (pending!=null) {
            if(!post)return;
            if (!"group".equals(pending))throw new IllegalStateException(pending);
        }
        while(pc<program.size()) {
            var op=program.get(pc).getAsJsonObject();
            if(inputFailure!=null && pending==null) {
                if(op.has("checks"))for(var child:op.getAsJsonArray("checks"))
                    skipped.add(obj("check",child,"stage",stage,"gt",dt,"reason",inputFailure));
                if(op.has("action"))skipped.add(obj("action",op.get("action"),"stage",stage,"gt",dt,"reason",inputFailure));
                pc++;
                continue;
            }
            if(!values.enabled(op.getAsJsonObject("when"),dt,post?"post":"action")) {
                String reason=values.conditionGap()==null?"BRANCH_NOT_TAKEN":"DEPENDENCY_GAP";
                if(op.has("checks"))for(var child:op.getAsJsonArray("checks"))
                    skipped.add(obj("check",child,"stage",stage,"gt",dt,"reason",reason));
                if(op.has("action") && values.conditionGap()!=null)
                    skipped.add(obj("action",op.get("action"),"stage",stage,"gt",dt,"reason",reason));
                pc++;
                continue;
            }
            if(op.has("wait")) {
                int d=number(op,"wait");
                pc++;
                if(d==0)continue;
                until=Math.addExact(dt,d);
                cursor=new Position(until,events.size());
                return;
            }
            if(op.has("action")) {
                if(post && op.get("needsOpen").getAsBoolean())return;
                var action=at(plan.actions().get(number(op,"action")),dt,post);
                var effect=effects.perform(number(op,"action"),action);
                issued.add(action);
                if(effect!=null)cursor=effect;
                pc++;
                continue;
            }
            if(op.has("settlement")) {
                if(!post)return;
                var history=effects.history();
                var expression=op.getAsJsonObject("settlement");
                String subject=expression.getAsJsonObject("source").get("name").getAsString();
                boolean missingDeath=missingDeaths.contains(subject);
                var result=missingDeath || history==null?null:LogisticsWait.evaluate(expression,history,dt,cursor.seq);
                if(result!=null && result.has("settlementGt")) {
                    int at=number(result,"settlementGt");
                    int position=result.has("settlementSeq")?number(result,"settlementSeq"):cursor.seq;
                    cursor=new Position(at,position);
                    until=at;
                } else if(!missingDeath && dt<plan.duration()) {
                    return;
                } else {
                    inputFailure=missingDeath?"DEATH_NOT_MATCHED":"DEATH_NOT_SETTLED";
                    skipped.add(obj("stage",stage,"gt",dt,"operation","deathDrops","entity",subject,
                            "source",op.get("source"),"reason",inputFailure));
                }
                pc++;
                continue;
            }
            if(!op.has("checks"))throw new IllegalArgumentException("SCRIPT "+op);
            if(!post)return;
            if(!group(op.getAsJsonArray("checks"),dt,effects))return;
            pc++;
        }
        if(post) {
            if(setup())warmup=dt;
            else duration=dt;
            end=true;
        }
    }

    private boolean group(JsonArray items,int gt,Effects effects) {
        if(start<0) {
            start=gt;
            pending="group";
            pendingStart=cursor;
            groupFirst=items.get(0).getAsInt();
            for(var id:items) {
                var check=plan.checks().get(id.getAsInt());
                var expression=check.expression().deepCopy();
                expression.addProperty("checkIndex",id.getAsInt());
                expression.addProperty("groupIndex",groupFirst);
                if(check.mode().equals("eventually") && eventTerm(expression)) {
                    expression.addProperty("cursorSeq",cursor.seq);
                    expression.addProperty("eventStartGt",cursor.gt);
                }
                checks.add(new Check(start,check.mode(),check.window(),expression,check.source()));
            }
        }
        Position latest=null;
        boolean consumed=false;
        for(var item:items) {
            int index=item.getAsInt();
            var check=plan.checks().get(index);
            boolean eventual=check.mode().equals("eventually");
            boolean timed=eventual||check.mode().equals("always");
            consumed|=timed;
            boolean event=eventual && eventTerm(check.expression());
            int from=event?pendingStart.gt:start;
            int deadline=Math.addExact(from,check.window());
            if(!returns.containsKey(index)) {
                String outcome="COMPLETE";
                Integer matched=null;
                int sample=Math.min(gt,deadline);
                if(eventual) {
                    String status;
                    var history=effects.history();
                    JsonObject logistics=history==null?null:LogisticsWait.eventually(check.expression(),history,from,sample,pendingStart.seq,reads);
                    if(logistics!=null) {
                        status=logistics.get("status").getAsString();
                        if(logistics.has("matchedSeq"))matched=number(logistics,"matchedSeq");
                    } else {
                        reads.start(from);
                        reads.cursor(pendingStart.seq);
                        var result=reads.evaluateEventually(check.expression(),sample,"post");
                        status=result.status();
                        matched=result.matchedSeq();
                    }
                    if(status.equals("INCONCLUSIVE"))gaps.add(index);
                    if(status.equals("PASS")) outcome="MATCH";
                    else if(gt<deadline)continue;
                    else outcome=gaps.contains(index)?"INCONCLUSIVE":status.equals("ERROR")?"ERROR":"TIMEOUT";
                    if(event && "killedIn".equals(LogisticsWait.str(check.expression(),"name",""))) {
                        var source=check.expression().getAsJsonObject("source");
                        if(source!=null) {
                            String alias=source.get("name").getAsString();
                            if(outcome.equals("MATCH"))missingDeaths.remove(alias);
                            else missingDeaths.add(alias);
                        }
                    }
                } else if(gt<deadline)continue;
                var returned=matched!=null && event && outcome.equals("MATCH")
                        ? new Position(eventGt(events,matched,sample),matched):new Position(sample,events.size());
                returns.put(index,returned);
                if(timed) {
                    var row=obj("stage",stage,"check",index,"group",groupFirst,"fromGt",start,
                            "eventStartGt",pendingStart.gt,"cursorSeq",pendingStart.seq,
                            "deadlineGt",deadline,"gt",gt,"outcome",outcome);
                    if(matched!=null)row.addProperty("matchedSeq",matched);
                    if(check.expression().has("inputEffect")) {
                        row.add("inputAction",check.expression().get("inputAction"));
                        row.addProperty("requestGt",pendingStart.gt);
                        row.addProperty("requestSeq",pendingStart.seq);
                        if(outcome.equals("MATCH")) {
                            row.addProperty("effectiveGt",returned.gt);
                            row.addProperty("effectiveSeq",returned.seq);
                        } else inputFailure=outcome.equals("INCONCLUSIVE")?"MISSING_INPUT_EFFECT":"INPUT_NOT_EFFECTIVE";
                    }
                    feedback.add(row);
                }
            }
            var returned=returns.get(index);
            if(latest==null || returned.compareTo(latest)>0)latest=returned;
        }
        if (returns.size()<items.size())return false;
        if(consumed || items.size()>1)cursor=latest;
        returns.clear();
        gaps.clear();
        start=-1;
        pending=null;
        return true;
    }

    public void timeline() {
        if(!setup()||!end)throw new IllegalStateException("setup");
        issued.replaceAll(a->at(a,a.gt()-warmup,false));
        checks.replaceAll(c->{
            if(c.expression().has("eventStartGt"))shift(c.expression(),"eventStartGt",warmup);
            return new Check(c.gt()-warmup,c.mode(),c.window(),c.expression(),c.source());
        });
        for(var row:feedback)for(String field:List.of("fromGt","eventStartGt","deadlineGt","gt","requestGt","effectiveGt"))
            if(row.has(field))shift(row,field,warmup);
        for(var row:skipped)shift(row,"gt",warmup);
        for(var event:events)shift(event,"gt",warmup);
        values.beginTimeline();
        boolean complete=reads.eventsComplete();
        reads=new AssertionRead(bp,values);
        reads.eventsComplete(complete);
        events.forEach(reads::event);
        cursor=new Position(0,events.size());
        stage="timeline";
        program=script.getAsJsonArray(stage);
        pc=until=0;
        end=false;
    }
    private static void shift(JsonObject o,String key,int dt) {
        o.addProperty(key,number(o,key)-dt);
    }

    public Trial resolved() {
        if(!end || setup())throw new ActionValues.Missing("缺少完整脚本轨迹 "+plan.id());
        return new Trial(plan.id(),warmup,duration,List.copyOf(issued),List.copyOf(checks));
    }
}
