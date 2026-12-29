import com.google.gson.JsonObject;
import dev.rsl.compiler.RslCompiler;
import dev.rsl.core.*;
import dev.rsl.lang.SyntaxError;
import dev.rsl.profile.TargetProfile;
import dev.rsl.project.Project;
import dev.rsl.space.*;
import dev.rsl.tools.Compile;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.core.Json.obj;

/** Build from the example project's locked profile. Probe sources are isolated in memory. */
public final class SpaceCases {
    private final Project project;
    private final TargetProfile profile;
    private final Path out;
    private final List<JsonObject> errors = new ArrayList<>();
    private final JsonObject report = obj("schema",1);

    private SpaceCases(Path out) throws IOException {
        this.out = out;
        project = Project.open(Path.of("examples/space"));
        profile = TargetProfile.read(project.profilePath());
    }

    private static void need(boolean valid,String detail) {
        if (!valid) throw new AssertionError(detail);
    }

    private Blueprint build(String body) {
        return new RslCompiler(Map.of("probe.rsl","module probe\n"+body),profile).compile("probe.Main").blueprint();
    }

    private void sixKinds() throws IOException {
        var twin=Project.open(Path.of("examples/twin"));
        var compiler=new RslCompiler(twin.sources(),profile,twin.lock());
        var definitions=new LinkedHashMap<String,List<String>>();
        for (String kind:List.of("structure","redstone","component","machine","environment","testbench")) {
            var names=compiler.entries(kind).stream().filter(s->s.startsWith("demo.twin.")).toList();
            need(!names.isEmpty(),"Twin "+kind);
            definitions.put(kind,names);
        }
        var machine=compiler.compile(twin.entry()).blueprint();
        var timing=compiler.scenario("demo.twin.Timing",machine);
        need(machine.cells().size()==16 && timing.target().equals(twin.entry()) && !timing.trials().isEmpty(),"TwinDelay");
        report.add("sixKinds",obj("definitions",definitions,"design",machine.designId(),"cells",machine.cells().size(),
                "spec",timing.specId(),"trials",timing.trials().size()));
    }

    private void batchConflict() throws IOException {
        String source="module demo.space\nmachine SpaceRig {\nself[1,0,0] = mc.stone\nself[0..=2,0,0] = mc.glass\n}";
        Path failed=out.resolve("failed");
        Path original=out.resolve("candidate.rsbp");
        var before=BlueprintIO.read(original);
        try { Compile.build(project,null,null,Map.of(),failed,Map.of("src/space.rsl",source),null,null); }
        catch (SyntaxError e) {
            String msg=e.getMessage();
            need(msg.contains("CONFLICT") && msg.contains("1,0,0") && msg.contains("src/space.rsl:3:") && e.span().line()==4,msg);
            need(!Files.exists(failed.resolve("candidate.rsbp")) && before.equals(BlueprintIO.read(original)),"batch rollback");
            errors.add(obj("name","batch","input",source,"message",msg,"line",e.span().line(),"column",e.span().column()));
            report.getAsJsonObject("3.08").add("batch",obj("priorCandidateIntact",true,"partialCandidate",false));
            return;
        }
        throw new AssertionError("Batch conflict accepted");
    }

    private void reject(String name, String body, int line, String... fragments) {
        try { build(body); }
        catch (SyntaxError e) {
            String msg = e.getMessage();
            need(e.span().file().equals("probe.rsl") && e.span().line()==line && e.span().column()>0,name+" "+msg);
            for (var fragment:fragments) need(msg.contains(fragment),name+" "+msg);
            errors.add(obj("name",name,"input","module probe\n"+body,"message",msg,
                    "line",e.span().line(),"column",e.span().column()));
            return;
        }
        throw new AssertionError("Expected rejection of "+name);
    }

    private static Blueprint.Cell at(Blueprint bp, int x,int y,int z,String block) {
        var c = bp.cell("main",new Pos(x,y,z)).orElseThrow();
        need(c.block().equals(block), c+" expected "+block);
        return c;
    }

    private void orientations() throws IOException {
        var rows = new ArrayList<JsonObject>();
        var transforms = new HashSet<Transform>();
        var anchor = new Pos(2,0,1);
        var target = new Pos(10,64,20);
        var tip = new Pos(3,0,1);
        String[] axes = {"+X","-X","+Y","-Y","+Z","-Z"};
        for (var up:axes) for (var forward:axes) {
            if (Pos.dir(up).dot(Pos.dir(forward))!=0) continue;
            for (String mirror:new String[]{null,"X","Y","Z"}) {
                String options="up "+up+" forward "+forward+(mirror==null?"":" mirror "+mirror);
                var t = Transform.placement(anchor,target,up,forward,mirror);
                var inv = t.inverse();
                need(t.at(anchor).equals(target) && inv.compose(t).equals(Transform.IDENTITY),options);
                transforms.add(t);
                var bp = build("""
                        component Tip {
                            anchor pin = Pos(2,0,1)
                            self[3,0,1] = block(mc.piston, facing = "east")
                            self[0,2,-1] = mc.stone
                            output pinOut: Signal<Bool> at self[3,0,1] face +X
                            entity cargo = spawn(mc.minecart, at = Point(-0.25, 0.5, 1.25), velocity = Vec(1,2,3))
                        }
                        machine Main {
                            place Tip() as probe at (10,64,20) anchor pin %s
                            expose probe.pinOut as pinOut
                        }
                        """.formatted(options));
                var pin = bp.port("pinOut");
                var head = bp.cell("main",pin.pos()).orElseThrow();
                need(pin.pos().equals(t.at(tip)) && inv.at(pin.pos()).equals(tip),options+" tip");
                need(bp.cell("main",t.at(new Pos(0,2,-1))).orElseThrow().block().equals("minecraft:stone"),options+" stone");
                need(pin.outside().equals(t.at(tip.add(1,0,0))) && inv.direction(pin.face()).equals("+X"),options+" face");
                need(head.block().equals("minecraft:piston") && Pos.dir(head.state().get("facing")).axis().equals(pin.face()),options+" piston");
                var cart = bp.entities().getFirst();
                var p=cart.getAsJsonObject("pos");
                var v=cart.getAsJsonObject("nbt").getAsJsonObject("velocity");
                need(Arrays.equals(inv.point(n(p,"x"),n(p,"y"),n(p,"z")),new double[]{-.25,.5,1.25}), options+" point");
                need(Arrays.equals(inv.velocity(n(v,"x"),n(v,"y"),n(v,"z")),new double[]{1,2,3}), options+" velocity");
                if(up.equals("+Y") && forward.equals("-X") && mirror==null)
                    need(pin.pos().equals(new Pos(10,64,21)) && pin.face().equals("+Z"),"design example 4.1");
                rows.add(obj("placement",options,"tip",pin.pos(),"face",pin.face(),"point",p,"velocity",v));
            }
        }
        long mirrored=transforms.stream().filter(Transform::mirrored).count();
        need(rows.size()==96 && transforms.size()==48 && mirrored==24,"signed orientations");
        Json.write(out.resolve("orientations.json"),rows);
        report.add("3.06",obj("compiled",rows.size(),"rotations",transforms.size()-mirrored,
                "mirrored",mirrored,"details","orientations.json"));
    }
    private static double n(JsonObject obj,String key) { return obj.get(key).getAsDouble(); }

    private void rig() throws IOException {
        var result=Compile.build(project,null,"TrialLoad",Map.of(),out,Map.of(),null,null);
        var bp=BlueprintIO.read(result.path());
        var compiler=new RslCompiler(project.sources(),profile,project.lock());
        var frame=compiler.compile("demo.space.Frame").blueprint();
        var sled=compiler.compile("demo.space.Sled").blueprint();
        need(frame.part("main").min().equals(new Pos(-8,0,-8)) && frame.part("main").max().equals(new Pos(7,3,7)),"frame extent");
        need(frame.cells().size()==265 && frame.cells().stream().filter(c->c.block().equals("minecraft:glass")).count()==16,"floor");
        need(frame.cell("main",new Pos(2,1,0)).isEmpty(),"Frame hole before mounting");
        need(bp.cells().size()==273,"rig cells");
        at(bp,2,1,0,"minecraft:gold_block");
        at(bp,0,1,0,Blueprint.AIR);
        at(bp,0,2,0,Blueprint.RESERVED);
        need(bp.cell("main",new Pos(3,1,0)).isEmpty(),"undefined");
        var lower=at(bp,20,0,-17,"minecraft:oak_door");
        var upper=at(bp,20,1,-17,"minecraft:oak_door");
        need(lower.state().get("half").equals("lower") && upper.state().get("half").equals("upper") &&
                lower.state().get("hinge").equals("right") && upper.state().get("facing").equals("east"),"mirrored door");
        var torch=at(bp,20,0,-19,"minecraft:wall_torch");
        var support=at(bp,20,0,-18,"minecraft:stone");
        need(torch.state().get("facing").equals("north") &&
                torch.pos().add(profile.supportOffset(torch.block(),torch.state()).orElseThrow()).equals(support.pos()),"torch back");
        var barrel=at(bp,20,0,-20,"minecraft:barrel");
        var piston=at(bp,20,0,-21,"minecraft:piston");
        need(barrel.state().get("facing").equals("north") && piston.state().get("facing").equals("north") &&
                piston.state().get("extended").equals("false") && piston.sources().get("facing").reason().equals("patch"),"patch");
        need(bp.entities().size()==1 && bp.blockEntities().size()==1,"separate tables");
        var entity=bp.entities().getFirst();
        var be=bp.blockEntities().getFirst();
        var slots=be.getAsJsonArray("inventory");
        need(be.get("pos").equals(Json.GSON.toJsonTree(barrel.pos())) && slots.size()==2,"barrel pos");
        need(slots.get(0).equals(obj("slot",0,"id","minecraft:slime_ball","count",8,"components",obj("minecraft:max_stack_size",16)))
             && slots.get(1).equals(obj("slot",26,"id","minecraft:snowball","count",16,"components",obj())),"barrel initial load");
        need(entity.get("pos").equals(obj("x",-15.75,"y",4,"z",5.5)) &&
                entity.getAsJsonObject("nbt").get("velocity").equals(obj("x",-1,"y",0,"z",0)),"nested transforms");
        var actions=result.scenario().trials().getFirst().actions();
        var trial=actions.getFirst();
        need(actions.size()==2 && trial.kind().equals("inject") && trial.data().get("id").getAsString().equals("minecraft:emerald")
                && trial.data().get("count").getAsInt()==4 && trial.data().get("pos").equals(be.get("pos"))
                && !Json.GSON.toJson(bp).contains("emerald"),"stack fixture isolation");
        need(actions.getLast().data().get("id").getAsString().equals("minecraft:minecart")
                && actions.getLast().data().get("point").equals(obj("x",-6.5,"y",1.0,"z",4.5))
                && entity.get("id").getAsString().equals("minecraft:hopper_minecart"),"spawn fixture isolation");
        need(sled.cells().isEmpty() && sled.entities().size()==1 &&
                sled.part("main").min().equals(new Pos(-1,1,0)) && sled.part("main").max().equals(new Pos(0,1,0)),"pure entity bounds");
        var part=bp.part("main");
        need(part.min().equals(new Pos(-17,-1,-21)) && part.max().equals(new Pos(20,4,7))
                && part.runMin().equals(new Pos(-17,-1,-22)) && part.runMax().equals(part.max()),"piston travel");
        var section=BlueprintIO.readSection(result.path(),"main",new Pos(1,0,-2));
        need(section.size()==6 && section.contains(barrel) && section.contains(piston),"negative section");
        need(BlueprintIO.readSection(result.path(),"main",new Pos(0,-1,-2)).isEmpty(),"empty section");
        report.addProperty("candidateId",bp.candidateId());
        report.addProperty("profileId",profile.id());
        report.add("3.07",obj("door",List.of(lower.state(),upper.state()),"torch",torch.pos(),"support",support.pos(),
                "piston",piston.state(),"barrel",barrel.state()));
        report.add("3.09",obj("initial",be,"entity",entity,"entityOnlyBounds",sled.part("main"),
                "negativeSectionCells",section.size(),"fixtureOnly",actions));
        report.add("3.10",obj("frame",frame.part("main"),"frameDefined",frame.cells().size(),
                "usedHole",new Pos(2,1,0),"rig",part));
    }

    private void regionAndErrors() {
        var sets=build("""
                machine Main {
                    let a = box((0,0,0),(1,0,0))
                    let b = box((1,0,0),(2,0,0))
                    fill (a | b) - (a & b) with mc.stone
                    policy replace { self[2,0,0] = mc.glass }
                }
                """);
        need(sets.cells().size()==2 && sets.cell("main",new Pos(1,0,0)).isEmpty(),"set difference");
        at(sets,0,0,0,"minecraft:stone");
        at(sets,2,0,0,"minecraft:glass");
        var sharing=build("""
                structure Tile { self[0,0,0] = mc.stone }
                machine Main {
                    place Tile() as left at (-4,0,0)
                    policy sameOnly { place Tile() as right at (-4,0,0) }
                }
                """);
        need(sharing.cells().size()==1 && sharing.metadata().getAsJsonArray("shared").size()==1,"shared cell");
        String replace="""
                structure Tile { self[0,0,0] = mc.stone }
                machine Main {
                    place Tile() as first at (-4,0,0)
                    policy replace(first) { self[-4,0,0] = mc.glass }
                }
                """;
        var replaced=build(replace);
        at(replaced,-4,0,0,"minecraft:glass");
        reject("unspecifiedOwner",replace.replace("replace(first)","replace"),5,"CONFLICT","first");
        String tilt="""
                component Cart { entity wagon = spawn(mc.minecart, at = Point(0.5,0,0.5)) }
                machine Main {
                    place Cart() as inverted at (0,0,0) up -Y forward +Z in box((0,1,0),(0,1,0))
                }
                """;
        var tilted=build(tilt);
        need(tilted.part("main").min().equals(new Pos(0,1,0)) && tilted.part("main").max().equals(new Pos(0,1,0)),
                "rotated position precedes upright AABB");
        report.getAsJsonObject("3.09").add("invertedCartBounds",Json.GSON.toJsonTree(tilted.part("main")));
        reject("cartOverflow",tilt.replace("(0,1,0)","(0,0,0)"),4,"BOUNDS","inverted","1");
        reject("strokeOverflow","structure P { self[0,0,0] = block(mc.piston, facing = \"east\") }\nmachine Main {\nplace P() as arm at (0,0,0) in box((0,0,0),(0,0,0))\n}",4,"MOTION_BOUNDS","1,0,0");
        var parent=build("""
                structure Lamp { self[0,0,0] = block(mc.wall_torch, facing = "east") }
                machine Main {
                    place Lamp() as light at (1,0,0)
                    self[0,0,0] = mc.stone
                }
                """);
        need(parent.cells().size()==2,"parent support");
        var track=build("""
                structure Track {
                    self[0..=1,0,0] = mc.stone
                    self[0,1,0] = block(mc.rail, shape = "east_west")
                    self[1,1,0] = repeater(output = +X, delay = 1rt)
                }
                machine Main { place Track() as t at (0,0,0) up +Y forward -X }
                """);
        var rail=at(track,0,1,0,"minecraft:rail");
        var repeater=at(track,0,1,1,"minecraft:repeater");
        need(rail.state().get("shape").equals("north_south") && repeater.state().get("facing").equals("north"),"rail/repeater");
        report.getAsJsonObject("3.07").add("rotatedTrack",obj("rail",rail.state(),"repeater",repeater.state()));
        reject("leverRoll","structure Handle { self[0,0,0] = block(mc.lever, face = \"wall\", facing = \"east\") }\nmachine Main {\nplace Handle() as grip at (2,1,0) up +Z forward -Y\n}",4,"ORIENTATION","2,1,0","lever");
        report.add("3.08",obj("setResult",sets.cells().stream().map(Blueprint.Cell::pos).toList(),
                "shared",sharing.metadata().get("shared"),"replaced",replaced.cells(),"parentSupport",true));
        reject("type","structure Unit(n: PositiveInt) { self[0,0,0] = mc.stone }\nmachine Main { place Unit(false) as foo at (0,0,0) }",3,"PositiveInt","false");
        reject("bounds","machine Main { size = Size(2,1,1)\n self[2,0,0] = mc.stone }",3,"BOUNDS","2");
        reject("cycle","machine Main { place Main() as recursive at (1,1,1) }",2,"RECURSION","probe.Main -> probe.Main");
        reject("private","component Unit { self[0,0,0] = mc.stone }\nmachine Main {\nplace Unit() as foo at (0,0,0)\noverride foo[0,0,0] = mc.glass\n}",5,"PRIVATE","foo");
        reject("sameOnly","machine Main {\nself[0,0,0] = mc.stone\npolicy sameOnly { self[0,0,0] = mc.glass }\n}",4,"CONFLICT");
        reject("reserved","machine Main {\nreserve self[0,0,0]\npolicy replace { self[0,0,0] = mc.glass }\n}",4,"CONFLICT");
        reject("support","machine Main {\nself[0,1,0] = mc.redstone_wire\n}",3,"SUPPORT","0,1,0","0,0,0");
        reject("half","machine Main {\nself[0,0,0] = mc.stone\nself[0,1,0] = mc.oak_door\n}",4,"PARTNER","0,1,0","0,2,0");
        reject("tilt","structure Wire { self[0,0,0] = mc.redstone_wire }\nmachine Main {\nplace Wire() as line at (3,5,-1) up +Z forward +X\n}",4,"ORIENTATION","3,5,-1","redstone_wire");
        String barrel="machine Main {\nself[0,0,0] = mc.barrel\ninventory self[0,0,0] {\n";
        reject("slot",barrel+"slot[27] = stack(mc.stone, 1) } }",5,"INVENTORY_RANGE","27");
        reject("duplicate",barrel+"slot[0] = stack(mc.stone, 1)\nslot[0] = stack(mc.glass, 1) } }",6,"INVENTORY_RANGE");
        reject("max",barrel+"slot[0] = stack(mc.snowball, 17) } }",5,"INVENTORY_RANGE","17","16");
        reject("component",barrel+"slot[0] = stack(mc.stone, 1, not_real = 1) } }",5,"not_real");
        reject("componentLimit",barrel+"slot[0] = stack(mc.stone, 9, max_stack_size = 8) } }",5,"INVENTORY_RANGE","9","8");
    }

    private void cascade() throws IOException {
        Path root=Path.of("evidence/04/results");
        var recorded=BlueprintIO.read(root.resolve("cascade/candidate.rsbp"));
        var verification=Json.read(root.resolve("verification.json")).getAsJsonObject("cascade");
        need(recorded.candidateId().equals(verification.get("candidateId").getAsString())
                && verification.get("status").getAsString().equals("PASS"),"Cascade candidate mismatch");
        var formal=Project.open(Path.of("examples/cascade"));
        String key="src/cascade.rsl";
        String source=formal.sources().get(key);
        var live=new RslCompiler(formal.sources(),profile,formal.lock()).compile(formal.entry()).blueprint();
        need(recorded.profileId().equals(live.profileId()) && recorded.cells().size()==live.cells().size()
                && recorded.cells().stream().allMatch(c->live.cell(c.part(),c.pos())
                    .filter(v->v.block().equals(c.block()) && v.state().equals(c.state())).isPresent())
                && recorded.entities().equals(live.entities()) && recorded.blockEntities().equals(live.blockEntities())
                && recorded.ports().equals(live.ports())
                && recorded.parts().equals(live.parts()),"Cascade layout drift");
        String before="place Lane() as right at (6, 0, 0) flexible within box((4, 0, 0), (12, 0, 0))";
        String after="place Lane() as right at (12, 0, 0) fixed in box((0, 0, 0), (15, 1, 0))";
        need(source.contains(before),"Cascade source changed");
        var units=new TreeMap<>(formal.sources());
        units.put(key,source.replace(before,after));
        var valid=new RslCompiler(units,profile,formal.lock()).compile(formal.entry()).blueprint();
        need(valid.part("main").max().x()==15 && valid.port("dst").pos().x()==15,"upper bound 15");
        String invalid=after.replace("(15, 1, 0)","(14, 1, 0)");
        units.put(key,source.replace(before,invalid));
        try { new RslCompiler(units,profile,formal.lock()).compile(formal.entry()); }
        catch (SyntaxError e) {
            need(e.span().file().equals(key) && e.getMessage().contains("BOUNDS") && e.getMessage().contains("15"),e.getMessage());
            errors.add(obj("name","cascade","file","examples/cascade/"+key,"before",before,"after",invalid,"message",e.getMessage(),
                    "line",e.span().line(),"column",e.span().column()));
            report.getAsJsonObject("3.10").add("cascade",obj("reference",recorded.candidateId(),
                    "referenceDesign",recorded.designId(),"recompiledDesign",live.designId(),"samePhysicalLayout",true,
                    "sameCellsIncludingSource",recorded.cells().equals(live.cells()),
                    "referenceParts",recorded.parts(),"referenceFirstRiseGt",verification.getAsJsonObject("observedEdges").get("default.dst.firstRise"),
                    "accepted",after,"last",valid.port("dst").pos(),"rejected",invalid,"diagnostic",e.getMessage()));
            return;
        }
        throw new AssertionError("Cascade overflow accepted");
    }

    public static void main(String[] args) throws IOException {
        var self=new SpaceCases(Path.of(args[0]));
        self.sixKinds();
        self.rig();
        self.orientations();
        self.regionAndErrors();
        self.batchConflict();
        self.cascade();
        Json.write(self.out.resolve("diagnostics.json"),self.errors);
        self.report.addProperty("diagnostics",self.errors.size());
        self.report.addProperty("status","PASS");
        Json.write(self.out.resolve("report.json"),self.report);
        System.out.println("A01 PASS, "+self.errors.size()+" diagnostics. "+self.out);
    }
}
