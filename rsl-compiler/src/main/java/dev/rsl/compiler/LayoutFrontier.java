package dev.rsl.compiler;

import com.google.gson.JsonObject;
import dev.rsl.core.Blueprint;
import dev.rsl.lang.SyntaxError;
import dev.rsl.route.Layout;
import dev.rsl.route.PlacementMetrics;
import dev.rsl.route.PlacementOrder;
import dev.rsl.route.WorkBudget;
import java.util.*;

/** Carry nondominated placements through the same assembly and physical checks as the first one. */
public final class LayoutFrontier implements AutoCloseable {
    private static final ThreadLocal<LayoutFrontier> ACTIVE=new ThreadLocal<>();
    private final LayoutFrontier enclosing=ACTIVE.get();
    private record Step(String owner,String part,Layout.Result result,boolean alternatives,
                        boolean outer,boolean complete,boolean expand,int index) {
        Blueprint selected() { return result.alternatives().get(index); }
        Step next() { return new Step(owner,part,result,alternatives,outer,complete,false,index+1); }
    }
    private final List<Step> steps=new ArrayList<>();
    private final Map<String,String> selections=new LinkedHashMap<>();
    private List<Step> prefix=List.of();
    private final boolean enabled;
    private boolean replaying;
    private boolean broaden;
    private Layout.Result partial;
    private PlacementOrder currentOrder;

    public LayoutFrontier(boolean enabled) {
        this.enabled=enabled;
        ACTIVE.set(this);
    }
    static LayoutFrontier local() { return ACTIVE.get()==null?new LayoutFrontier(false):null; }
    static void start(Map<String,String> forced) {
        var scope=ACTIVE.get();
        if(scope==null)return;
        scope.steps.clear();
        if(scope.replaying)forced.putAll(scope.selections);
    }
    static void keep(String key,String selected) {
        var scope=ACTIVE.get();
        if(scope!=null)scope.selections.put(key,selected);
    }
    static void retry() {
        var scope=ACTIVE.get();
        if(scope!=null) {
            scope.steps.clear();
            scope.prefix=List.of();
            scope.selections.clear();
            scope.broaden=false;
            scope.partial=null;
        }
    }
    static Layout.Result solve(String owner,String part,Layout solver,WorkBudget budget) {
        var scope=ACTIVE.get();
        if(scope==null)return solver.solve(budget);
        if(scope.steps.size()<scope.prefix.size()) {
            Step step=scope.prefix.get(scope.steps.size());
            if(!step.owner.equals(owner) || !step.part.equals(part))
                throw new IllegalArgumentException("LAYOUT_REPLAY "+owner+"/"+part);
            scope.steps.add(step);
            var result=step.result;
            return new Layout.Result(result.status(),step.selected(),result.detail(),result.alternatives(),
                    budget.progress(),result.diagnostics());
        }
        boolean expanded=scope.broaden;
        scope.broaden=false;
        if(expanded)solver.remainingPlacements();
        var result=solver.solve(budget);
        if(!solver.partialLayout() && result.blueprint()!=null && result.status()==Layout.Status.BUDGET_EXHAUSTED)
            scope.partial=result;
        if(result.blueprint()!=null) {
            int index=expanded && result.alternatives().size()>1?1:0;
            var step=new Step(owner,part,result,solver.paretoPreference() || solver.outerPreference(),
                    solver.outerPreference(),!solver.partialLayout(),solver.stoppedAtFirst(),index);
            scope.steps.add(step);
            if(index!=0)return new Layout.Result(result.status(),step.selected(),result.detail(),
                    result.alternatives(),budget.progress(),result.diagnostics());
        }
        return result;
    }
    static boolean retaining(Layout.Result result) {
        var scope=ACTIVE.get();
        return scope!=null && scope.partial==result;
    }
    public String stopReason() { return partial==null?null:partial.detail(); }
    static boolean charged() {
        var scope=ACTIVE.get();
        return scope!=null && scope.replaying && scope.steps.stream().anyMatch(Step::complete);
    }
    static boolean replaying() {
        var scope=ACTIVE.get();
        return scope!=null && scope.replaying;
    }
    static String candidateId() {
        var scope=ACTIVE.get();
        if(scope!=null && !scope.steps.isEmpty()) {
            Step last=scope.steps.getLast();
            if(last.owner.isEmpty() && last.alternatives && last.result.blueprint()!=null
                    && scope.steps.stream().filter(step->step.owner.isEmpty()).count()==1)
                return last.selected().candidateId();
        }
        return dev.rsl.core.Json.id("candidate");
    }

    // Only the unchanged prefix is reusable. Ancestors following a different child are solved anew.
    public boolean compareAtAssembly() {
        return steps.stream().anyMatch(s->s.outer && s.result.alternatives().size()>1);
    }
    /** Direct compiler and IR callers request a single layout. Compare here, without
     * taking a physical step or publishing siblings when the requested stage is layout. */
    static JsonObject selectLayout(JsonObject logic,JsonObject assembled,PlacementMetrics metrics,WorkBudget budget) {
        var scope=ACTIVE.get();
        if(scope==null || scope.enabled || !scope.replaying && !scope.compareAtAssembly())return assembled;
        scope.currentOrder=PlacementOrder.assembly(assembled.getAsJsonObject("metadata"),metrics);
        if(scope.replaying)return assembled;
        var best=scope.currentOrder;
        while(scope.advance(false)) {
            scope.replaying=true;
            try {
                var next=IrPipeline.resume(logic,"layout",budget);
                if(scope.currentOrder.compare(best)==-1) {
                    assembled=next;
                    best=scope.currentOrder;
                }
            } catch(SyntaxError error) { rejectLocalConflict(error); }
        }
        assembled.add("budget",dev.rsl.core.Json.GSON.toJsonTree(budget.progress()));
        return assembled;
    }
    static String retryPlacement(WorkBudget work) {
        var scope=ACTIVE.get();
        if(scope==null || !scope.advance(true))return null;
        int index=scope.broaden?scope.prefix.size():scope.prefix.size()-1;
        var step=scope.steps.get(index);
        String description=step.owner+"/"+step.part+" placement "+(step.index+2);
        work.spend(WorkBudget.Kind.BACKTRACK,"retry "+description);
        scope.steps.clear();
        return description;
    }
    private boolean advance(boolean rejected) {
        for(int i=steps.size()-1;i>=0;i--) {
            Step current=steps.get(i);
            if(rejected?current.complete:!current.alternatives)continue;
            boolean expand=rejected && current.expand;
            if(!expand && current.index+1>=current.result.alternatives().size())continue;
            broaden=expand;
            prefix=new ArrayList<>(steps.subList(0,i));
            if(!expand)prefix.add(current.next());
            return true;
        }
        return false;
    }
    public RslCompiler.Output next(RslCompiler.Output primary,WorkBudget budget) {
        while(enabled && advance(false)) {
            replaying=true;
            var stages=new LinkedHashMap<String,JsonObject>();
            for(String name:List.of("structure","logic"))stages.put(name,primary.ir().get(name).deepCopy());
            try {
                var layout=IrPipeline.resume(stages.get("logic"),"layout",budget);
                var physical=IrPipeline.resume(layout,"physical",budget);
                stages.put("layout",layout);
                stages.put("physical",physical);
                return new RslCompiler.Output(IrPipeline.materialize(physical),stages);
            } catch(SyntaxError error) { rejectLocalConflict(error); }
        }
        return null;
    }
    private static void rejectLocalConflict(SyntaxError error) {
        // A child's local tradeoff need not fit the outer machine.
        switch(error.code()) {
            case "NO_SOLUTION","SEARCH_STALLED","BOUNDS","WIRE_SHORT","ORIENTATION","SUPPORT","CONFLICT",
                    "CLEARANCE","OVERLAP","COLLISION","OCCUPIED","DOCK","HARD_CONSTRAINT" -> {}
            default -> throw error;
        }
    }
    @Override public void close() {
        if(enclosing==null)ACTIVE.remove(); else ACTIVE.set(enclosing);
    }
}
