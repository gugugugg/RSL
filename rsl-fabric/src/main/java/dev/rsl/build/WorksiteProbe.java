package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.probe.ProbeMod;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.storage.LevelResource;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static dev.rsl.build.ConstructionProbe.*;
import static dev.rsl.build.BuildSiteChecks.save;
import static dev.rsl.engine.NativeBlocks.decode;

/** Field actions in an independent test level, followed by two copies of the very same save. */
final class WorksiteProbe implements ProbeMod.Step {
    private final Path output,source;
    private final ServerLevel level;
    private final String role;
    private final JsonObject report=new JsonObject();
    private ServerPlayer builder,operator;
    private final ServerLevel remote;
    private ServerPlayer partner;
    private int ticks;
    private YardChecks audit;
    private final Map<String,String> plans=new LinkedHashMap<>();

    WorksiteProbe(ServerLevel level,Path output,String role) {
        this.level=level;
        remote=Objects.requireNonNull(level.getServer().getLevel(net.minecraft.world.level.Level.NETHER));
        if(!role.equals("freight")) {
            remote.setChunkForced(6,6,true);
            remote.getChunk(6,6);
        }
        this.output=output;
        this.role=role;
        if (role.equals("freight")) for(int z:new int[]{5,7}) {
            level.setChunkForced(6,z,true);
            level.getChunk(6,z);
        }
        this.source=level.getServer().getWorldPath(LevelResource.ROOT).resolve("rsl/worksite-probe.json");
    }
    private static void check(boolean result,String reason) { if(!result) throw new IllegalStateException(reason); }
    private static Blueprint.Cell cell(int x,int y,String id,Map<String,String> state) {
        return new Blueprint.Cell("main",new Pos(x,y,0),"minecraft:"+id,state,"probe",Map.of());
    }
    private static String id(JsonObject result) { return result.get("placementId").getAsString(); }
    private void observe(String name,JsonObject state) throws IOException {
        report.add(name,state);
        Json.write(output.resolve("worksite.json"),report);
    }
    private void materials() throws IOException {
        var at=new BlockPos(98,120,98);
        var supply=at.east(2);
        level.setBlockAndUpdate(at,Blocks.BARREL.defaultBlockState());
        level.setBlockAndUpdate(supply,Blocks.BARREL.defaultBlockState());
        var dst=(Container)level.getBlockEntity(at);
        var src=(Container)level.getBlockEntity(supply);
        var slots=List.of(Json.obj("slot",0,"id","minecraft:slime_ball","count",16));
        var init=Json.obj("capacity",27,"keepExisting",List.of(1),"emptySlots",List.of(2));
        var container=Json.obj("part","main","id","minecraft:barrel","pos",Pos.ZERO,"inventory",slots,"initialization",init);
        save(level,"load",List.of(cell(0,0,"barrel",Map.of())),List.of(),List.of(container),new JsonObject());
        dst.setItem(0,new ItemStack(Items.SLIME_BALL,2));
        dst.setItem(1,new ItemStack(Items.DIAMOND,5));
        builder.getInventory().setItem(1,new ItemStack(Items.SLIME_BALL,4));
        src.setItem(4,new ItemStack(Items.SLIME_BALL,3));
        src.setItem(5,new ItemStack(Items.SLIME_BALL,7));
        builder.snapTo(98.5,120,100.5,180,0);
        var plan=command(builder,"plan load 98 120 98 survival","PLANNED");
        var id=id(plan);
        command(builder,"supply "+id+" 1 100 120 98","REVISED");
        var before=command(builder,"status "+id,"READY");
        var material=before.getAsJsonArray("materials").get(0).getAsJsonObject();
        check(material.get("needed").getAsInt()==14 && material.get("shortage").getAsInt()==0,"Wrong pooled demand "+before);
        var claim=command(builder,"claim "+id+" 2 2","CLAIMED");
        check(claim.getAsJsonObject("reserved").getAsJsonArray("sources").size()==3,"Not split across three sources");
        var loaded=command(builder,"apply "+id+" 2 3","COMPLETE");
        check(dst.getItem(0).getCount()==16 && dst.getItem(1).getCount()==5 && src.isEmpty()
                && builder.getInventory().countItem(Items.SLIME_BALL)==0,"Inventory not conserved");
        dst.setItem(1,new ItemStack(Items.DIAMOND,3));
        var changed=command(builder,"status "+id,"READY");
        check(changed.getAsJsonObject("counts").has("PRESERVED_SLOT_CHANGED"),"Preserved stock change lost");
        var undo=command(builder,"undo "+id+" 2","UNDONE");
        check(dst.getItem(0).getCount()==2 && dst.getItem(1).getCount()==3 && builder.getInventory().countItem(Items.SLIME_BALL)==14,
                "Refund included preexisting items");
        src.setItem(4,builder.getInventory().removeItem(0,14));
        observe("stock",Json.obj("before",before,"claimed",claim,"after",loaded,"edited",changed,"undo",undo));
    }
    private void creative() throws IOException {
        var base=new BlockPos(102,120,98);
        var item=Json.obj("slot",2,"id","minecraft:emerald","count",7);
        var entity=Json.obj("part","main","name","cart","id","minecraft:chest_minecart",
                "pos",Json.obj("x",.5,"y",0,"z",.5),"inventory",List.of(item),
                "nbt",Json.obj("velocity",Json.obj("x",.125,"y",0,"z",0),"yaw",30,"pitch",5));
        save(level,"cart",List.of(),List.of(entity),List.of(),new JsonObject());
        var plan=command(operator,"plan cart 102 120 98 creative +Y +X X","PLANNED");
        var done=command(operator,"apply "+id(plan)+" 1","COMPLETE");
        var row=done.getAsJsonArray("entities").get(0).getAsJsonObject();
        var actual=row.getAsJsonObject("actual");
        check(actual.get("matches").getAsBoolean() && actual.getAsJsonArray("inventory").get(0).getAsJsonObject().get("count").getAsInt()==7
                && Math.abs(actual.getAsJsonArray("velocity").get(2).getAsDouble())==.125,"Incorrect transformed entity "+row);
        observe("entity",Json.obj("preview",plan,"done",done));
        String id=id(command(operator,"plan on 105 120 98 creative","PLANNED"));
        command(operator,"apply "+id+" 1","APPLIED");
        var applied=command(operator,"resume "+id+" 1","COMPLETE");
        var startup=command(operator,"verify "+id+" 1 startup 2 powered false expected-off","OBSERVED_FAILURE");
        var function=command(operator,"verify "+id+" 1 function 2 powered true lever-on","OBSERVED_MATCH");
        var strength=command(operator,"verify "+id+" 1 function 1 signal 15 live-power","OBSERVED_MATCH");
        check(startup.has("source") && startup.get("source").isJsonObject(),"Missing source of failed reading");
        var measured=command(operator,"status "+id,"READY");
        var delivery=measured.getAsJsonObject("delivery");
        check("MATCH".equals(delivery.get("structure").getAsString()) && "OBSERVED_FAILURE".equals(delivery.get("startup").getAsString())
                && "OBSERVED_MATCH".equals(delivery.get("function").getAsString()),"Mixed static and dynamic checks");
        observe("delivery",Json.obj("startup",startup,"function",function,"power",strength,"report",delivery));
        var pos=new BlockPos(105,121,98);
        check(level.getBlockState(pos).getValue(LeverBlock.POWERED),"Requested on lever was off");
        builder.snapTo(105.5,120,100.5,180,0);
        var hit=new net.minecraft.world.phys.BlockHitResult(net.minecraft.world.phys.Vec3.atCenterOf(pos),Direction.SOUTH,pos,false);
        builder.gameMode.useItemOn(builder,level,builder.getMainHandItem(),net.minecraft.world.InteractionHand.MAIN_HAND,hit);
        var edited=command(operator,"status "+id,"READY");
        check(edited.getAsJsonObject("counts").has("STATE"),"Lever difference disappeared");
        var undo=command(operator,"undo "+id+" 1 2","PRESERVED_EDITS");
        check(level.getBlockState(pos.below()).is(Blocks.STONE) && level.getBlockState(pos).is(Blocks.LEVER),"Lost user edit or support");
        observe("undo",Json.obj("original",applied,"editedBy",builder.getUUID(),"method","ServerPlayerGameMode.useItemOn",
                "afterThirdParty",edited,"result",undo));
        String adjust=id(command(builder,"plan on 105 120 98 survival","PLANNED"));
        builder.snapTo(105.5,120,100.5,180,0);
        var hint=command(builder,"next "+adjust,"READY");
        check(hint.getAsJsonObject("next").get("interactions").getAsInt()==1,"Adjustment hint "+hint);
        var adjusted=command(builder,"apply "+adjust+" 1","COMPLETE");
        check(level.getBlockState(pos).getValue(LeverBlock.POWERED) && builder.getInventory().isEmpty(),"Switch adjustment cost");
        var restored=command(builder,"undo "+adjust+" 1","UNDONE");
        check(level.getBlockState(pos).is(Blocks.LEVER) && !level.getBlockState(pos).getValue(LeverBlock.POWERED),
                "Undo mined a preexisting lever");
        observe("adjust",Json.obj("hint",hint,"result",adjusted,"undo",restored));
    }
    private void grouped() throws IOException {
        var foot=cell(0,0,"red_bed",Map.of("facing","east","part","foot"));
        var head=cell(1,0,"red_bed",Map.of("facing","east","part","head"));
        save(level,"bed",List.of(foot,head),List.of(),List.of(),new JsonObject());
        BuildMultiplayer.fixture(level,1);
        for(int x=98;x<100;x++) level.setBlockAndUpdate(new BlockPos(x,119,102),Blocks.STONE.defaultBlockState());
        builder.snapTo(98.5,120,104.5,180,0);
        var bedBlock=decode("minecraft:red_bed",Map.of()).getBlock();
        builder.getInventory().setItem(0,new ItemStack(bedBlock.asItem()));
        String bed=id(command(builder,"plan bed 98 120 102 survival","PLANNED"));
        for(var right:List.of("view","build"))
            command(builder,"grant "+bed+" 1 "+operator.getUUID()+" "+right+" *","GRANTED");
        var claim=command(builder,"claim "+bed+" 1 2","CLAIMED");
        var otherEnd=command(operator,"claim "+bed+" 1 1","ALREADY_CLAIMED");
        var noWork=command(operator,"apply "+bed+" 1 2","APPLIED");
        check(noWork.get("changed").getAsInt()==0 && builder.getMainHandItem().getCount()==1
                && level.getBlockState(new BlockPos(98,120,102)).isAir()
                && level.getBlockState(new BlockPos(99,120,102)).isAir(),"Claim bypass from the other end");
        String conflict=id(command(operator,"plan stone-1 99 120 102 creative","PLANNED"));
        var denied=command(operator,"apply "+conflict+" 1","ALREADY_CLAIMED");
        var completed=command(builder,"apply "+bed+" 1","COMPLETE");
        check(builder.getInventory().isEmpty() && level.getBlockState(new BlockPos(98,120,102)).is(bedBlock)
                && level.getBlockState(new BlockPos(99,120,102)).is(bedBlock),"Unpaid or unpaired bed");
        observe("paired",Json.obj("claim",claim,"oppositeClaim",otherEnd,"crossedClaim",noWork,
                "blockedRival",denied,"completed",completed));
    }
    private void reopening() throws IOException {
        Path path=net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("rsl/reopen.rsbp");
        if(Files.notExists(path)) return;
        var candidate=BlueprintIO.read(path);
        var plan=command(partner,"plan reopen - - - creative lower=106,165,104","PLANNED");
        var loads=plan.getAsJsonArray("initialLoad");
        var at=new Pos(103,166,103);
        var stack=loads.get(0).getAsJsonObject().getAsJsonObject("expected");
        check(plan.get("candidateId").getAsString().equals(candidate.candidateId())
                && loads.size()==1 && plan.getAsJsonArray("entities").isEmpty()
                && stack.get("slot").getAsInt()==7 && stack.get("count").getAsInt()==8
                && stack.get("id").getAsString().equals("minecraft:gold_ingot")
                && at.equals(Json.GSON.fromJson(loads.get(0).getAsJsonObject().get("at"),Pos.class))
                && !plan.getAsJsonArray("materials").toString().contains("diamond")
                && !plan.getAsJsonArray("materials").toString().contains("minecart"),"Setup leaked into construction "+loads);
        observe("reopen",Json.obj("deployment",plan,"blueprint",candidate.candidateId(),
                "part","lower","dimension",remote.dimension().identifier().toString(),"location",at));
    }
    private void choices() throws IOException {
        var library=net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("rsl");
        if(!Files.exists(library.resolve("CableA.rsbp")))return;
        var rows=new JsonArray();
        var routes=new HashSet<Set<Pos>>();
        var designs=new HashSet<String>();
        var candidates=new HashSet<String>();
        for(var name:List.of("CableA","CableB")) {
            var path=library.resolve(name+".rsbp");
            var initial=Files.readAllBytes(path);
            var bp=BlueprintIO.read(path);
            var plan=command(operator,"plan "+name+" 99 154 105 creative candidate="+bp.candidateId(),"PLANNED");
            var other=command(operator,"preview "+name+" 108 157 108 creative +Y +X","PREVIEW");
            var local=new HashSet<Pos>();
            int checked=0;
            for(var deployment:List.of(plan,other)) {
                var overview=deployment.getAsJsonObject("overview");
                var registry=overview.getAsJsonObject("registry");
                check(bp.candidateId().equals(deployment.get("candidateId").getAsString())
                        && bp.designId().equals(deployment.get("designId").getAsString())
                        && overview.get("parts").equals(Json.GSON.toJsonTree(bp.parts()))
                        && overview.getAsJsonArray("tests").size()==2 && registry.getAsJsonArray("blocks").size()==3
                        && registry.getAsJsonArray("items").size()==1 && registry.get("items").toString().contains("paper")
                        && registry.getAsJsonArray("entities").isEmpty(),"Wrong test or dependencies "+overview);
                var cost=deployment.getAsJsonArray("materials");
                check(!cost.toString().contains("minecart") && !cost.toString().contains("diamond")
                        && !cost.toString().contains("emerald") && deployment.getAsJsonArray("entities").isEmpty()
                        && deployment.getAsJsonArray("initialLoad").size()==1,"Test actors entered construction "+cost);
                var totals=new TreeMap<String,Integer>();
                for (var value:cost) {
                    var row=value.getAsJsonObject();
                    totals.merge(row.getAsJsonObject("line").get("id").getAsString(),row.get("needed").getAsInt(),Integer::sum);
                }
                check(totals.getOrDefault("minecraft:paper",0)==3
                        && totals.values().stream().mapToInt(n->n).sum()==bp.cells().size()+3,"Trial inventory in plan "+totals);
                var mount=Json.GSON.fromJson(deployment.getAsJsonObject("mounts").get("main"),BuildPlan.Mount.class);
                for (var cell:bp.cells()) {
                    local.add(cell.pos());
                    var target=Json.GSON.toJsonTree(mount.transform().at(cell.pos()));
                    check(deployment.getAsJsonArray("changes").asList().stream().map(JsonElement::getAsJsonObject)
                            .anyMatch(c->target.equals(c.get("world")) && cell.block().equals(c.getAsJsonObject("after")
                                    .get("id").getAsString())),"Different projected block "+cell.pos());
                    checked++;
                }
            }
            check(Arrays.equals(initial,Files.readAllBytes(path)),"Projection mutated physical candidate");
            designs.add(bp.designId());
            candidates.add(bp.candidateId());
            routes.add(local);
            rows.add(Json.obj("name",name,"plan",plan,"projectedAgain",other,"cellsCompared",checked,"fileUnchanged",true));
        }
        check(designs.size()==1 && candidates.size()==2 && routes.size()==2,"Different routing candidates required");
        observe("choices",Json.obj("design",designs.iterator().next(),"variants",rows));
    }
    private void prepare() throws IOException {
        save(level,"basin",List.of(cell(0,0,"water",Map.of())),List.of(),List.of(),new JsonObject());
        save(level,"ram",List.of(cell(0,0,"piston",Map.of("facing","up"))),List.of(),List.of(),new JsonObject());
        for(int x:List.of(98,103)) {
            var p=new BlockPos(x,120,108);
            level.setBlockAndUpdate(p.below(),Blocks.STONE.defaultBlockState());
            for(var d:List.of(Direction.NORTH,Direction.SOUTH,Direction.WEST,Direction.EAST))
                if(x==98 || d!=Direction.WEST) level.setBlockAndUpdate(p.relative(d),Blocks.STONE.defaultBlockState());
            plans.put(x==98?"safe":"leak",id(command(builder,"plan basin "+x+" 120 108 survival","PLANNED")));
        }
        level.setBlockAndUpdate(new BlockPos(108,119,108),Blocks.REDSTONE_BLOCK.defaultBlockState());
        plans.put("premature",id(command(operator,"plan ram 108 120 108 creative","PLANNED")));
        level.setBlockAndUpdate(new BlockPos(109,121,109),Blocks.OBSIDIAN.defaultBlockState());
        var blocked=id(command(operator,"plan ram 109 120 109 creative","PLANNED"));
        observe("obstructed",command(operator,"apply "+blocked+" 1","MOTION_BLOCKED"));
        var target=new BlockPos(101,145,108);
        for(var d:Direction.values()) if (d!=Direction.UP) level.setBlockAndUpdate(target.relative(d),Blocks.STONE.defaultBlockState());
        var parts=List.of(new Blueprint.Part("home","minecraft:overworld",Pos.ZERO,Pos.ZERO,Pos.ZERO,Pos.ZERO,Pos.ZERO),
                new Blueprint.Part("away","minecraft:the_nether",Pos.ZERO,Pos.ZERO,Pos.ZERO,Pos.ZERO,new Pos(0,1,0)));
        var cells=List.of(new Blueprint.Cell("home",Pos.ZERO,"minecraft:water",Map.of(),"basin",Map.of()),
                new Blueprint.Cell("away",Pos.ZERO,"minecraft:piston",Map.of("facing","up"),"ram",Map.of()));
        var meta=new JsonObject();
        Semantics.stamp(meta);
        var profile=BuildMod.profile(level);
        var bp=new Blueprint("trial-split","split",profile.id(),"Twin",parts,cells,List.of(),List.of(),List.of(),meta);
        dev.rsl.profile.ProfileComparison.stamp(bp,profile);
        BlueprintIO.write(net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("rsl/twin.rsbp"),bp);
        var twin=command(operator,"plan twin - - - creative home=101,145,108 away=101,145,108","PLANNED");
        var both=id(twin);
        for (var right:List.of("view","build"))command(operator,"grant "+both+" 1 "+partner.getUUID()+" "+right+" away","GRANTED");
        var shared=command(partner,"status "+both,"READY");
        check(shared.getAsJsonArray("changes").size()==1 && shared.getAsJsonObject("mounts").size()==1,
                "Unshared endpoint exposed");
        observe("crossedPreview",Json.obj("owner",twin,"partner",shared));
        plans.put("crossed",both);
        Json.write(source,plans);
        Json.write(output.resolve("plans.json"),plans);
    }
    private boolean rehearse() throws Exception {
        if(ticks==0) {
            Json.read(source).entrySet().forEach(e->plans.put(e.getKey(),e.getValue().getAsString()));
            boolean copy=role.equals("spill");
            if(plans.containsKey("crossed")) {
                var both=plans.get("crossed");
                if(!copy) command(operator,"apply "+both+" 1","REHEARSE");
                var half=command(partner,"apply "+both+" 1","PART_COMPLETE");
                var full=command(operator,"apply "+both+" 1","COMPLETE");
                check(remote.getBlockState(new BlockPos(101,145,108)).is(Blocks.PISTON)
                        && level.getBlockState(new BlockPos(101,145,108)).is(Blocks.WATER),"Incomplete multi-world application");
                observe("crossed",Json.obj("away",half,"home",full,"first",partner.getUUID(),"second",operator.getUUID()));
            }
            for (var name:List.of("safe","leak","premature")) {
                boolean water=!name.equals("premature");
                int x=name.equals("safe")?98:103;
                var actor=water?builder:operator;
                if(water) {
                    builder.snapTo(x+.5,121,109.5,180,0);
                    builder.getInventory().setItem(0,new ItemStack(Items.WATER_BUCKET));
                }
                String cmd="apply "+plans.get(name)+" 1";
                if(!copy && name.equals("safe")) command(actor,cmd+" 2","REHEARSE");
                boolean use=copy || name.equals("safe");
                var result=command(actor,cmd,use?"COMPLETE":"REHEARSE");
                if(water) check(builder.getInventory().getItem(0).is(use?Items.BUCKET:Items.WATER_BUCKET)
                        && level.getBlockState(new BlockPos(x,120,108)).is(use?Blocks.WATER:Blocks.AIR),"Bucket did not balance");
                observe(name,result);
                if (!copy && name.equals("safe")) {
                    var recovered=command(actor,"undo "+plans.get(name)+" 1","UNDONE");
                    check(builder.getInventory().getItem(0).is(Items.WATER_BUCKET)
                            && level.getBlockState(new BlockPos(x,120,108)).isAir(),"Failed to collect the source");
                    observe("sourceRecovered",recovered);
                }
            }
        }
        if(++ticks<20) return false;
        if(role.equals("spill")) for(var name:plans.keySet()) {
            var actor=name.equals("premature") || name.equals("crossed")?operator:builder;
            var result=command(actor,"status "+plans.get(name),"READY").getAsJsonObject("rehearsalStatus");
            observe(name+"Observed",result);
            String expected=switch(name) { case "leak" -> "FLUID_LEAK"; case "premature" -> "EARLY_EXTENSION"; default -> "VERIFIED"; };
            check(expected.equals(result.get(result.has("reason")?"reason":"status").getAsString()),"Expected "+expected+" "+result);
        }
        if(role.equals("spill")) {
            builder.snapTo(103.5,121,109.5,180,0);
            var preserved=command(builder,"undo "+plans.get("leak")+" 1","PRESERVED_EDITS");
            check(preserved.getAsJsonArray("undoReceipt").get(0).getAsJsonObject().get("status").getAsString().equals("FLUID_LEAK")
                    && builder.getInventory().getItem(0).is(Items.BUCKET),"Leaked water was refunded");
            observe("externalFluid",preserved);
        }
        return true;
    }
    private void freight() throws IOException {
        var plan=command(operator,"plan Pair 104 120 104 creative +Y +X","PLANNED");
        observe("placement",plan);
        var stockPage=command(operator,"materials "+id(plan)+" 1","MATERIALS");
        var edits=command(operator,"changes "+id(plan)+" 2","CHANGES");
        check(stockPage.getAsJsonArray("entries").size()==6 && edits.getAsJsonArray("entries").size()==6,
                "Missing material or changes page");
        observe("stockPage",stockPage);
        observe("edits",edits);
        var materials=new TreeMap<String,Integer>();
        for (var value:plan.getAsJsonArray("materials")) {
            var row=value.getAsJsonObject();
            var line=row.getAsJsonObject("line");
            if (!"BLOCK".equals(line.get("use").getAsString()))
                materials.merge(line.get("id").getAsString(),row.get("needed").getAsInt(),Integer::sum);
        }
        check(materials.equals(Map.of("minecraft:iron_ingot",130,"minecraft:emerald",16,
                "minecraft:copper_ingot",12,"minecraft:stone",18,"minecraft:diamond",6,
                "minecraft:hopper_minecart",2)),"Unexpected material balance "+materials);
        observe("nonBlocks",Json.GSON.toJsonTree(materials).getAsJsonObject());
        var interrupted=command(operator,"apply "+id(plan)+" 1 14","APPLIED");
        observe("afterFirstBatch",interrupted);
        var completed=command(operator,"resume "+id(plan)+" 1 90","COMPLETE");
        observe("completed",completed);
        var repeat=command(operator,"resume "+id(plan)+" 1 90","COMPLETE");
        check(repeat.get("changed").getAsInt()==0 && repeat.get("entities").equals(completed.get("entities")),
                "Resuming duplicated or moved entities");
        observe("repeated",repeat);
        int carts=0,dropped=0;
        for (var value:completed.getAsJsonArray("entities")) {
            var entity=value.getAsJsonObject().getAsJsonObject("actual");
            check(entity.get("matches").getAsBoolean(),"Wrong entity "+entity);
            if(entity.has("inventory")) {
                var p=entity.getAsJsonArray("position");
                var v=entity.getAsJsonArray("velocity");
                boolean west=p.get(2).getAsDouble()>104;
                check(p.get(0).getAsDouble()==(west?106.5:102.5) && p.get(1).getAsDouble()==121.0625
                        && p.get(2).getAsDouble()==(west?112.5:96.5) && v.get(0).getAsDouble()==(west?1:-1)
                        && v.get(1).getAsDouble()==0 && v.get(2).getAsDouble()==0
                        && entity.get("yaw").getAsFloat()==(west?90:-90) && entity.get("pitch").getAsFloat()==0,
                        "Incorrect minecart transform "+entity);
                carts++;
            } else dropped+=entity.getAsJsonObject("item").get("count").getAsInt();
        }
        check(carts==2 && dropped==6,"Missing freight entities");
        for(var pos:List.of(new BlockPos(100,121,94),new BlockPos(108,121,110))) {
            var box=(Container)level.getBlockEntity(pos);
            check(box!=null && box.getItem(3).is(Items.IRON_INGOT) && box.getItem(3).getCount()==65
                    && box.getItem(3).getMaxStackSize()==80 && box.getItem(12).getCount()==8 && box.getItem(24).isEmpty(),
                    "Incorrect barrel at "+pos);
        }
        var first=(Container)level.getBlockEntity(new BlockPos(100,121,94));
        var iron=first.removeItemNoUpdate(3);
        first.setItem(4,iron);
        first.setItem(12,new ItemStack(Items.EMERALD,11));
        first.setItem(24,new ItemStack(Items.DIRT,2));
        for(int i=0;i<36;i++) operator.getInventory().setItem(i,new ItemStack(Items.STONE,64));
        var blocked=command(operator,"status "+id(plan),"READY");
        var reasons=new TreeMap<String,String>();
        for(var row:blocked.getAsJsonArray("migrations")) reasons.put(row.getAsJsonObject().get("reason").getAsString(),
                row.getAsJsonObject().get("destination").getAsString());
        check("slot[3]".equals(reasons.get("WRONG_SLOT")) && "NEEDS_SPACE".equals(reasons.get("SURPLUS"))
                && "NEEDS_SPACE".equals(reasons.get("FOREIGN")),"Migration routing "+reasons);
        observe("migration",blocked);
        operator.getInventory().clearContent();
        first.setItem(4,ItemStack.EMPTY);
        first.setItem(3,new ItemStack(Items.IRON_INGOT,2));
        first.setItem(12,new ItemStack(Items.EMERALD,8));
        first.setItem(24,ItemStack.EMPTY);
        var component=command(operator,"status "+id(plan),"READY");
        check(component.getAsJsonArray("migrations").get(0).getAsJsonObject().get("reason").getAsString().equals("COMPONENTS"),
                "Lost stack component discrepancy");
        observe("wrongComponent",component);
        first.setItem(3,iron);
        first.setChanged();
        var moved=command(operator,"move "+id(plan)+" 1 main 105 132 102 +Y -X","PLANNED");
        check(!id(plan).equals(id(moved)) && id(plan).equals(moved.get("parentDeploymentId").getAsString()),
                "Relocation reused a deployment");
        observe("moved",moved);
        command(operator,"apply "+id(plan)+" 1 1","STALE_PLACEMENT");
        check(level.getBlockState(new BlockPos(100,121,94)).is(Blocks.BARREL)
                && level.getBlockState(new BlockPos(105,132,102)).isAir(),"Planning moved the original machine");
        observe("team",CrewReview.run(level,operator));
    }
    @Override public boolean advance() throws Exception {
        if(!level.areEntitiesActuallyLoadedAndTicking(new ChunkPos(6,6))) return false;
        if(!role.equals("freight") && !remote.areEntitiesActuallyLoadedAndTicking(new ChunkPos(6,6)))return false;
        if(role.equals("freight")) for (int z:new int[]{5,7})
            if(!level.areEntitiesActuallyLoadedAndTicking(new ChunkPos(6,z)))return false;
        if(builder==null) {
            builder=player(level,new UUID(22110,1),"RslFieldA",new BlockPos(98,120,100),false);
            operator=player(level,new UUID(22110,2),"RslFieldB",new BlockPos(108,120,100),true);
            if(!role.equals("freight"))partner=player(remote,new UUID(22110,3),"RslFieldC",new BlockPos(103,145,108),true);
        }
        if(role.equals("freight")) { freight(); return true; }
        if(!role.equals("yard")) return rehearse();
        if(ticks++==0) {
            prepare();
            choices();
            reopening();
            materials();
            creative();
            grouped();
            audit=new YardChecks(level,operator,output);
            audit.begin(builder);
        }
        audit.advanceFilter(ticks);
        if(ticks<26 || SurvivalMining.activePlayer(builder) || !audit.recheckChunks()) return false;
        audit.readback();
        return true;
    }
}
