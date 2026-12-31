package dev.rsl.compiler;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.core.Blueprint.Cell;
import dev.rsl.route.Layout;
import dev.rsl.route.WorkBudget;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static dev.rsl.core.Json.obj;

/** One compilation's immutable starting point. A previous verdict is never a substitute for this build's checks. */
public final class IncrementalLayout implements AutoCloseable {
    private final Blueprint previous;
    private final BlueprintIO.Parent archive;
    private final JsonObject saved;
    private final Layout.Site site;
    private static final ThreadLocal<IncrementalLayout> ACTIVE=new ThreadLocal<>();
    private final IncrementalLayout enclosing=ACTIVE.get();
    private String fallback;
    private final boolean literalParent;
    private LiteralLayout literals;
    private record Trigger(Blueprint parent,Layout.Feedback cause,Set<String> authorized) {}
    private static final ThreadLocal<Trigger> FEEDBACK=new ThreadLocal<>();

    public static WorkBudget.Scope repairing(Blueprint parent,Layout.Feedback cause,Set<String> authorized) {
        var old=FEEDBACK.get();
        FEEDBACK.set(new Trigger(parent,cause,Set.copyOf(authorized)));
        return ()->{ if(old==null)FEEDBACK.remove(); else FEEDBACK.set(old); };
    }

    private record Checkpoint(BlueprintIO.Parent archive,JsonObject saved,boolean flat,boolean streamed) {
        IncrementalLayout activate(Layout.Site site) {
            return new IncrementalLayout(archive==null?null:archive.blueprint(),saved,site,flat,streamed,archive);
        }
    }

    // Read the immutable parent while the caller parses the new source and target.
    // Only the calling thread may install the active layout or charge its search budget.
    public static final class Pending implements AutoCloseable {
        private final ExecutorService reader;
        private final FutureTask<Checkpoint> task;

        public Pending(Path old,Path file) {
            String revision=Semantics.current();
            task=new FutureTask<>(()->{
                try(var scope=Semantics.use(revision)) { return read(old,file); }
            });
            reader=old!=null && Semantics.isV4()?Executors.newSingleThreadExecutor():null;
            if(reader!=null)reader.execute(task);
        }
        public IncrementalLayout open(Layout.Site site) throws IOException {
            if(reader==null)task.run();
            try { return task.get().activate(site); }
            catch(InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("等待父候选读取时中断");
            } catch(ExecutionException ex) {
                if(ex.getCause() instanceof IOException io)throw io;
                if(ex.getCause() instanceof RuntimeException problem)throw problem;
                if(ex.getCause() instanceof Error error)throw error;
                throw new IOException(ex.getCause());
            }
        }
        @Override public void close() {
            if(reader!=null) {
                if(!task.isDone())task.cancel(true);
                reader.close();
            }
        }
    }

    public static IncrementalLayout open(Path old,Path file,Layout.Site site) throws IOException {
        return read(old,file).activate(site);
    }

    private static Checkpoint read(Path old,Path file) throws IOException {
        var archive=old==null?null:BlueprintIO.readParent(old,Semantics.current());
        var bp=archive==null?null:archive.blueprint();
        boolean flat=bp!=null && Semantics.isV4() && LiteralLayout.flat(bp);
        if(file!=null && file.toString().endsWith(".json"))file=IrFiles.stored(file);
        var saved=file==null || !java.nio.file.Files.isRegularFile(file)?null:
                Semantics.isV4() && bp!=null?LiteralLayout.header(file):IrFiles.read(file);
        boolean streamed=bp!=null && Semantics.isV4() && saved!=null;
        if(flat && saved!=null && saved.has("literalBlueprintCrc32c") &&
                saved.get("literalBlueprintCrc32c").getAsLong()!=LiteralLayout.checksum(old))
            throw new IllegalArgumentException("CANDIDATE_MISMATCH literal expansion archive / "+bp.candidateId());
        return new Checkpoint(archive,saved,flat,streamed);
    }

    public BlueprintIO.Parent archive() { return archive; }

    public IncrementalLayout(Blueprint previous,JsonObject saved,Layout.Site site) {
        this(previous,saved,site,false,false,null);
    }

    private IncrementalLayout(Blueprint previous,JsonObject saved,Layout.Site site,boolean flat,boolean streamed,
                              BlueprintIO.Parent archive) {
        this.archive=archive;
        this.literalParent=flat;
        this.previous=previous;
        this.saved=saved;
        this.site=site;
        String reason=null;
        if(previous!=null) {
            if(saved==null)reason="missing layout checkpoint";
            else {
                if(!saved.has("candidateId") || !previous.candidateId().equals(saved.get("candidateId").getAsString())
                        || !Json.GSON.toJsonTree(previous.designId()).equals(saved.get("designId"))
                        || !Json.GSON.toJsonTree(previous.profileId()).equals(saved.get("profileId")))
                    throw new IllegalArgumentException("CANDIDATE_MISMATCH layout checkpoint / "+previous.candidateId());
                try {
                    if(!"layout".equals(IrPipeline.check(saved,streamed)))reason="missing layout checkpoint";
                    else if(flat && !saved.has("literalBlueprintCrc32c"))reason="missing literal expansion receipt";
                } catch(IllegalArgumentException ex) {
                    if(!ex.getMessage().startsWith("IR_FORMAT"))throw ex;
                    reason=ex.getMessage();
                }
            }
        }
        fallback=reason;
        ACTIVE.set(this);
    }
    @Override public void close() {
        if(enclosing==null)ACTIVE.remove(); else ACTIVE.set(enclosing);
    }
    /** Check the actual target and version before the first route, not after materialization. */
    static boolean comparing() {
        var context=ACTIVE.get();
        return context!=null && context.previous!=null && context.saved!=null && context.saved.has("stamps");
    }

    static JsonObject gridRoutes() {
        var context=ACTIVE.get();
        return context==null || context.saved==null || context.fallback!=null || !Semantics.isV4() ?
                null:context.saved.getAsJsonObject("gridRoutes");
    }

    static LiteralLayout literals(Expansion expansion,dev.rsl.lang.Ast.Decl decl,String policy) {
        var context=ACTIVE.get();
        if(context==null || !context.literalParent || context.fallback!=null)return null;
        var current=expansion.metadata;
        prepare(obj("entry",expansion.definitions.name(decl),"catalog",IrState.profile(expansion.profile),
                "profileId",expansion.profile.id(),"metadata",current));
        if(context.fallback!=null)return null;
        context.literals=LiteralLayout.prepare(context.previous,context.saved,decl,policy);
        if(context.literals==null)context.fallback="literal write scope changed";
        return context.literals;
    }

    static void prepare(JsonObject logic) {
        var context=ACTIVE.get();
        if(context==null || context.previous==null)return;
        var prior=context.previous.metadata();
        if(prior.has("entry") && !prior.get("entry").equals(logic.get("entry")))
            throw new IllegalArgumentException("CANDIDATE_MISMATCH "+prior.get("entry")+" / "+logic.get("entry"));
        if(context.fallback!=null)return;
        var saved=context.saved;
        if(!saved.get("entry").equals(logic.get("entry")))
            throw new IllegalArgumentException("CANDIDATE_MISMATCH layout entry "+saved.get("entry"));
        if(!saved.get("catalog").equals(logic.get("catalog")) || !saved.get("profileId").equals(logic.get("profileId")))
            context.fallback="target profile changed";
        else for(var field:List.of("semanticRevision","compiler","compilerBuild","lock")) {
            if(!Objects.equals(prior.get(field),logic.getAsJsonObject("metadata").get(field))) {
                context.fallback="dependency changed: "+field;
                break;
            }
        }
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
        Key section() { return new Key(part,BlueprintIO.sectionOf(at)); }
        String label() { return part+"/"+at.key(); }
        boolean crosses(Pos step) {
            return (at.x()>>4)!=((at.x()+step.x())>>4) || (at.y()>>4)!=((at.y()+step.y())>>4)
                    || (at.z()>>4)!=((at.z()+step.z())>>4);
        }
        boolean boundary() {
            return edge(at.x()) || edge(at.y()) || edge(at.z());
        }
        private static boolean edge(int x) { return (x&15)==0 || (x&15)==15; }
    }
    record Reuse(Map<Key,Cell> cells,JsonObject report) {
        int count() { return cells.size(); }
        Cell cell(String part,Pos p) { return cells.isEmpty()?null:cells.get(new Key(part,p)); }
    }
    static Reuse plan(JsonObject layout,PhysicalSlices.Layout packed,WorkBudget work) {
        var context=ACTIVE.get();
        if(context==null || context.previous==null)return new Reuse(Map.of(),null);
        if(context.literalParent) {
            var report=obj("parentCandidateId",context.previous.candidateId(),"scope","whole-machine",
                    "checks","current writes, assembled geometry, obligations and target profile",
                    "reusedCells",0,"rebuiltCells",packed.refs().length);
            if(context.fallback!=null)report.addProperty("fallback",context.fallback);
            if(context.literals!=null)report.add("literalExpansion",context.literals.report());
            return new Reuse(Map.of(),report);
        }
        var result=context.evaluate(layout,packed,work);
        if(layout.has("reusedGrids"))result.report().add("grids",layout.get("reusedGrids"));
        return result;
    }

    private Reuse evaluate(JsonObject layout,PhysicalSlices.Layout packed,WorkBudget work) {
        var report=obj("parentCandidateId",previous.candidateId(),"scope","whole-machine",
                "checks","fresh logic, assembled geometry, all current receivers, obligations and profile");
        String reason=fallback;
        var info=layout.getAsJsonObject("metadata").getAsJsonObject("layout");
        if(info!=null && info.has("incrementalRoutes") && fallback==null) {
            var routes=info.getAsJsonObject("incrementalRoutes");
            report.add("routes",routes);
            if(routes.has("fallback") && !routes.get("fallback").isJsonNull())reason=routes.get("fallback").getAsString();
        }
        if(reason==null && !saved.get("entry").equals(layout.get("entry")))reason="different root entry";
        if(reason==null && (!saved.get("catalog").equals(layout.get("catalog"))
                || !previous.profileId().equals(layout.get("profileId").getAsString())))reason="target profile changed";
        if(reason!=null) {
            report.addProperty("fallback",reason);
            report.addProperty("reusedCells",0);
            report.addProperty("rebuiltCells",packed.refs().length);
            return new Reuse(Map.of(),report);
        }
        var edits=new LinkedHashMap<String,String>();
        var old=HashMap.<Key,Cell>newHashMap(previous.cells().size());
        var sections=new HashSet<Key>();
        for(var cell:previous.cells()) {
            var key=new Key(cell.part(),cell.pos());
            old.put(key,cell);
            sections.add(key.section());
        }
        var reusable=new HashMap<Key,Cell>();
        var dirty=new HashMap<Key,String>();
        var changedBoundary=new ArrayList<Key>();
        int count=0;
        for(int i=0;i<packed.refs().length;i++) {
            var t=packed.templates()[packed.refs()[i]];
            var key=new Key(t.part(),packed.positions()[i]);
            var section=key.section();
            if(count++%256==0)work.checkpoint("compare section "+section.label());
            sections.add(section);
            var before=old.remove(key);
            boolean different=before==null || !t.block().equals(before.block()) || !t.state().equals(before.state())
                    || !Objects.equals(t.owner(),before.owner());
            if(different || !t.sources().equals(before.sources())) {
                if(!dirty.containsKey(section))dirty.put(section,"cell or provenance changed at "+key.at().key());
                if(key.boundary())changedBoundary.add(key);
                if(different && (!edits.containsKey(t.owner()) || before!=null && !edits.containsKey(before.owner()))) {
                    var where=key.label();
                    edits.putIfAbsent(t.owner(),where);
                    if(before!=null)edits.putIfAbsent(before.owner(),where);
                }
            } else reusable.put(key,before);
        }
        for(var key:old.keySet()) {
            if(key.boundary())changedBoundary.add(key);
            var section=key.section();
            if(!dirty.containsKey(section))dirty.put(section,"removed cell at "+key.at().key());
            String owner=old.get(key).owner();
            if(!edits.containsKey(owner))edits.put(owner,key.label());
        }
        var graph=IrDiff.compare(saved,layout,saved.has("stamps")?null:edits);
        report.add("invalidated",graph.get("invalidated"));
        report.add("causes",graph.get("causes"));
        var invalid=new HashSet<String>();
        for(var entry:graph.getAsJsonArray("invalidated")) {
            String name=entry.getAsString();
            if(name.startsWith("physical:"))invalid.add(name.substring("physical:".length()));
        }
        for(var item:reusable.entrySet()) {
            String owner=item.getValue().owner();
            if(!invalid.contains(owner.isEmpty()?"$root":owner))continue;
            var section=item.getKey().section();
            if(!dirty.containsKey(section))dirty.put(section,"affected implementation "+owner);
        }
        // The entire section containing an edit is already invalid. Only a
        // one-step contact across a section face or edge can add another one.
        for(var key:changedBoundary) {
            for(var step:NEIGHBORS) {
                if(!key.crosses(step))continue;
                var neighbor=new Key(key.part(),key.at().add(step));
                if(!reusable.containsKey(neighbor))continue;
                var section=neighbor.section();
                if(!dirty.containsKey(section))dirty.put(section,"adjacent to "+key.at().key());
            }
        }
        work.spend(WorkBudget.Kind.RECOMPUTE,sections.size(),"invalidate changed sections and downstream dependencies");
        reusable.keySet().removeIf(k->dirty.containsKey(k.section()));
        sections.removeAll(dirty.keySet());
        var rebuilt=new TreeMap<String,String>();
        dirty.forEach((k,v)->rebuilt.put(k.label(),v));
        report.add("reusedSections",Json.GSON.toJsonTree(sections.stream().map(Key::label).sorted().toList()));
        report.add("rebuiltSections",Json.GSON.toJsonTree(rebuilt));
        report.addProperty("reuseBasis","same profile, part, positions, block states, owner and field origins outside invalidated sections");
        report.addProperty("reusedCells",reusable.size());
        report.addProperty("rebuiltCells",count-reusable.size());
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
