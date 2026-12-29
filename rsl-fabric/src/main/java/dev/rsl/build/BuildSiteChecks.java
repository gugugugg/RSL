package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileComparison;
import dev.rsl.profile.TargetProfile;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.entity.*;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

final class BuildSiteChecks {
    private static void expect(boolean ok,String message) throws IOException {
        if (!ok) throw new IOException(message);
    }
    private static Blueprint.Cell cell(int x,String block) {
        return new Blueprint.Cell("main",new Pos(x,0,0),block,Map.of(),"fixture",Map.of());
    }
    static void save(ServerLevel level,String id,List<Blueprint.Cell> cells,List<JsonObject> entities,
                             List<JsonObject> blocks,JsonObject metadata) throws IOException {
        var high = new Pos(4,1,0);
        var part = new Blueprint.Part("main","minecraft:overworld",Pos.ZERO,Pos.ZERO,high,Pos.ZERO,high);
        Semantics.stamp(metadata);
        var bp = new Blueprint(id,"a07-site",BuildMod.profile(level).id(),"BuildSite",List.of(part),cells,List.of(),entities,blocks,metadata);
        ProfileComparison.stamp(bp,BuildMod.profile(level));
        BlueprintIO.write(FabricLoader.getInstance().getConfigDir().resolve("rsl/"+id+".rsbp"),bp);
    }

    static void test(ServerLevel level, ServerPlayer actor, Path out) throws Exception {
        var record = new JsonObject();
        actor.snapTo(104.5,120,100.5,180,0);
        var shelf = new BlockPos(104,120,98);
        level.setBlockAndUpdate(shelf,Blocks.CHEST.defaultBlockState());
        var c = (Container)level.getBlockEntity(shelf);
        c.setItem(0,new ItemStack(Items.SLIME_BALL,8));
        actor.getInventory().setItem(0,new ItemStack(Items.SLIME_BALL,8));
        var want = Json.obj("slot",0,"id","minecraft:slime_ball","count",16,"components",new JsonObject());
        var box = Json.obj("part","main","pos",Pos.ZERO,"id","minecraft:chest","inventory",List.of(want));
        save(level,"loaded",List.of(cell(0,"minecraft:chest")),List.of(),List.of(box),new JsonObject());
        // Sixteen is legal under both limits. Reusing the old candidate would still skip a rule change.
        var root=level.getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("rsl/build");
        var catalog=Json.read(root.resolve("profile.json")).getAsJsonObject("catalog");
        var item=catalog.getAsJsonObject("items").getAsJsonObject("minecraft:slime_ball");
        item.addProperty("maxStackSize",29);
        item.getAsJsonObject("components").addProperty("minecraft:max_stack_size",29);
        var original=TargetProfile.capture(Json.GSON.fromJson(catalog,TargetProfile.Catalog.class));
        var library=FabricLoader.getInstance().getConfigDir().resolve("rsl");
        var loaded=BlueprintIO.read(library.resolve("loaded.rsbp"));
        var prior=new Blueprint(Json.id("candidate"),loaded.designId(),original.id(),loaded.name(),loaded.parts(),
                loaded.cells(),loaded.ports(),loaded.entities(),loaded.blockEntities(),loaded.metadata().deepCopy());
        ProfileComparison.stamp(prior,original);
        BlueprintIO.write(library.resolve("prior-stock.rsbp"),prior);
        var stale=BuildMod.execute(actor,"plan prior-stock 104 120 98 survival",prior.candidateId());
        record.add("profileChange",stale);
        expect("RECOMPILE_REQUIRED".equals(stale.get("status").getAsString()) && !stale.has("deploymentId")
                && c.getItem(0).getCount()==8 && actor.getInventory().countItem(Items.SLIME_BALL)==8,
                "Profile change accepted an old placement "+stale);
        var plan = BuildMod.execute(actor,"plan loaded 104 120 98 survival");
        record.add("slotPlan",plan);
        String cid = plan.get("placementId").getAsString();
        var result = BuildMod.execute(actor,"apply "+cid+" 1 2");
        record.add("slotResult",result);
        Json.write(out.resolve("site.json"),record);
        expect(result.get("status").getAsString().equals("COMPLETE") && c.getItem(0).getCount()==16
                && actor.getInventory().getItem(0).isEmpty(),"Initial loading mismatch: "+result);
        c.setItem(0,new ItemStack(Items.GOLD_INGOT,1));
        var occupied = BuildMod.execute(actor,"plan loaded 104 120 98 survival");
        var move = occupied.getAsJsonArray("migrations").get(0).getAsJsonObject();
        expect(move.get("item").getAsString().equals("minecraft:gold_ingot") && move.get("count").getAsInt()==1
                && move.get("destination").getAsString().startsWith("backpack["),"No proposed destination for displaced gold");
        record.add("migration",move);
        var blocked = BuildMod.execute(actor,"apply "+occupied.get("placementId").getAsString()+" 1 2");
        expect(blocked.get("status").getAsString().equals("MIGRATE") && c.getItem(0).is(Items.GOLD_INGOT),
                "Overwrote an existing item: "+blocked);
        record.add("otherItemPreserved",blocked);
        var anchors = Json.obj("",Json.obj("named",Json.obj("corner",new Pos(2,0,0))));
        save(level,"anchor",List.of(cell(2,"minecraft:stone")),List.of(),List.of(),Json.obj("anchors",anchors));
        var corner = BuildMod.execute(actor,"preview anchor 105 120 98 survival +Y -X X @corner");
        expect(corner.getAsJsonObject("next").get("world").equals(Json.GSON.toJsonTree(new Pos(105,120,98))),
                "Named anchor not at its target");
        record.add("namedAnchor",corner);
        save(level,"reserve",List.of(cell(0,Blueprint.RESERVED)),List.of(),List.of(),new JsonObject());
        var reserve = BuildMod.execute(actor,"plan reserve 104 120 98 survival");
        var denied = BuildMod.execute(actor,"apply "+reserve.get("placementId").getAsString()+" 1");
        expect(denied.get("status").getAsString().equals("RESERVED"),"Reserve conflict did not stop the operation");
        record.add("reserved",denied);
        var entity = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE
                .getOptional(net.minecraft.resources.Identifier.parse("minecraft:armor_stand")).orElseThrow()
                .create(level,EntitySpawnReason.COMMAND);
        entity.snapTo(106.5,120,98.5);
        expect(level.addFreshEntity(entity),"Could not add the entity fixture");
        record.add("entityFixture",Json.obj("point",entity.position().toString(),"type",entity.getType().toString(),
                "alive",entity.isAlive(),"bounds",entity.getBoundingBox().toString()));
        var request = Json.obj("part","main","id","minecraft:armor_stand","pos",Json.obj("x",0.5,"y",0,"z",0.5));
        save(level,"actors",List.of(),List.of(request,request),List.of(),new JsonObject());
        var bindings = BuildMod.execute(actor,"plan actors 106 120 98 survival");
        String eid = bindings.get("placementId").getAsString();
        var one = BuildMod.execute(actor,"bind "+eid+" 1 1 "+entity.getUUID());
        var duplicate = BuildMod.execute(actor,"bind "+eid+" 2 2 "+entity.getUUID());
        var observed = BuildMod.execute(actor,"status "+eid);
        record.add("binding",one);
        record.add("duplicateBinding",duplicate);
        record.add("entityCount",observed);
        Json.write(out.resolve("site.json"),record);
        expect(one.get("status").getAsString().equals("REVISED"),"Entity not bound: "+one);
        expect(duplicate.get("status").getAsString().equals("CONFLICT") &&
                observed.getAsJsonObject("counts").get("MATCH").getAsInt()==1,"Entity was counted twice");
        save(level,"risky",List.of(cell(0,"minecraft:piston")),List.of(),List.of(),new JsonObject());
        var risk = BuildMod.execute(actor,"plan risky 105 120 98 survival");
        var stop = BuildMod.execute(actor,"apply "+risk.get("placementId").getAsString()+" 1");
        expect(stop.get("status").getAsString().equals("REHEARSE") && level.getBlockState(shelf.east()).isAir(),
                "Unrehearsed mechanism was not stopped "+stop);
        record.add("risk",stop);
        var temp = Json.obj("part","main","pos",new Pos(1,0,0),"id","minecraft:stone");
        save(level,"temp",List.of(cell(0,"minecraft:stone")),List.of(),List.of(),Json.obj("temporary",List.of(temp)));
        actor.getInventory().setItem(0,new ItemStack(Items.STONE,1));
        var temps = BuildMod.execute(actor,"plan temp 105 120 98 survival");
        var materials = temps.getAsJsonArray("materials");
        expect(materials.size()==2 && materials.get(0).getAsJsonObject().get("shortage").getAsInt()==0
                && materials.get(1).getAsJsonObject().get("shortage").getAsInt()==1,"Temporary material double count");
        record.add("temporary",temps);
        level.setBlockAndUpdate(shelf.offset(3,0,0),Blocks.STONE.defaultBlockState());
        var south = dev.rsl.engine.NativeBlocks.decode("minecraft:repeater",Map.of("facing","south"));
        level.setBlockAndUpdate(shelf.offset(4,0,0),south);
        save(level,"compare",List.of(cell(0,"minecraft:stone"),cell(1,"minecraft:stone"),
                cell(3,"minecraft:stone"),cell(4,"minecraft:repeater")),List.of(),List.of(),new JsonObject());
        var base = BuildMod.execute(actor,"plan compare 104 120 98 survival");
        var page = BuildMod.execute(actor,"diff "+base.get("placementId").getAsString()+" 1");
        var states = new HashSet<String>();
        page.getAsJsonArray("cells").forEach(cell -> states.add(cell.getAsJsonObject().get("difference").getAsString()));
        expect(states.equals(Set.of("OCCUPIED","MISSING","MATCH","STATE_DIFFERENT")),"Incorrect difference map: "+page);
        record.add("page",page);
        level.setBlockAndUpdate(shelf.offset(4,0,0),Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(shelf.offset(3,0,0),Blocks.AIR.defaultBlockState());
        var door = new Blueprint.Cell("main",new Pos(0,1,0),"minecraft:oak_door",Map.of("half","upper"),"door",Map.of());
        save(level,"door",List.of(cell(0,"minecraft:oak_door"),door),List.of(),List.of(),new JsonObject());
        var preview = BuildMod.execute(actor,"preview door 105 120 98 survival");
        var parts = preview.getAsJsonArray("materials");
        expect(parts.size()==1 && parts.get(0).getAsJsonObject().get("needed").getAsInt()==1,
                "Double height counted more than once: "+preview);
        record.add("oneDoor",preview);
        var selected = Map.of("minecraft:stick",new Materials.Recipe(4,Map.of("minecraft:oak_planks",2)),
                "minecraft:cake",new Materials.Recipe(1,Map.of("minecraft:milk_bucket",3)));
        var requested = List.of(new Materials.Quantity(new Materials.Line("main",BuildPlan.Kind.BLOCK,"minecraft:stick"),3,0,3),
                new Materials.Quantity(new Materials.Line("annex",BuildPlan.Kind.TEMP,"minecraft:stick"),2,0,2),
                new Materials.Quantity(new Materials.Line("annex",BuildPlan.Kind.SLOT,"minecraft:cake"),1,0,1));
        var profile = dev.rsl.profile.TargetProfile.read(level.getServer().getWorldPath(
                net.minecraft.world.level.storage.LevelResource.ROOT).resolve("rsl/build/profile.json"));
        var raw = Materials.expand(requested,selected,profile);
        expect(raw.spare().get("minecraft:stick")==3 && raw.required().get("minecraft:oak_planks")==4
                && raw.returns().get("minecraft:bucket")==3,"Wrong crafting balance "+raw);
        record.add("crafting",Json.obj("selected",selected,"requested",requested,"raw",raw));
        record.addProperty("status","PASS");
        Json.write(out.resolve("site.json"),record);
    }
}
