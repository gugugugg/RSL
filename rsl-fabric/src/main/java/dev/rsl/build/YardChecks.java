package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.TargetProfile;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.*;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.ComparatorBlockEntity;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static dev.rsl.build.ConstructionProbe.*;
import static dev.rsl.build.BuildSiteChecks.save;
import static dev.rsl.engine.NativeBlocks.*;

/** Ordinary game-side commands, followed by independent reads of the world and the player inventory. */
final class YardChecks {
    private final ServerLevel level;
    private final ServerPlayer operator;
    private final Path out;
    private final JsonObject report=new JsonObject();
    private final List<BlockPos> meters=new ArrayList<>();
    private final List<BlockPos> filters=new ArrayList<>();
    private String sorter;
    private long sorterStarted;
    private Path mineJournal;
    private ServerPlayer miner;
    private String remote;
    private final BlockPos base=new BlockPos(831,142,100);
    YardChecks(ServerLevel level,ServerPlayer operator,Path out) {
        this.level=level;
        this.operator=operator;
        this.out=out;
    }
    private static void check(boolean ok,String message) {
        if(!ok) throw new IllegalStateException(message);
    }
    private static String id(JsonObject obj) { return obj.get("deploymentId").getAsString(); }
    private void record(String name,Object value) throws IOException {
        report.add(name,Json.GSON.toJsonTree(value));
        Json.write(out.resolve("site-audit.json"),report);
    }
    private static Blueprint.Cell cell(int x,int y,String name,Map<String,String> state) {
        return new Blueprint.Cell("main",new Pos(x,y,0),"minecraft:"+name,state,"yard",Map.of());
    }
    private static Blueprint.Cell block(int x,int y,String name) { return cell(x,y,name,Map.of()); }

    private void mounted() throws IOException {
        String good="east=200,80,-80 west=-200,80,80 south=100,65,-40 north=-100,65,40";
        String request="preview PulseRack - - - creative ";
        var one=command(operator,request+good,"PREVIEW");
        var world=new TreeMap<String,Set<Pos>>();
        for(var e:one.getAsJsonArray("changes")) {
            var row=e.getAsJsonObject();
            world.computeIfAbsent(row.get("part").getAsString(),k->new HashSet<>()).add(Json.GSON.fromJson(row.get("world"),Pos.class));
        }
        check(world.get("east").contains(new Pos(201,80,-80)) && world.get("west").contains(new Pos(-199,80,80))
                && world.get("north").contains(new Pos(-101,65,41)) && world.get("south").contains(new Pos(99,65,-39)),
                "Wrong cross-part targets "+world);
        var duplicate=command(operator,request+good.replace("west=-200,80,80","west=200,80,-80"),"ERROR");
        check(duplicate.get("error").getAsString().contains("Overlapping placements"),"Missing overlap "+duplicate);
        var cross=command(operator,request+good.replace("south=100,65,-40","south=-198,80,79"),"PREVIEW");
        check(one.get("candidateId").equals(cross.get("candidateId")),"Candidate changed with deployment");
        record("fourParts",Json.obj("baseline",one,"sameDimension",duplicate,"differentDimensions",cross));
    }

    private void legacySlots() throws IOException {
        int x=97;
        for (var policy:List.of("implicit","clear","keep")) {
            var at=new BlockPos(x,120,105);
            level.setBlockAndUpdate(at,Blocks.BARREL.defaultBlockState());
            var box=(Container)level.getBlockEntity(at);
            box.setItem(12,new ItemStack(Items.DIAMOND,64));
            box.setChanged();
            var init=Json.obj("capacity",27,"default","new","emptySlots",policy.equals("clear")?List.of(12):List.of(),
                    "keepExisting",policy.equals("keep")?List.of(12):List.of());
            var data=Json.obj("part","main","pos",Pos.ZERO,"id","minecraft:barrel","inventory",List.of(),"initialization",init);
            save(level,policy,List.of(block(0,0,"barrel"),block(1,-1,"stone"),
                    cell(1,0,"comparator",Map.of("facing","west"))),List.of(),List.of(data),new JsonObject());
            var plan=command(operator,"plan "+policy+" "+x+" 120 105 creative","PLANNED");
            boolean keep=policy.equals("keep");
            var result=command(operator,"apply "+id(plan)+" 1 3",keep?"COMPLETE":"MIGRATE");
            check(box.getItem(12).is(Items.DIAMOND) && box.getItem(12).getCount()==64 && plan.has("migrations")!=keep,
                    "Original stack changed "+policy);
            if (keep) meters.add(at.east());
            else check(level.getBlockState(at.east()).isAir(),"Powered before migration");
            record(policy,Json.obj("before",plan,"apply",result,"actualDiamonds",box.getItem(12).getCount()));
            x+=3;
        }
    }

    private void filter() throws IOException {
        var slots=List.of(Json.obj("slot",0,"id","minecraft:iron_ingot","count",41));
        var data=Json.obj("part","main","pos",Pos.ZERO,"id","minecraft:hopper","inventory",slots);
        var temp=Json.obj("part","main","pos",new Pos(2,0,0),"id","minecraft:glass");
        var support=Json.obj("part","main","pos",new Pos(1,-1,0),"id","minecraft:stone");
        var filter=List.of(block(0,0,"hopper"),block(1,0,"redstone_block"));
        save(level,"sorter",filter,List.of(),List.of(data),Json.obj("temporary",List.of(temp,support)));
        for(var x:List.of(97,102)) {
            var at=new BlockPos(x,131,104);
            level.setBlockAndUpdate(at.below(),Blocks.BARREL.defaultBlockState());
            var plan=command(operator,"plan sorter "+x+" 131 104 creative","PLANNED");
            var commands=new JsonArray();
            if(x==97) {
                sorter=id(plan);
                sorterStarted=level.getGameTime();
                commands.add(command(operator,"apply "+sorter+" 1 3","APPLIED"));
                check(((Container)level.getBlockEntity(at)).isEmpty(),"Filter charged before locking");
            } else {
                commands.add(command(operator,"apply "+id(plan)+" 1 8","COMPLETE"));
                check(level.getBlockState(at.east(2)).isAir() && level.getBlockState(at.east().below()).isAir(),
                        "Temporary blocks not removed");
            }
            filters.add(at);
            record("sorter"+x,Json.obj("preview",plan,"batches",commands));
        }
        save(level,"unsafe",List.of(block(0,0,"hopper")),List.of(),List.of(data),new JsonObject());
        var open=command(operator,"plan unsafe 108 131 104 creative","PLANNED");
        var locked=command(operator,"apply "+id(open)+" 1 2","LOCK_HOPPER");
        check(((Container)level.getBlockEntity(new BlockPos(108,131,104))).isEmpty(),"Unlocked hopper filled");
        record("unlocked",locked);
        save(level,"loop",List.of(cell(0,0,"wall_torch",Map.of("facing","west")),
                cell(1,0,"wall_torch",Map.of("facing","east"))),List.of(),List.of(),new JsonObject());
        var loop=command(operator,"plan loop 104 141 102 creative","ERROR");
        var detail=loop.get("error").getAsString();
        check(detail.contains("Cyclic installation") && detail.contains("104,141,102")
                && detail.contains("105,141,102"),"Support cycle lacks positions "+loop);
        record("cycle",loop);
    }

    void advanceFilter(int ticks) throws IOException {
        var at=filters.getFirst();
        if(ticks==10) {
            check(((Container)level.getBlockEntity(at)).isEmpty()
                    && level.getBlockState(at.east(2)).is(Blocks.GLASS)
                    && level.getBlockState(at.east().below()).is(Blocks.STONE),"Lost isolation during pause");
            var charged=command(operator,"resume "+sorter+" 1 2","APPLIED");
            check(!level.getBlockState(at).getValue(HopperBlock.ENABLED)
                    && ((Container)level.getBlockEntity(at)).getItem(0).getCount()==41,"Filter was not locked and loaded");
            record("sorterLocked",Json.obj("elapsedGt",level.getGameTime()-sorterStarted,"charged",charged));
        }
        if(ticks==20) {
            var finished=command(operator,"resume "+sorter+" 1 2","COMPLETE");
            check(level.getBlockState(at.east(2)).isAir() && level.getBlockState(at.east().below()).isAir(),
                    "Temporary blocks not removed");
            record("sorterResumed",Json.obj("elapsedGt",level.getGameTime()-sorterStarted,"finished",finished));
        }
    }

    private void recipes() throws IOException {
        var recipes=Map.of("minecraft:oak_planks",new Materials.Recipe(4,Map.of("minecraft:oak_log",1)),
                "minecraft:chest",new Materials.Recipe(1,Map.of("minecraft:oak_planks",8)),
                "minecraft:cake",new Materials.Recipe(1,Map.of("minecraft:milk_bucket",3,"minecraft:egg",1,
                        "minecraft:sugar",2,"minecraft:wheat",3)));
        Json.write(FabricLoader.getInstance().getConfigDir().resolve("rsl/recipes.json"),recipes);
        var temporary=List.of(Json.obj("part","main","pos",new Pos(3,0,0),"id","minecraft:oak_planks"));
        var cake=Json.obj("part","main","pos",new Pos(2,0,0),"id","minecraft:chest",
                "inventory",List.of(Json.obj("slot",1,"id","minecraft:cake","count",1)));
        save(level,"craft",List.of(block(0,0,"oak_planks"),block(1,0,"oak_planks"),block(2,0,"chest")),
                List.of(),List.of(cake),Json.obj("temporary",temporary));
        operator.getInventory().setItem(0,new ItemStack(Items.OAK_PLANKS,1));
        var plan=command(operator,"plan craft 97 136 104 creative","PLANNED");
        var raw=plan.getAsJsonObject("raw");
        check(raw.getAsJsonObject("spare").get("minecraft:oak_planks").getAsInt()==2
                && raw.getAsJsonObject("required").get("minecraft:oak_log").getAsInt()==3
                && raw.getAsJsonObject("returns").get("minecraft:bucket").getAsInt()==3,"Wrong batch counts "+raw);
        var pages=new JsonArray();
        int page=1,more;
        do {
            var result=command(operator,"materials "+id(plan)+" "+page,"MATERIALS");
            pages.add(result);
            more=result.get("pages").getAsInt();
        } while(++page<=more);
        record("recipes",Json.obj("selected",recipes,"plan",plan,"pages",pages));
        operator.getInventory().setItem(0,ItemStack.EMPTY);
    }

    private void oldProfile() throws IOException {
        var active=BuildMod.profile(level);
        var catalog=active.snapshot().getAsJsonObject("catalog");
        var stack=catalog.getAsJsonObject("items").getAsJsonObject("minecraft:stone");
        stack.addProperty("maxStackSize",16);
        stack.getAsJsonObject("components").addProperty("minecraft:max_stack_size",16);
        var old=TargetProfile.capture(Json.GSON.fromJson(catalog,TargetProfile.Catalog.class));
        var meta=new JsonObject();
        Semantics.stamp(meta);
        var candidate=new Blueprint("prior-stack","prior-stack-source",old.id(),"SameSize",
                List.of(new Blueprint.Part("main","minecraft:overworld",Pos.ZERO,Pos.ZERO,Pos.ZERO,Pos.ZERO,Pos.ZERO)),
                List.of(block(0,0,"stone")),List.of(),List.of(),List.of(),meta);
        ProfileComparison.stamp(candidate,old);
        var path=FabricLoader.getInstance().getConfigDir().resolve("rsl/old-stack.rsbp");
        BlueprintIO.write(path,candidate);
        var preview=command(operator,"preview old-stack 97 137 97 creative","RECOMPILE_REQUIRED");
        var denied=command(operator,"plan old-stack 97 137 97 creative","RECOMPILE_REQUIRED");
        check(preview.get("conflicts").toString().contains("stone") && denied.get("conflicts").equals(preview.get("conflicts"))
                && level.getBlockState(new BlockPos(97,137,97)).isAir(),"Ignored changed material rule");
        record("profile",Json.obj("selectedItem","minecraft:stone","count",1,"oldLimit",16,
                "newLimit",active.maxStackSize("minecraft:stone"),"preview",preview,"plan",denied));
    }

    private void overlap() throws IOException {
        var a=Json.obj("name","left","part","main","id","minecraft:armor_stand",
                "pos",Json.obj("x",.45,"y",0,"z",.5),"nbt",Json.obj("yaw",0));
        var b=Json.obj("name","right","part","main","id","minecraft:armor_stand",
                "pos",Json.obj("x",.55,"y",0,"z",.5),"nbt",Json.obj("yaw",0));
        save(level,"overlap",List.of(),List.of(a,b),List.of(),new JsonObject());
        var plan=command(operator,"plan overlap 108 135 97 creative","PLANNED");
        var first=command(operator,"apply "+id(plan)+" 1","APPLIED");
        var row=first.getAsJsonArray("entities").get(0).getAsJsonObject().getAsJsonObject("actual");
        var reused=command(operator,"bind "+id(plan)+" 1 2 "+row.get("uuid").getAsString(),"CONFLICT");
        var wrong=net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getOptional(
                net.minecraft.resources.Identifier.parse("minecraft:armor_stand")).orElseThrow()
                .create(level,net.minecraft.world.entity.EntitySpawnReason.COMMAND);
        wrong.snapTo(108.55,135,97.5,80f,0);
        check(level.addFreshEntity(wrong),"Could not place foreign entity");
        var mismatch=command(operator,"bind "+id(plan)+" 1 2 "+wrong.getUUID(),"STATE");
        var observed=command(operator,"status "+id(plan),"READY");
        check(observed.getAsJsonObject("counts").get("MATCH").getAsInt()==1,"Counted the same entity twice");
        record("overlap",Json.obj("first",first,"duplicateBinding",reused,"otherYaw",wrong.getYRot(),
                "otherBinding",mismatch,"final",observed));
    }

    private void clearance() throws IOException {
        var origin=new BlockPos(97,124,102);
        var clearing=new Blueprint.Cell("main",Pos.ZERO,Blueprint.AIR,Map.of(),"must-clear",Map.of());
        var reserved=new Blueprint.Cell("main",new Pos(2,0,0),Blueprint.RESERVED,Map.of(),"path",Map.of());
        save(level,"room",List.of(clearing,reserved),List.of(),List.of(),new JsonObject());
        level.setBlockAndUpdate(origin,Blocks.DIRT.defaultBlockState());
        level.setBlockAndUpdate(origin.east(),Blocks.GOLD_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(origin.east(2),Blocks.BRICKS.defaultBlockState());
        var plan=command(operator,"plan room 97 124 102 creative","PLANNED");
        var denied=command(operator,"apply "+id(plan)+" 1 2","CLEAR_REQUIRED");
        command(operator,"clear "+id(plan)+" 1 1","REVISED");
        var old=command(operator,"apply "+id(plan)+" 1 2","STALE_REVISION");
        var cleared=command(operator,"apply "+id(plan)+" 2 1","APPLIED");
        var blocked=command(operator,"resume "+id(plan)+" 2","RESERVED");
        check(level.getBlockState(origin).isAir() && level.getBlockState(origin.east()).is(Blocks.GOLD_BLOCK)
                && level.getBlockState(origin.east(2)).is(Blocks.BRICKS),"Edited an undefined or reserved cell");
        save(level,"support",List.of(cell(0,0,"repeater",Map.of("facing","north","delay","3"))),List.of(),List.of(),new JsonObject());
        var need=command(operator,"plan support 99 124 104 creative","PLANNED");
        var refused=command(operator,"apply "+id(need)+" 1","NEEDS_SUPPORT");
        record("clearance",Json.obj("blocked",denied,"stale",old,"changed",cleared,"reserved",blocked,
                "undefined",level.getBlockState(origin.east()).toString(),"missingSupport",refused));
    }

    private void mine(ServerPlayer actor) throws IOException {
        miner=actor;
        miner.snapTo(108.5,120,106.5,180,0);
        var target=new BlockPos(108,120,104);
        for(int i=0;i<3;i++)level.setBlockAndUpdate(target.below().south(i),Blocks.STONE.defaultBlockState());
        save(level,"mine",List.of(block(0,0,"stone")),List.of(),List.of(),new JsonObject());
        var plan=command(actor,"plan mine 108 120 104 survival","PLANNED");
        var bag=miner.getInventory();
        bag.setItem(0,new ItemStack(Items.STONE));
        command(actor,"apply "+id(plan)+" 1","COMPLETE");
        bag.setItem(0,new ItemStack(Items.DIAMOND_PICKAXE));
        mineJournal=level.getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT)
                .resolve("rsl/build/"+id(plan)+"/ledger/0000000000000002.json");
        record("miningStart",command(actor,"undo "+id(plan)+" 1","MINING"));
    }

    private void access(ServerPlayer worker) throws IOException {
        var origin=new BlockPos(107,125,100);
        for(int dx=0;dx<=1;dx++) for(int dz=0;dz<=2;dz++)
            level.setBlockAndUpdate(origin.below().east(dx).south(dz),Blocks.STONE.defaultBlockState());
        save(level,"checksite",List.of(block(0,0,"stone"),block(1,0,"stone")),List.of(),List.of(),new JsonObject());
        worker.snapTo(107.5,125,102.5,180,0);
        worker.getInventory().setItem(0,new ItemStack(Items.STONE,2));
        var key=id(command(operator,"plan checksite 107 125 100 survival","PLANNED"))+" 1";
        var right=key+" "+worker.getUUID()+" build *";
        command(operator,"grant "+key+" "+worker.getUUID()+" view *","GRANTED");
        command(operator,"grant "+right,"GRANTED");
        command(worker,"apply "+key+" 1","APPLIED");
        var rows=new JsonObject();
        command(operator,"revoke "+right,"REVOKED");
        rows.add("revoked",command(worker,"resume "+key,"FORBIDDEN"));
        command(operator,"grant "+right,"GRANTED");
        var border=level.getWorldBorder();
        double original=border.getSize();
        try {
            border.setSize(216);
            var hidden=command(worker,"diff "+key.split(" ")[0],"DIFF");
            check(hidden.getAsJsonArray("cells").asList().stream().anyMatch(r->
                    r.getAsJsonObject().get("difference").getAsString().equals("UNKNOWN")),"Protected site visible");
            rows.add("hidden",hidden);
            rows.add("border",command(worker,"resume "+key,"UNAVAILABLE"));
        } finally {
            border.setSize(original);
        }
        level.setBlockAndUpdate(origin.east(),Blocks.DIRT.defaultBlockState());
        rows.add("changed",command(worker,"resume "+key,"SITE_CHANGED"));
        check(level.getBlockState(origin.east()).is(Blocks.DIRT),"Neighbour edit overwritten");
        level.setBlockAndUpdate(origin.east(),Blocks.AIR.defaultBlockState());
        worker.snapTo(97.5,125,102.5,180,0);
        rows.add("tooFar",command(worker,"resume "+key,"MOVE_CLOSER"));
        check(worker.getMainHandItem().getCount()==1 && level.getBlockState(origin.east()).isAir(),"Unauthorized debit");
        rows.addProperty("beforeResume",worker.getMainHandItem().getCount());
        worker.snapTo(107.5,125,102.5,180,0);
        rows.add("resumed",command(worker,"resume "+key,"COMPLETE"));
        check(worker.getMainHandItem().isEmpty() && level.getBlockState(origin.east()).is(Blocks.STONE),"No resumed placement");
        rows.addProperty("afterResume",worker.getMainHandItem().getCount());
        record("access",rows);
    }

    private void configuration(ServerPlayer worker) throws IOException {
        var at=new BlockPos(105,128,100);
        level.setBlockAndUpdate(at,Blocks.BARREL.defaultBlockState());
        var data=Json.obj("part","main","pos",Pos.ZERO,"id","minecraft:barrel",
                "nbt",Json.obj("CustomName","Workshop"));
        save(level,"marked",List.of(block(0,0,"barrel")),List.of(),List.of(data),new JsonObject());
        var before=command(operator,"plan marked 105 128 100 creative","PLANNED");
        var page=command(operator,"diff "+id(before),"DIFF");
        check(before.getAsJsonObject("counts").has("CONFIGURATION")
                && page.getAsJsonArray("cells").get(0).getAsJsonObject().getAsJsonObject("actual")
                .get("configurationMismatch").getAsBoolean(),"Hidden container setting");
        var empty=at.east();
        level.setBlockAndUpdate(empty.below(),Blocks.STONE.defaultBlockState());
        worker.snapTo(106.5,128,102.5,180,0);
        worker.getInventory().setItem(0,new ItemStack(Items.BARREL));
        var plan=command(worker,"plan marked 106 128 100 survival","PLANNED");
        var blocked=command(worker,"apply "+id(plan)+" 1","UNOBTAINABLE");
        check(worker.getMainHandItem().is(Items.BARREL) && level.getBlockState(empty).isAir(),
                "Spent material on a configuration unavailable in survival");
        record("configuration",Json.obj("plan",before,"diff",page,"newBarrel",blocked,
                "actualAfter",level.getBlockState(empty).toString(),"remaining",worker.getMainHandItem().getCount()));
        worker.getInventory().setItem(0,ItemStack.EMPTY);
    }

    private void chunkPlan() throws IOException {
        level.setChunkForced(51,6,true);
        level.getChunk(51,6);
        level.getChunk(52,6);
        save(level,"across",List.of(block(0,0,"stone"),cell(1,0,"wall_torch",Map.of("facing","east"))),
                List.of(),List.of(),new JsonObject());
        remote=id(command(operator,"plan across 831 142 100 creative","PLANNED"));
        var batch=command(operator,"apply "+remote+" 1 1","APPLIED");
        check(level.getBlockState(base).is(Blocks.STONE) && level.getBlockState(base.east()).isAir(),"Missing prerequisite");
        record("chunkStart",batch);
        level.setChunkForced(51,6,false);
    }

    boolean recheckChunks() throws IOException {
        if(level.isLoaded(base)) return false;
        level.getChunk(52,6);
        check(level.isLoaded(base.east()) && !level.isLoaded(base),"Prerequisite still loaded");
        var result=command(operator,"resume "+remote+" 1","UNAVAILABLE");
        check(level.getBlockState(base.east()).isAir() && !level.isLoaded(base),"Auto-loaded a missing support");
        record("chunkUnloaded",Json.obj("prerequisiteLoaded",level.isLoaded(base),
                "targetLoaded",level.isLoaded(base.east()),"result",result));
        level.getChunk(51,6);
        var after=command(operator,"resume "+remote+" 1","COMPLETE");
        check(level.getBlockState(base.east()).is(Blocks.WALL_TORCH),"Support not rechecked");
        record("chunkResumed",after);
        return true;
    }

    void begin(ServerPlayer actor) throws Exception {
        mounted();
        legacySlots();
        filter();
        oldProfile();
        overlap();
        clearance();
        recipes();
        configuration(actor);
        access(actor);
        mine(actor);
        chunkPlan();
    }
    void readback() throws IOException {
        var mined=Json.read(mineJournal);
        record("mined",mined);
        check(mined.get("decision").getAsString().equals("SKIP") && miner.getMainHandItem().getDamageValue()==1
                && mined.getAsJsonObject("inventory").getAsJsonObject("recovery").get("afterDrops").toString().contains("cobblestone"),
                "Missing tool cost or observed drops");
        for (var p:meters) {
            var comparator=(ComparatorBlockEntity)level.getBlockEntity(p);
            int power=comparator.getOutputSignal();
            int count=((Container)level.getBlockEntity(p.west())).getItem(12).getCount();
            record("keepSignal",Json.obj("at",pos(p),"power",power,"diamonds",count));
            check(power==1 && count==64,"Missing kept stack or comparator signal "+power+" / "+count);
        }
        for (var p:filters) {
            int count=((Container)level.getBlockEntity(p)).getItem(0).getCount();
            boolean drained=!((Container)level.getBlockEntity(p.below())).isEmpty();
            record("filter"+p.getX(),Json.obj("at",pos(p),"count",count,"drained",drained));
            check(count==41 && !drained,"Leaking sorter "+p);
        }
    }
}
