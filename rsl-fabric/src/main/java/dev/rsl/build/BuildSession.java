package dev.rsl.build;

import com.google.gson.*;
import com.google.gson.reflect.TypeToken;
import dev.rsl.build.BuildPlan.*;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.TargetProfile;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.GameType;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.build.BuildLedger.write;

final class BuildSession {
    static final class Pause extends RuntimeException {
        final String code;
        Pause(String code, String detail) { super(detail); this.code = code; }
    }
    static void require(boolean condition, String code, String detail) {
        if (!condition) throw new Pause(code, detail);
    }

    record Grant(UUID user, String right, String part) {}
    record Source(String dimension, Pos pos) {}
    record Overview(List<Blueprint.Part> parts, JsonObject anchors, JsonElement dependencies, JsonElement tests,
                    JsonElement connections,JsonElement instancePlacements,BuildPlan.Registry registry) {}
    static final class Plan {
        String placementId = UUID.randomUUID().toString();
        String deploymentId, parentDeploymentId, worldId;
        int planRevision = 1;
        UUID owner;
        String mode;
        BuildPlan design;
        Overview overview;
        List<DeploymentLinks.Link> portalLinks = List.of();
        Source supply;
        boolean archived;
        Set<Grant> grants = new LinkedHashSet<>();
        Map<Integer,UUID> claims = new HashMap<>();
        Map<Integer,JsonObject> reserved = new LinkedHashMap<>();
        Map<Integer,UUID> bindings = new HashMap<>();
        Map<Integer,JsonObject> preservedSlots = new HashMap<>();
        Map<Integer,JsonObject> initial = new HashMap<>();
        Set<String> priorFluid=new LinkedHashSet<>();
        Set<Integer> clear = new HashSet<>();
        Map<String,Materials.Recipe> recipes = new LinkedHashMap<>();
    }

    final ServerPlayer player;
    final Plan plan;
    final BuildLedger ledger;
    final Path directory;
    final TargetProfile profile;
    final WorldSite site;
    final BuildOccupancy occupancy;
    final DeploymentLinks links;
    final BuildDelivery deliveryChecks;
    final UUID actor;
    private JsonObject comparison;

    BuildSession(ServerPlayer player, Path directory, TargetProfile profile, Plan plan) throws IOException {
        this.player = player;
        this.actor = player.getUUID();
        this.plan = plan;
        this.directory = directory;
        this.profile = profile;
        ledger = new BuildLedger(directory.resolve("ledger"),plan.placementId,plan.design.candidateId());
        site = new WorldSite(this);
        occupancy = new BuildOccupancy(this);
        links = new DeploymentLinks(this);
        deliveryChecks = new BuildDelivery(this);
    }

    static JsonObject run(ServerPlayer player, Path root, Path library, TargetProfile profile, String[] args,
                          String candidate,JsonObject overrides) throws IOException {
        if (args[0].equals("plan") || args[0].equals("preview")) {
            Path input = local(library, args[1], ".rsbp");
            var bp = BlueprintIO.read(input);
            for (var arg:args) if (arg.startsWith("candidate="))
                require(bp.candidateId().equals(arg.substring("candidate=".length())),"CANDIDATE_MISMATCH",
                        "The server's blueprint file differs from the locked preview");
            require(candidate == null || candidate.equals(bp.candidateId()),"CANDIDATE_MISMATCH",
                    "The requested candidate does not match the server's copy of " + input.getFileName());
            var mounts = placements(bp,args,overrides);
            boolean persist=args[0].equals("plan");
            try {
                var fresh = create(player, root, input, bp, profile, mounts, args[5], library, persist, null);
                return fresh.summary(persist ? "PLANNED" : "PREVIEW");
            } catch (BuildPlan.Incompatible mismatch) {
                if (persist || !"MISSING_DEPENDENCIES".equals(mismatch.comparison.get("status").getAsString()))
                    throw mismatch;
                return outline(bp,input,mounts,mismatch.comparison);
            }
        }
        String id = UUID.fromString(args[1]).toString();
        Path directory = root.resolve(id);
        require(Files.isRegularFile(directory.resolve("plan.json"),LinkOption.NOFOLLOW_LINKS),"FORBIDDEN","No grant for this operation");
        Plan plan = Json.read(directory.resolve("plan.json"), Plan.class);
        var right=switch(args[0]) {
            case "status","next","diff","inspect","links","materials","changes" -> "view";
            case "apply","resume","claim","release","settle" -> "build";
            case "undo" -> "undo";
            default -> "owner";
        };
        require(plan.owner.equals(player.getUUID()) || plan.grants.stream()
                        .anyMatch(g -> g.user().equals(player.getUUID()) && (g.right().equals(right)
                                || args[0].equals("settle") && g.right().equals("undo"))),
                "FORBIDDEN","No grant for this operation");
        require(candidate == null || candidate.equals(plan.design.candidateId()),"CANDIDATE_MISMATCH",
                "This placement belongs to another candidate");
        require(id.equals(plan.placementId) && (plan.deploymentId==null || id.equals(plan.deploymentId)), "STALE_PLACEMENT", id);
        var session = new BuildSession(player,directory,profile,plan);
        try {
            var original=directory.resolve("candidate.rsbp");
            var bp=BlueprintIO.read(original);
            require(bp.candidateId().equals(plan.design.candidateId()) && bp.profileId().equals(plan.design.compiledProfile())
                    && (plan.design.designId()==null || bp.designId().equals(plan.design.designId())),
                    "CANDIDATE_MISMATCH","Archived deployment and blueprint do not match");
            var compiled=compiledProfile(root,original,bp,profile);
            session.comparison=ProfileComparison.deployment(bp,profile,compiled);
            return session.command(args);
        } catch (Pause pause) {
            if (pause.code.equals("FORBIDDEN")) return Json.obj("status","FORBIDDEN","error","No grant for this operation");
            var result = session.base(pause.code);
            result.addProperty("error",pause.getMessage());
            return result;
        }
    }

    private static TargetProfile compiledProfile(Path root,Path input,Blueprint bp,TargetProfile active) throws IOException {
        var stamp=bp.metadata().getAsJsonObject("targetRules");
        if (active.id().equals(bp.profileId()) || stamp!=null && stamp.has("rules")
                && stamp.getAsJsonObject("rules").has("packs priority")) return null;
        var adjacent=input.resolveSibling(input.getFileName()+".files").resolve("profile.json");
        var folder=root.resolve("profiles");
        var archived=folder.resolve(bp.profileId()+".json").normalize();
        for (var file:List.of(adjacent,archived)) {
            if (file.equals(archived) && !folder.normalize().equals(file.getParent())) continue;
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) continue;
            var original=TargetProfile.read(file);
            if (original.id().equals(bp.profileId())) return original;
        }
        return null;
    }

    static Path local(Path library, String name, String suffix) throws IOException {
        require(name.matches("[a-zA-Z0-9_.-]+"), "INVALID_FILE", name);
        Path file = library.resolve(name.endsWith(suffix) ? name : name + suffix);
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "NOT_FOUND", name);
        return file;
    }
    static Pos pos(String[] args, int offset) {
        return new Pos(Integer.parseInt(args[offset]), Integer.parseInt(args[offset+1]), Integer.parseInt(args[offset+2]));
    }
    static String optional(String[] args, int index) {
        return args.length > index && !args[index].equals("-") ? args[index] : null;
    }
    private static JsonObject anchors(Blueprint bp) {
        var map = bp.metadata().getAsJsonObject("anchors");
        if (map != null && map.has("") && map.getAsJsonObject("").has("named"))
            return map.getAsJsonObject("").getAsJsonObject("named");
        return new JsonObject();
    }
    private static Mount mount(Blueprint bp, Blueprint.Part part, String[] args, int point, int options) {
        Pos anchor = args.length >= options + 6 ? pos(args, options + 3) : part.anchor();
        if (args.length == options+4 && args[options+3].startsWith("@")) {
            String name = args[options+3].substring(1);
            var available = BuildPlan.anchors(bp,part.id());
            require(available.has(name),"UNKNOWN_ANCHOR","Unknown anchor " + part.id()+"."+name);
            anchor = Json.GSON.fromJson(available.get(name),Pos.class);
        }
        return new Mount(part.dimension(), anchor, pos(args,point), optional(args,options),
                optional(args,options+1),optional(args,options+2));
    }

    private static Map<String,Mount> placements(Blueprint bp,String[] args,JsonObject overrides) {
        var result=new LinkedHashMap<String,Mount>();
        int global=args.length;
        for (int i=6;i<args.length;i++) if (args[i].contains("=")) {
            global=Math.min(global,i);
            var pair=args[i].split("=",2);
            if (pair[0].equals("candidate")) continue;
            var part=bp.part(pair[0]);
            var values=new ArrayList<String>();
            for (var arg:pair[1].split("/")) values.addAll(Arrays.asList(arg.split(",")));
            require(!result.containsKey(pair[0]),"ARGUMENTS","Duplicate placement "+pair[0]);
            result.put(pair[0],mount(bp,part,values.toArray(String[]::new),0,3));
        }
        String[] defaults=Arrays.copyOf(args,global);
        if (overrides!=null) for (var e:overrides.entrySet()) {
            var part=bp.part(e.getKey());
            var o=e.getValue().getAsJsonObject();
            require(!o.has("dimension") || o.get("dimension").getAsString().equals(part.dimension()),
                    "WRONG_DIMENSION",e.getKey());
            var t=o.getAsJsonObject("target");
            require(t!=null && t.has("x") && t.has("y") && t.has("z"),"ARGUMENTS","Missing target for "+part.id());
            var values=new ArrayList<>(List.of(t.get("x").getAsString(),t.get("y").getAsString(),t.get("z").getAsString()));
            for (var k:List.of("up","forward","mirror"))
                values.add(o.has(k)&&!o.get(k).isJsonNull()?o.get(k).getAsString():"-");
            if (o.has("anchor")) {
                var a=o.get("anchor");
                if (a.isJsonObject()) for (String key:List.of("x","y","z")) values.add(a.getAsJsonObject().get(key).getAsString());
                else values.add("@"+a.getAsString());
            }
            result.put(part.id(),mount(bp,part,values.toArray(String[]::new),0,3));
        }
        for (var p:bp.parts()) if (!result.containsKey(p.id())) {
            require(!"-".equals(defaults[2]),"ARGUMENTS","Missing target for "+p.id());
            result.put(p.id(),mount(bp,p,defaults,2,6));
        }
        return result;
    }

    private static Overview overview(Blueprint bp,Path input) throws IOException {
        var meta=bp.metadata();
        var dependencies=meta.get("dependencies");
        if (dependencies==null && meta.has("lock")) dependencies=meta.getAsJsonObject("lock").get("packages");
        var tests=meta.get("tests");
        var sidecar=input.resolveSibling(input.getFileName()+".files").resolve("compile.json");
        if (tests==null && Files.isRegularFile(sidecar,LinkOption.NOFOLLOW_LINKS)) {
            var compile=Json.read(sidecar);
            if (compile.has("candidateId") && compile.get("candidateId").getAsString().equals(bp.candidateId()))
                tests=compile.get("tests");
        }
        return new Overview(bp.parts(),anchors(bp),dependencies,tests,meta.get("connections"),
                meta.get("instancePlacements"),BuildPlan.registry(bp));
    }

    private static JsonObject outline(Blueprint bp,Path input,Map<String,Mount> mounts,JsonObject comparison) throws IOException {
        var preview=Json.obj("status","OUTLINE","candidateId",bp.candidateId(),"designId",bp.designId(),
                "mounts",mounts,"overview",overview(bp,input),
                "deploymentCompatibility",comparison,"canBuild",false,"missing",comparison.get("missing"));
        var outlines=new JsonArray();
        for (var c:bp.cells()) outlines.add(Json.obj("part",c.part(),"world",mounts.get(c.part()).transform().at(c.pos()),
                "block",c.block(),"difference","UNKNOWN"));
        preview.add("outline",outlines);
        return preview;
    }

    private static BuildSession create(ServerPlayer player, Path root, Path original, Blueprint bp, TargetProfile profile,
                                       Map<String,Mount> mounts, String mode, Path library, boolean persist, String parent) throws IOException {
        require(Set.of("creative","survival","assist").contains(mode),"INVALID_MODE",mode);
        Plan plan = new Plan();
        plan.mode = mode;
        plan.owner = player.getUUID();
        var compiled=compiledProfile(root,original,bp,profile);
        plan.design = BuildPlan.create(bp,profile,mounts,compiled);
        plan.portalLinks=DeploymentLinks.resolve(bp,plan.design);
        if (persist) {
            plan.deploymentId=plan.placementId;
            plan.parentDeploymentId=parent;
            var world=root.resolve("world.json");
            if (!Files.exists(world)) write(world,Json.obj("worldId",Json.id("world")));
            plan.worldId=Json.read(world).get("worldId").getAsString();
        }
        plan.overview = overview(bp,original);
        if (library != null && Files.exists(library.resolve("recipes.json"))) {
            plan.recipes = Json.GSON.fromJson(Json.read(local(library,"recipes",".json")),
                    new TypeToken<Map<String,Materials.Recipe>>() {});
        }
        Path dir = root.resolve(plan.placementId);
        var session = new BuildSession(player,dir,profile,plan);
        session.comparison=ProfileComparison.deployment(bp,profile,compiled);
        for (Step s : plan.design.steps()) {
            if (s.kind() == Kind.ENTITY || s.kind() == Kind.REMOVE_TEMP) continue;
            var snapshot = session.site.inspect(s);
            if (s.fluid()) plan.priorFluid.addAll(session.site.at(s.dimension()).neighborFluid(s));
            if (!snapshot.has("unknown")) plan.initial.put(s.index(),snapshot);
            if (snapshot.has("kept")) plan.preservedSlots.put(s.index(),snapshot.getAsJsonObject("kept").deepCopy());
        }
        if (persist) {
            Files.createDirectory(dir);
            Files.copy(original,dir.resolve("candidate.rsbp"));
            if (!bp.equals(BlueprintIO.read(dir.resolve("candidate.rsbp"))))
                throw new IOException("Selected blueprint changed during planning");
            var reference=compiled!=null ? compiled : bp.profileId().equals(profile.id()) ? profile : null;
            if (reference!=null) {
                var archive=Files.createDirectories(root.resolve("profiles")).resolve(reference.id()+".json");
                if (!Files.exists(archive)) reference.write(archive);
            }
            session.save();
        }
        return session;
    }

    void save() throws IOException { write(directory.resolve("plan.json"),plan); }
    boolean allowed(String right, String part) {
        return actor.equals(plan.owner) || plan.grants.contains(new Grant(actor,right,"*"))
                || plan.grants.contains(new Grant(actor,right,part));
    }
    boolean any(String right) {
        return actor.equals(plan.owner) || plan.grants.stream().anyMatch(g -> g.user.equals(actor) && g.right.equals(right));
    }
    void permission(String right, Step s) {
        GameBridge.checkActive(player,plan);
        require(allowed(right,s.part()),"FORBIDDEN","Missing " + right + " for part " + s.part());
        require(!plan.archived, "STALE_PLACEMENT", plan.placementId);
        require(comparison.get("compatible").getAsBoolean(),comparison.get("status").getAsString(),
                "Recompile and recheck this candidate before placement");
        require(player.isAlive() && player.mayBuild(), "FORBIDDEN", "Player cannot build");
        if (creative()) {
            require(player.gameMode() == GameType.CREATIVE &&
                    (player.level().getServer().isSingleplayer() || player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)),
                    "FORBIDDEN","Creative construction requires a creative operator or single-player world");
        } else require(player.gameMode() == GameType.SURVIVAL,"FORBIDDEN","Survival mode required");
        site.requireAccess(s);
    }
    boolean creative() { return plan.mode.equals("creative"); }

    private UUID user(String name) {
        var target = player.level().getServer().getPlayerList().getPlayerByName(name);
        return target == null ? UUID.fromString(name) : target.getUUID();
    }
    Step step(int i) { return plan.design.steps().get(i - 1); }
    void release(Step s) {
        plan.claims.remove(s.index());
        if (s.partner()!=null) plan.claims.remove(partner(s).index());
        plan.reserved.remove(BuildOccupancy.group(s));
    }
    Step partner(Step step) {
        return plan.design.steps().stream().filter(m -> m.part().equals(step.part()) &&
                m.pos().equals(step.partner()) && m.physical()).findFirst().orElseThrow();
    }

    private JsonObject command(String[] a) throws IOException {
        String op = a[0];
        if (op.equals("links")) {
            require(!plan.portalLinks.isEmpty() && plan.portalLinks.stream().allMatch(l->allowed("view",l.from().part())
                    && allowed("view",l.to().part())),"FORBIDDEN","View permission needed at both ends of every link");
            return links.report();
        }
        if (op.equals("materials") || op.equals("changes"))
            return page(op,a.length>2?Integer.parseInt(a[2]):1);
        if (op.equals("status") || op.equals("next") || op.equals("inspect") || op.equals("diff")) {
            require(any("view"),"FORBIDDEN","Missing view permission");
            if (op.equals("diff")) return diff(a.length > 2 ? Integer.parseInt(a[2]) : 1);
            if (op.equals("inspect")) {
                Step s = step(Integer.parseInt(a[2]));
                require(allowed("view",s.part()),"FORBIDDEN","Part is not shared");
                var actual = site.inspect(s);
                actual.remove("config");
                var result=base("DETAIL");
                result.add("step",Json.GSON.toJsonTree(s));
                result.add("actual",site.physicalState(s,actual));
                result.addProperty("difference",site.difference(s,actual));
                return result;
            }
            return summary("READY");
        }
        require(Integer.parseInt(a[2]) == plan.planRevision, "STALE_REVISION", "Use revision " + plan.planRevision);
        require(!plan.archived, "STALE_PLACEMENT", plan.placementId);
        require(plan.worldId==null || plan.worldId.equals(Json.read(directory.getParent().resolve("world.json")).get("worldId").getAsString()),
                "WRONG_WORLD","The deployment belongs to a different world");
        boolean changesInstallation=Set.of("apply","resume","undo","claim").contains(op)
                || op.equals("settle") && !a[4].equals("confirm");
        if (changesInstallation && !comparison.get("compatible").getAsBoolean()) {
            var result=base(comparison.get("status").getAsString());
            result.add("deploymentCompatibility",comparison);
            result.addProperty("error","Recompile and recheck this candidate before placement");
            return result;
        }
        if (op.equals("settle"))
            return new Construction(this).settle(Long.parseLong(a[3]),a[4]);
        if (Set.of("apply","resume","undo").contains(op)) {
            int count = a.length > 3 ? Integer.parseInt(a[3]) : 1;
            require(count > 0,"ARGUMENTS","Count must be positive");
            return new Construction(this).apply(count,op.equals("undo"));
        }
        if (op.equals("claim") || op.equals("release")) {
            Step s = step(BuildOccupancy.group(step(Integer.parseInt(a[3]))));
            require(allowed("build",s.part()),"FORBIDDEN","No build grant for this part");
            require(ledger.pending()==null,"RECONCILE","Settle the pending action before reallocating");
            var claim = plan.claims.get(s.index());
            require(claim == null || claim.equals(actor) || (actor.equals(plan.owner) && op.equals("release")),
                    "ALREADY_CLAIMED","Step " + s.index() + " belongs to " + claim);
            if (op.equals("claim")) {
                permission("build",s);
                if (s.partner()!=null) permission("build",partner(s));
                occupancy.check(s);
                var current=site.inspect(s);
                require(!site.difference(s,current).equals("MATCH"),"ALREADY_COMPLETE","No work remaining for step "+s.index());
                int required=site.needed(s,current);
                if (!creative() && required>0 && s.kind()!=Kind.ENTITY)
                    plan.reserved.put(s.index(),Stock.find(site,s,required).snapshot(0));
                plan.claims.put(s.index(),actor);
                if (s.partner()!=null) plan.claims.put(partner(s).index(),actor);
            } else release(s);
            save();
            var result=base(op.equals("claim") ? "CLAIMED" : "RELEASED");
            result.addProperty("group",s.index());
            if (plan.reserved.containsKey(s.index())) result.add("reserved",plan.reserved.get(s.index()));
            return result;
        }
        require(plan.owner.equals(actor),"FORBIDDEN","Only the placement owner may edit the plan");
        if (op.equals("verify")) return deliveryChecks.sample(a);
        if (op.equals("watch")) return links.begin();
        if (op.equals("grant") || op.equals("revoke")) {
            require(Set.of("view","build","stock","undo").contains(a[4]),"ARGUMENTS","Unknown right");
            require(a[5].equals("*") || plan.design.mounts().containsKey(a[5]),"ARGUMENTS","Unknown part");
            var grant = new Grant(user(a[3]),a[4],a[5]);
            if (op.equals("grant")) plan.grants.add(grant);
            else {
                plan.grants.remove(grant);
                if (Set.of("stock","build").contains(grant.right())) for (var id:List.copyOf(plan.claims.keySet())) {
                    var task=step(id);
                    if (grant.user().equals(plan.claims.get(id)) && (grant.part().equals("*") || task.part().equals(grant.part()))
                        && (ledger.pending()==null || BuildOccupancy.group(task)!=ledger.pending().intent().step())) release(task);
                }
                GameBridge.revoke(player.level().getServer(),plan.placementId,grant.user());
            }
            save();
            return base(op.equals("grant") ? "GRANTED" : "REVOKED");
        }
        require(ledger.pending() == null,"RECONCILE","Settle the current operation before changing the plan");
        switch (op) {
            case "move" -> {
                var bp = BlueprintIO.read(directory.resolve("candidate.rsbp"));
                var mounts = new HashMap<>(plan.design.mounts());
                mounts.put(a[3],mount(bp,bp.part(a[3]),a,4,7));
                var moved = create(player,directory.getParent(),directory.resolve("candidate.rsbp"),bp,profile,mounts,plan.mode,null,true,plan.placementId);
                moved.plan.recipes = plan.recipes;
                moved.plan.overview = plan.overview;
                moved.save();
                plan.archived = true;
                save();
                return moved.summary("PLANNED");
            }
            case "supply" -> {
                if (a[3].equals("none")) plan.supply = null;
                else {
                    var source = new Source(player.level().dimension().identifier().toString(),pos(a,3));
                    site.supply(source);
                    require(plan.design.steps().stream().noneMatch(s -> s.dimension().equals(source.dimension()) &&
                            s.pos().equals(source.pos())),"CONFLICT","Stock source overlaps the machine");
                    plan.supply = source;
                }
            }
            case "clear" -> {
                Step s = step(Integer.parseInt(a[3]));
                require(s.kind() == Kind.CLEAR || s.physical(),"CONFLICT","Not a clearable cell");
                site.requireAccess(s);
                var observed = site.inspect(s);
                require(!observed.has("blockEntity"),"MIGRATE","Move the container and its contents first");
                plan.initial.put(s.index(),observed);
                plan.clear.add(s.index());
            }
            case "bind" -> {
                Step s = step(Integer.parseInt(a[3]));
                UUID uuid = UUID.fromString(a[4]);
                require(s.kind() == Kind.ENTITY && !plan.bindings.containsValue(uuid) && !ledger.completed().containsKey(s.index())
                        && ledger.completed().values().stream().noneMatch(entry->entry.actual().has("uuid")
                                && uuid.toString().equals(entry.actual().get("uuid").getAsString())),"CONFLICT","Invalid entity binding");
                var entity=site.entity(s,uuid);
                require(entity != null,"NOT_FOUND","No matching entity in tolerance");
                require(site.describe(s,entity).get("matches").getAsBoolean(),"STATE","Entity attributes differ");
                plan.bindings.put(s.index(),uuid);
            }
            case "refresh" -> {
                for (var s : plan.design.steps()) if (!ledger.completed().containsKey(s.index())) {
                    var actual = site.inspect(s);
                    if (!actual.has("unknown")) plan.initial.put(s.index(),actual);
                }
                plan.clear.clear();
            }
            default -> throw new Pause("ARGUMENTS",BuildMod.HELP);
        }
        plan.planRevision++;
        plan.grants.clear();
        plan.claims.clear();
        plan.reserved.clear();
        save();
        return base("REVISED");
    }

    JsonObject base(String status) {
        return Json.obj("status",status,"placementId",plan.placementId,"planRevision",plan.planRevision,
                "deploymentId",plan.deploymentId,"parentDeploymentId",plan.parentDeploymentId,
                "worldId",plan.worldId,"designId",plan.design.designId(),"candidateId",plan.design.candidateId(),"mode",plan.mode);
    }

    private JsonObject page(String operation,int page) {
        require(any("view"),"FORBIDDEN","Missing view permission");
        var report=summary("READY");
        var result=base(operation.toUpperCase(Locale.ROOT));
        var entries=new JsonArray();
        boolean materials=operation.equals("materials");
        for(var table:materials?List.of("materials","migrations"):List.of("changes","issues","initialLoad","entities")) {
            if (!report.has(table)) continue;
            for (var item:report.getAsJsonArray(table)) entries.add(Json.obj("section",table,"row",item));
        }
        if (materials && report.has("raw")) {
            var raw=report.getAsJsonObject("raw");
            for(var row:raw.getAsJsonArray("batches")) entries.add(Json.obj("section","recipe","row",row));
            for(var field:List.of("required","spare","returns"))
                for(var row:raw.getAsJsonObject(field).entrySet()) entries.add(Json.obj("section",field,
                        "row",Json.obj("id",row.getKey(),"count",row.getValue())));
        }
        int pages=Math.max(1,Math.ceilDiv(entries.size(),6));
        require(page>=1 && page<=pages,"ARGUMENTS","Page must be in 1.."+pages);
        result.addProperty("page",page);
        result.addProperty("pages",pages);
        result.addProperty("total",entries.size());
        result.add("entries",Json.GSON.toJsonTree(entries.asList().subList((page-1)*6,Math.min(page*6,entries.size()))));
        return result;
    }

    private JsonObject diff(int page) {
        var visible = plan.design.steps().stream().filter(s -> allowed("view",s.part()))
                .filter(s -> s.physical() || s.kind() == Kind.CLEAR || s.kind() == Kind.RESERVE).toList();
        int pages = Math.max(1,Math.ceilDiv(visible.size(),64));
        require(page >= 1 && page <= pages,"ARGUMENTS","Page must be in 1.." + pages);
        var result = base("DIFF");
        result.addProperty("page",page);
        result.addProperty("pages",pages);
        var mounts = new JsonObject();
        plan.design.mounts().forEach((part,m) -> {
            if (allowed("view",part)) mounts.add(part,Json.GSON.toJsonTree(m));
        });
        result.add("mounts",mounts);
        var cells = new JsonArray();
        for (var step : visible.subList((page-1)*64,Math.min(visible.size(),page*64))) {
            var actual = site.inspect(step);
            actual.remove("config");
            String status = switch (site.difference(step,actual)) {
                case "CONFIGURATION","STATE" -> "STATE_DIFFERENT";
                default -> site.difference(step,actual);
            };
            cells.add(Json.obj("step",step.index(),"part",step.part(),"world",step.pos(),"block",step.block(),
                    "state",step.state(),"actual",actual,"difference",status,"owner",step.owner(),"source",step.data().get("source"),
                    "local",step.data().get("local"),"support",step.support(),"travel",step.travel(),"group",BuildOccupancy.group(step)));
        }
        result.add("cells",cells);
        return result;
    }

    JsonObject summary(String status) {
        var report = base(status);
        var diff = new JsonArray();
        var demand = new Materials();
        var counts = new TreeMap<String,Integer>();
        var byPart = new LinkedHashMap<String,Map<String,Integer>>();
        var preview = new JsonArray();
        var contents = new JsonArray();
        var issues = new JsonArray();
        var entities = new JsonArray();
        var pending = ledger.pending();
        var migrations = new JsonArray();
        String here = player.level().dimension().identifier().toString();
        JsonObject otherDimension = null;
        var free = new ArrayDeque<Integer>();
        for (int i=0;i<36;i++) if (player.getInventory().getItem(i).isEmpty()) free.add(i);
        for (Step s : plan.design.steps()) {
            if (!allowed("view",s.part())) continue;
            JsonObject actual = site.inspect(s);
            String state = site.difference(s,actual);
            var section=byPart.computeIfAbsent(s.part(),k->new TreeMap<>());
            section.merge("total",1,Integer::sum);
            if (state.equals("MATCH")) section.merge("matched",1,Integer::sum);
            else section.merge(s.kind()==Kind.SLOT?"initialLoadRemaining":"structureRemaining",1,Integer::sum);
            if (s.kind()==Kind.SLOT || actual.has("kept"))
                contents.add(Json.obj("part",s.part(),"step",s.index(),"at",s.pos(),"expected",s.data(),
                        "actual",actual.has("kept")?actual.get("kept"):actual,"difference",state,"missing",site.needed(s,actual)));
            if (s.kind()==Kind.ENTITY) entities.add(Json.obj("part",s.part(),"step",s.index(),"expected",s.data(),
                    "actual",site.physicalState(s,actual),"difference",state));
            if (s.travel()!=null) {
                try { site.at(s.dimension()).requireTravel(s); }
                catch (Pause p) { issues.add(Json.obj("step",s.index(),"part",s.part(),"pos",s.travel(),"code",p.code,"detail",p.getMessage())); }
            }
            if (s.support()!=null && !site.supportPresentOrPlanned(s))
                issues.add(Json.obj("step",s.index(),"part",s.part(),"pos",s.support(),"code","NEEDS_SUPPORT"));
            if (actual.has("blockEntity")) site.migrations(s,actual,migrations,free);
            counts.merge(state,1,Integer::sum);
            if (state.equals("MATCH")) continue;
            var current=actual.deepCopy();
            current.remove("config");
            var edit=s.kind()==Kind.CLEAR || s.kind()==Kind.REMOVE_TEMP ? "REMOVE" :
                    s.kind()==Kind.RESERVE ? "KEEP_CLEAR" : s.kind()==Kind.SLOT ? "FILL" :
                    s.kind()==Kind.ENTITY ? "ENTITY" : state.equals("MISSING")?"ADD":"CHECK_OR_REPLACE";
            preview.add(Json.obj("step",s.index(),"group",BuildOccupancy.group(s),"part",s.part(),"world",s.pos(),
                    "operation",edit,"before",current,"after",Json.obj("id",s.block(),"state",s.state()),
                    "approval",plan.clear.contains(s.index()),"dependsOn",s.data().get("dependsOn")));
            var row = Json.obj("step",s.index(),"part",s.part(),"pos",s.pos(),"difference",state,"target",s.block());
            diff.add(row);
            if (!report.has("next") && !state.equals("DEFERRED")) {
                if (s.dimension().equals(here)) report.add("next",site.hint(s,state));
                else if (otherDimension == null) otherDimension = site.hint(s,state);
            }
            if (!ledger.completed().containsKey(s.index())) demand.require(s,site.needed(s,actual));
        }
        if (!report.has("next") && otherDimension != null) report.add("next",otherDimension);
        var materials = demand.allocate(site.inventory(false),site.inventory(true),part -> allowed("stock",part));
        report.add("materials",Json.GSON.toJsonTree(materials));
        if (!plan.recipes.isEmpty()) report.add("raw",Json.GSON.toJsonTree(Materials.expand(materials,plan.recipes,profile)));
        report.add("diff",diff);
        report.add("changes",preview);
        report.add("issues",issues);
        report.add("initialLoad",contents);
        report.add("entities",entities);
        report.addProperty("archive",plan.archived);
        boolean full=plan.design.mounts().keySet().stream().allMatch(p->allowed("view",p));
        boolean loaded=migrations.isEmpty() && byPart.values().stream().noneMatch(c->c.containsKey("initialLoadRemaining"));
        boolean built=issues.isEmpty() && byPart.values().stream().noneMatch(c->c.containsKey("structureRemaining"));
        var delivery=Json.obj("parts",byPart,"scope",full?"ALL":"SHARED_PARTS",
                "structure",built?"MATCH":"INCOMPLETE","initialLoad",loaded?"MATCH":"INCOMPLETE",
                "startup","NOT_RUN","function","NOT_RUN","observationGt",player.level().getGameTime(),
                "settled",pending==null,"history",plan.archived?"ORIGINAL_DEPLOYMENT":"CURRENT_DEPLOYMENT");
        report.add("delivery",delivery);
        if (full && !plan.portalLinks.isEmpty()) {
            var linkStatus=links.report();
            report.add("links",linkStatus);
            delivery.add("startup",linkStatus.get("pairing"));
            delivery.add("transfer",linkStatus.get("transfer"));
        }
        deliveryChecks.append(delivery);
        report.add("counts",Json.GSON.toJsonTree(counts));
        if (!migrations.isEmpty()) report.add("migrations",migrations);
        if (actor.equals(plan.owner)) {
            report.add("overview",Json.GSON.toJsonTree(plan.overview));
            report.add("claims",Json.GSON.toJsonTree(plan.claims));
            if (plan.design.steps().stream().anyMatch(Step::hazardous)) report.add("rehearsalStatus",Rehearsal.status(this));
            report.add("mounts",Json.GSON.toJsonTree(plan.design.mounts()));
            report.add("warnings",Json.GSON.toJsonTree(plan.design.warnings()));
            report.addProperty("profileId",profile.id());
            report.addProperty("deploymentProfileId",plan.design.profileId());
            report.addProperty("compiledProfile",plan.design.compiledProfile());
            report.add("deploymentCompatibility",comparison);
        } else {
            var shared = new JsonObject();
            plan.design.mounts().forEach((part,mount) -> {
                if (allowed("view",part)) shared.add(part,Json.GSON.toJsonTree(mount));
            });
            report.add("mounts",shared);
        }
        if (pending != null && allowed("view",step(pending.intent().step()).part())) {
            report.addProperty("pendingStep",pending.intent().step());
            report.addProperty("pendingSequence",pending.sequence());
            if (pending.intent().actor().equals(actor.toString()))
                report.add("reconciliation",new Construction(this).inspectPending());
        }
        return report;
    }
}
