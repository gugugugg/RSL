package dev.rsl.tools;

import com.google.gson.*;
import dev.rsl.compiler.LogicPlan;
import dev.rsl.core.*;
import dev.rsl.core.Scenario.*;
import dev.rsl.route.WorkBudget;

import java.util.*;
import static dev.rsl.core.Json.obj;
import static dev.rsl.tools.PreviewNetwork.display;

/** Sparse execution of the requested test boundaries. No physical observations or verdicts. */
public final class LogicPreview {
    private final LogicPlan plan;
    private final WorkBudget budget;
    private final PreviewNetwork network;
    private final long started=System.nanoTime(),initialVerify;
    private long sampledPeakHeapBytes;
    private final JsonArray checkpoints=new JsonArray(),edges=new JsonArray(),drives=new JsonArray(),
            stops=new JsonArray(),clockGaps=new JsonArray();
    private int match,mismatch,unresolved,unreached,unreachedActions,nativeChecks,nativeActions;
    private int reports,missingReports,nativeReports;
    private JsonObject firstMismatch,firstUncovered,firstUnresolved;
    private int trialIndex,nextEdge;
    private Integer edgeIndex;
    private Trial trial;

    public static JsonObject evaluate(LogicPlan plan,WorkBudget budget) {
        return new LogicPreview(plan,budget).run();
    }

    private LogicPreview(LogicPlan plan,WorkBudget budget) {
        this.plan=plan;
        this.budget=budget;
        budget.checkpoint("logic preview model");
        initialVerify=budget.count(WorkBudget.Kind.VERIFY);
        network=new PreviewNetwork(plan.model(),plan.portTypes(),budget);
    }

    private JsonObject run() {
        var summaries=new JsonArray();
        var pending=plan.pendingTeardown();
        var firstCleanup=pending.isEmpty()?null:pending.get(0).getAsJsonObject();
        for(trialIndex=0;trialIndex<plan.trials().size();trialIndex++) {
            trial=plan.trials().get(trialIndex);
            budget.checkpoint("logic preview "+trial.id());
            network.reset();
            edgeIndex=null;
            nextEdge=0;
            int checked=checkpoints.size(),issued=drives.size(),stopped=stops.size();
            runTrial();
            if(firstUncovered==null && firstCleanup!=null && firstCleanup.get("trialIndex").getAsInt()==trialIndex)
                firstUncovered=firstCleanup;
            summaries.add(obj("trial",trial.id(),"trialIndex",trialIndex,"warmupGt",trial.warmup(),
                    "durationGt",trial.duration(),"plannedActions",trial.actions().size(),"plannedChecks",trial.checks().size(),
                    "drives",drives.size()-issued,"checkpoints",checkpoints.size()-checked,
                    "edges",nextEdge,"stopped",stops.size()!=stopped));
        }
        budget.checkpoint("logic preview result");
        var out=obj("kind","logic","verdict",null,"complete",true,"designId",plan.designId(),"test",plan.test(),
                "parameters",plan.parameters(),"testParameters",plan.testParameters(),
                "match",match,"mismatch",mismatch,"unresolved",unresolved,"unreached",unreached);
        // The same unplaced equations are archived in blueprint.metadata.logicContracts.
        out.addProperty("modelId",Scenario.identity("logic-model",plan.model()));
        out.add("portTypes",plan.portTypes());
        out.add("trialSummary",summaries);
        out.add("firstMismatch",firstMismatch);
        out.add("firstUncovered",firstUncovered);
        out.add("firstUnresolved",firstUnresolved);
        out.add("checkpoints",checkpoints);
        out.add("edges",edges);
        out.add("drives",drives);
        out.add("stops",stops);
        out.add("clockGaps",clockGaps);
        var physical=obj("checks",nativeChecks,"clockGaps",clockGaps.size(),"requiresWorld",List.of(
                "initialPower","propagation","signalArrival","timing","pulses","environment"));
        if(nativeActions!=0)physical.addProperty("actions",nativeActions);
        if(nativeReports!=0)physical.addProperty("reports",nativeReports);
        if(!pending.isEmpty())physical.add("teardown",pending);
        if(plan.model().has("windowGt"))physical.add("windowGt",plan.model().get("windowGt"));
        if(plan.model().has("receivers"))physical.add("receivers",plan.model().get("receivers"));
        var coverage=obj("logic",obj("applicable",match+mismatch+unresolved>0,"checks",match+mismatch+unresolved,
                        "compared",match+mismatch,"unresolved",unresolved,"reports",reports,"missingReports",missingReports),
                "nativeOnly",physical,"unreached",obj("checks",unreached,"actions",unreachedActions,"trials",stops.size()));
        if(match+mismatch+unresolved==0)coverage.addProperty("reason","NO_APPLICABLE_VALUE_CHECKS");
        out.add("coverage",coverage);
        sampleHeap();
        out.add("metrics",obj("trials",plan.trials().size(),"edges",edges.size(),"checkpoints",checkpoints.size(),
                "verify",budget.count(WorkBudget.Kind.VERIFY)-initialVerify,"simulationTicks",0,"candidates",0,
                "nativeTrials",0,"independentSamples",0,"sampledPeakHeapBytes",sampledPeakHeapBytes,
                "elapsedMs",(System.nanoTime()-started)/1_000_000.0));
        budget.checkpoint("logic preview complete");
        return out;
    }
    private void sampleHeap() {
        var runtime=Runtime.getRuntime();
        sampledPeakHeapBytes=Math.max(sampledPeakHeapBytes,runtime.totalMemory()-runtime.freeMemory());
    }

    private record Boundary(String stage,int gt) {}
    private static Boundary boundary(Blueprint.Source source,int gt) {
        return new Boundary(source==null?(gt<0?"setup":"timeline"):source.reason(),gt);
    }
    private JsonObject row(Blueprint.Source source,int gt,String phase) {
        var chain=source==null?List.<String>of():source.chain();
        return obj("test",plan.test(),"trial",trial.id(),"trialIndex",trialIndex,"stage",boundary(source,gt).stage,
                "source",source,"generatedIndices",chain.isEmpty()?chain:chain.subList(1,chain.size()),
                "requestedGt",gt,"phase",phase,"edgeIndex",edgeIndex);
    }
    private static final class Group {
        final List<Integer> actions=new ArrayList<>(),checks=new ArrayList<>();
    }
    private void runTrial() {
        // Preserve source order within each phase. TestCompiler has already opened the next
        // boundary for an action following a post read, including waits of zero duration.
        var timeline=new TreeMap<Boundary,Group>(Comparator.comparing((Boundary x)->!x.stage.equals("setup"))
                .thenComparingInt(Boundary::gt));
        for(int i=0;i<trial.actions().size();i++) {
            var a=trial.actions().get(i);
            timeline.computeIfAbsent(boundary(a.source(),a.gt()),k->new Group()).actions.add(i);
        }
        for(int i=0;i<trial.checks().size();i++) {
            var c=trial.checks().get(i);
            timeline.computeIfAbsent(boundary(c.source(),c.gt()),k->new Group()).checks.add(i);
        }
        int actions=0,checks=0;
        for(var group:timeline.values()) {
            sampleHeap();
            var boundary=new ClockBoundary();
            int pendingAction=-1;
            int checkLimit=trial.checks().size();
            for(int index:group.actions) {
                var a=trial.actions().get(index);
                if(!a.kind().equals("drive") || a.data().has("slot") || a.data().has("when")) {
                    pendingAction=index;
                    checkLimit=a.data().has("checksBefore")?a.data().get("checksBefore").getAsInt():checks;
                    break;
                }
                actions++;
                boundary.drive(index,a);
            }
            // An unresolved drive can change what a simultaneous rising edge would sample.
            if(pendingAction<0 || checkLimit>checks)boundary.commit();
            JsonObject pendingWait=null;
            int stopAfter=-1;
            for(int index:group.checks) {
                if(index>=checkLimit)break;
                var c=trial.checks().get(index);
                var row=check(index,c);
                checks++;
                if(pendingWait==null && (c.mode().equals("eventually") || c.expression().has("inputEffect"))) {
                    pendingWait=row;
                    stopAfter=plan.waitGroupEnd(trialIndex,index);
                }
                if(index==stopAfter) {
                    stop(pendingWait,actions,checks);
                    return;
                }
            }
            if(pendingAction>=0) {
                var a=trial.actions().get(pendingAction);
                var stop=row(a.source(),a.gt(),"action");
                stop.addProperty("actionIndex",pendingAction);
                stop.addProperty("reason","LOGIC_UNSUPPORTED_ACTION "+a.kind());
                if(a.data().has("expression"))stop.add("expression",a.data().get("expression"));
                nativeActions++;
                stop(stop,actions+1,checks);
                return;
            }
        }
    }
    private void stop(JsonObject row,int actions,int checks) {
        if(firstUncovered==null)firstUncovered=row;
        int remainingActions=trial.actions().size()-actions,remainingChecks=trial.checks().size()-checks;
        unreached+=remainingChecks;
        unreachedActions+=remainingActions;
        var where=row.deepCopy();
        where.addProperty("unreachedActions",remainingActions);
        where.addProperty("unreachedChecks",remainingChecks);
        if(remainingActions>0)where.addProperty("nextActionIndex",actions);
        if(remainingChecks>0)where.addProperty("nextPlanCheckIndex",checks);
        stops.add(where);
    }

    private final class ClockBoundary {
        private final Set<String> changed=new LinkedHashSet<>();
        private int clockChanges;
        private JsonObject clockAction;
        private boolean rise,unknownHigh;
        void drive(int index,Action action) {
            int strength=action.data().get("value").getAsInt();
            String port=action.port();
            boolean high=strength!=0;
            Boolean before=network.drive(port,high);
            var d=row(action.source(),action.gt(),"action");
            d.addProperty("actionIndex",index);
            d.addProperty("port",port);
            d.addProperty("value",high);
            d.addProperty("strength",strength);
            d.addProperty("previous",before);
            drives.add(d);
            if(Objects.equals(before,high))return;
            if(port.equals(network.clock)) {
                clockChanges++;
                clockAction=d;
                rise|=high && Boolean.FALSE.equals(before);
                unknownHigh|=high && before==null;
            } else if(network.sampled(port))changed.add(port);
        }
        void commit() {
            if(unknownHigh || clockChanges>1) {
                String reason=clockChanges>1?"LOGIC_REPEATED_CLOCK":"LOGIC_CLOCK_PREVIOUS_UNKNOWN";
                edgeIndex=null;
                network.uncertainClock(reason);
                gap(clockAction,reason);
            } else if(rise) {
                edgeIndex=nextEdge++;
                clockAction.addProperty("edgeIndex",edgeIndex);
                var edge=clockAction.deepCopy();
                edge.addProperty("phase","post");
                if(!changed.isEmpty()) {
                    edge.add("simultaneous",Json.GSON.toJsonTree(changed));
                    gap(edge,"LOGIC_SIMULTANEOUS_DATA");
                }
                network.rise(changed);
                network.snapshot(edge);
                edges.add(edge);
            }
        }
        private void gap(JsonObject row,String reason) {
            var event=row.deepCopy();
            event.addProperty("edgeIndex",edgeIndex);
            event.addProperty("reason",reason);
            clockGaps.add(event);
            if(firstUncovered==null)firstUncovered=event;
        }
    }

    private JsonObject check(int index,Check check) {
        budget.spend(WorkBudget.Kind.VERIFY,"logic preview check");
        var row=row(check.source(),check.gt(),"post");
        row.addProperty("planCheckIndex",index);
        row.addProperty("mode",check.mode());
        row.add("expected",JsonNull.INSTANCE);
        row.add("ideal",JsonNull.INSTANCE);
        checkpoints.add(row);
        boolean report=check.mode().equals("report");
        if(report)reports++;
        var expression=check.expression();
        String nativeReason=switch(check.mode()) {
            case "instant","report" -> expression.has("inputEffect")?"INPUT_EFFECT":null;
            case "always","eventually" -> check.mode();
            default -> throw new IllegalArgumentException("LOGIC_CHECK "+check.mode());
        };
        var reads=new Reads();
        try {
            if(nativeReason!=null)throw new NativeRequired(nativeReason);
            boolean ok=reads.check(row,expression,check.gt(),report);
            if(report)row.addProperty("status","report");
            else if(ok) {
                row.addProperty("status","match");
                match++;
            } else {
                row.addProperty("status","mismatch");
                mismatch++;
                if(firstMismatch==null)firstMismatch=row;
            }
        } catch(NativeRequired pending) {
            if(report) { missingReports++; nativeReports++; }
            else nativeChecks++;
            row.addProperty("status","nativeOnly");
            row.addProperty("reason","NATIVE_REQUIRED "+pending.getMessage());
            row.addProperty("windowGt",check.window());
            row.add("expression",expression);
            row.addProperty("object",pending.getMessage());
            if(firstUncovered==null)firstUncovered=row;
        } catch(PreviewNetwork.Missing gap) {
            row.addProperty("status","unresolved");
            row.addProperty("reason",gap.getMessage());
            if(firstUncovered==null)firstUncovered=row;
            if(report)missingReports++;
            else {
                unresolved++;
                if(firstUnresolved==null)firstUnresolved=row;
            }
        }
        row.add("reads",reads.values);
        if(!row.has("object"))row.addProperty("object",reads.values.isEmpty()?"expression":String.join(", ",reads.values.keySet()));
        return row;
    }

    private static final class NativeRequired extends RuntimeException {
        NativeRequired(String operation) { super(operation); }
    }

    /** Keep the same typed operations, selector order and short-circuiting as the frozen test. */
    private final class Reads extends ValueProgram {
        private final JsonObject values=new JsonObject();
        private String lastPort;
        @Override protected Object observation(JsonObject query,int gt,String phase) {
            if(!query.get("op").getAsString().equals("value"))throw new NativeRequired(query.get("op").getAsString());
            String name=query.get("port").getAsString();
            var lanes=query.getAsJsonArray("lanes");
            lastPort="dut."+name+(lanes==null?"":lanes.toString());
            values.add(lastPort,JsonNull.INSTANCE);
            Object value=network.read(name,lanes);
            values.add(lastPort,display(value));
            return value;
        }
        private boolean port(JsonObject e) {
            return e!=null && new JsonPrimitive("value").equals(e.get("op"));
        }
        boolean check(JsonObject row,JsonObject e,int gt,boolean report) {
            String op=e.get("op").getAsString();
            if(report) {
                row.add("ideal",display(evaluate(e,gt,"post")));
                return true;
            }
            if(Set.of("==","!=","<",">","<=",">=").contains(op)) {
                var left=e.getAsJsonObject("left");
                var right=e.getAsJsonObject("right");
                if(port(left) || port(right)) {
                    boolean reverse=!port(left);
                    var actual=reverse?right:left;
                    row.addProperty("operator",op);
                    row.addProperty("object","dut."+actual.get("port").getAsString());
                    if(reverse)row.addProperty("expectedOnLeft",true);
                    var expected=evaluate(reverse?left:right,gt,"post");
                    row.add("expected",display(expected));
                    Object ideal;
                    try { ideal=evaluate(actual,gt,"post"); }
                    finally { if(lastPort!=null)row.addProperty("object",lastPort); }
                    row.add("ideal",display(ideal));
                    return Numbers.bool(reverse?operate(op,expected,ideal):operate(op,ideal,expected));
                }
            }
            boolean negated=op.equals("unary") && e.get("operator").getAsString().equals("!")
                    && port(e.getAsJsonObject("arg"));
            row.addProperty("expected",!negated);
            boolean value=Numbers.bool(evaluate(negated?e.getAsJsonObject("arg"):e,gt,"post"));
            row.addProperty("ideal",value);
            return value!=negated;
        }
    }
}
