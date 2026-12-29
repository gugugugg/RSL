package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.route.Layout;
import dev.rsl.route.WorkBudget;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** One compilation's immutable starting point. A previous verdict is never a substitute for this build's checks. */
public final class IncrementalLayout implements AutoCloseable {
    private final Blueprint previous;
    private final JsonObject saved;
    private final Layout.Site site;
    private static final ThreadLocal<IncrementalLayout> ACTIVE=new ThreadLocal<>();
    private final IncrementalLayout enclosing=ACTIVE.get();
    private final String fallback;
    private record Trigger(Blueprint parent,Layout.Feedback cause,Set<String> authorized) {}
    private static final ThreadLocal<Trigger> FEEDBACK=new ThreadLocal<>();

    public static WorkBudget.Scope repairing(Blueprint parent,Layout.Feedback cause,Set<String> authorized) {
        var old=FEEDBACK.get();
        FEEDBACK.set(new Trigger(parent,cause,Set.copyOf(authorized)));
        return ()->{ if(old==null)FEEDBACK.remove(); else FEEDBACK.set(old); };
    }

    public IncrementalLayout(Blueprint previous,JsonObject saved,Layout.Site site) {
        this.previous=previous;
        this.saved=saved;
        this.site=site;
        String reason=null;
        if(previous!=null) {
            if(saved==null)reason="missing layout checkpoint";
            else try {
                if(!"layout".equals(IrPipeline.check(saved)) || !saved.has("candidateId")
                        || !previous.candidateId().equals(saved.get("candidateId").getAsString()))
                    reason="layout checkpoint does not belong to the requested candidate";
            } catch(IllegalArgumentException ex) { reason=ex.getMessage(); }
        }
        fallback=reason;
        ACTIVE.set(this);
    }
    @Override public void close() {
        if(enclosing==null)ACTIVE.remove(); else ACTIVE.set(enclosing);
    }
    static void configure(Layout layout,String instance,String part,Pos machineAnchor) {
        var context=ACTIVE.get();
        if(context==null || !instance.isEmpty() || !Blueprint.MAIN.equals(part))return;
        if(context.site!=null)layout.site(context.site.id(),context.site.facts(),context.site.local(machineAnchor));
        var trigger=FEEDBACK.get();
        if(trigger!=null)layout.measured(trigger.parent(),trigger.cause(),trigger.authorized());
        if(context.previous!=null && context.fallback==null)layout.reuseRoutes(context.previous);
    }

    private record Key(String part,Pos at) {
        String section() { return part+"/"+(at.x()>>4)+","+(at.y()>>4)+","+(at.z()>>4); }
    }
    record Reuse(Map<Key,Cell> cells,JsonObject report) {
        int count() { return cells.size(); }
        Cell cell(String part,Pos p) { return cells.isEmpty()?null:cells.get(new Key(part,p)); }
    }
    static Reuse plan(JsonObject layout,IrPipeline.Template[] templates,WorkBudget work) {
        var context=ACTIVE.get();
        if(context==null || context.previous==null)return new Reuse(Map.of(),null);
        return context.evaluate(layout,templates,work);
    }

    private Reuse evaluate(JsonObject layout,IrPipeline.Template[] templates,WorkBudget work) {
        var report=obj("parentCandidateId",previous.candidateId(),"scope","whole-machine",
                "checks","fresh logic, assembled geometry, all current receivers, obligations and profile");
        String reason=fallback;
        if(reason==null && !saved.get("entry").equals(layout.get("entry")))reason="different root entry";
        if(reason==null && (!saved.get("catalog").equals(layout.get("catalog"))
                || !previous.profileId().equals(layout.get("profileId").getAsString())))reason="target profile changed";
        if(reason!=null) {
            report.addProperty("fallback",reason);
            report.addProperty("reusedCells",0);
            report.addProperty("rebuiltCells",layout.getAsJsonArray("stamps").size());
            return new Reuse(Map.of(),report);
        }
        var graph=IrDiff.compare(saved,layout);
        report.add("invalidated",graph.get("invalidated"));
        report.add("causes",graph.get("causes"));
        var invalid=new HashSet<String>();
        graph.getAsJsonArray("invalidated").forEach(e->invalid.add(e.getAsString()));
        var old=new HashMap<Key,Cell>();
        var sections=new TreeSet<String>();
        for(var cell:previous.cells()) {
            var key=new Key(cell.part(),cell.pos());
            old.put(key,cell);
            sections.add(key.section());
        }
        var reusable=new HashMap<Key,Cell>();
        var dirty=new TreeMap<String,String>();
        var changed=new LinkedHashSet<Key>();
        int count=0;
        for(var item:layout.getAsJsonArray("stamps")) {
            var stamp=Json.GSON.fromJson(item,IrPipeline.Stamp.class);
            var t=templates[stamp.template()];
            var key=new Key(t.part(),stamp.at());
            String section=key.section();
            if(count++%256==0)work.checkpoint("compare section "+section);
            sections.add(section);
            var before=old.remove(key);
            if(before==null || !t.block().equals(before.block()) || !t.state().equals(before.state())
                    || !Objects.equals(t.owner(),before.owner()) || !t.sources().equals(before.sources())) {
                dirty.putIfAbsent(section,"cell or provenance changed at "+key.at().key());
                changed.add(key);
            } else if(invalid.contains("physical:"+(t.owner().isEmpty()?"$root":t.owner()))) {
                dirty.putIfAbsent(section,"affected implementation "+t.owner());
            } else reusable.put(key,before);
        }
        for(var key:old.keySet()) {
            changed.add(key);
            dirty.putIfAbsent(key.section(),"removed cell at "+key.at().key());
        }
        for(var key:changed) {
            for(var step:NEIGHBORS) {
                var neighbor=new Key(key.part(),key.at().add(step));
                if(reusable.containsKey(neighbor))dirty.putIfAbsent(neighbor.section(),"adjacent to "+key.at().key());
            }
        }
        work.spend(WorkBudget.Kind.RECOMPUTE,sections.size(),"invalidate changed sections and downstream dependencies");
        reusable.keySet().removeIf(k->dirty.containsKey(k.section()));
        sections.removeAll(dirty.keySet());
        report.add("reusedSections",Json.GSON.toJsonTree(sections));
        report.add("rebuiltSections",Json.GSON.toJsonTree(dirty));
        report.addProperty("reuseBasis","same profile, part, positions, block states, owner and field origins outside invalidated sections");
        report.addProperty("reusedCells",reusable.size());
        report.addProperty("rebuiltCells",count-reusable.size());
        var info=layout.getAsJsonObject("metadata").getAsJsonObject("layout");
        if(info!=null && info.has("incrementalRoutes"))report.add("routes",info.get("incrementalRoutes"));
        return new Reuse(reusable,report);
    }

    private static final List<Pos> NEIGHBORS=neighbors();
    private static List<Pos> neighbors() {
        var list=new ArrayList<Pos>();
        for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++)for(int y=-1;y<=1;y++)
            if(Math.abs(x)+Math.abs(z)<=1)list.add(new Pos(x,y,z));
        return List.copyOf(list);
    }
}
