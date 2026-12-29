package dev.rsl.build;

import com.google.gson.*;
import dev.rsl.core.*;
import dev.rsl.profile.ProfileComparison;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.*;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.util.*;
import static dev.rsl.build.ConstructionProbe.*;

/** Inspect grouped costs and part-specific change pages before two builders start their respective batches. */
final class CrewReview {
    private static void check(boolean ok,String message) {
        if(!ok) throw new IllegalStateException(message);
    }
    private static Blueprint.Cell cell(String part,int x,int y,String id,Map<String,String> state) {
        return new Blueprint.Cell(part,new Pos(x,y,0),"minecraft:"+id,state,"wing",Map.of());
    }

    static JsonObject run(ServerLevel level,ServerPlayer owner) throws IOException {
        var worker=player(level,new UUID(22110,4),"RslFieldD",new BlockPos(102,150,102),true);
        var parts=new ArrayList<Blueprint.Part>();
        var cells=new ArrayList<Blueprint.Cell>();
        var entities=new ArrayList<JsonObject>();
        var containers=new ArrayList<JsonObject>();
        var temporary=new ArrayList<JsonObject>();
        var high=new Pos(4,2,0);
        for(String part:List.of("oak","ash")) {
            parts.add(new Blueprint.Part(part,"minecraft:overworld",Pos.ZERO,Pos.ZERO,high,Pos.ZERO,high));
            for(int x:List.of(0,1,4))cells.add(cell(part,x,0,"stone",Map.of()));
            for(int x:List.of(0,1))cells.add(cell(part,x,1,"red_bed",Map.of("facing","east","part",x==0?"foot":"head")));
            cells.add(cell(part,2,0,"barrel",Map.of()));
            containers.add(Json.obj("part",part,"pos",new Pos(2,0,0),"id","minecraft:barrel",
                    "inventory",List.of(Json.obj("slot",4,"id","minecraft:slime_ball","count",16))));
            temporary.add(Json.obj("part",part,"pos",new Pos(3,0,0),"id","minecraft:glass"));
            entities.add(Json.obj("part",part,"name",part+".stand","id","minecraft:armor_stand",
                    "pos",Json.obj("x",4.5,"y",1,"z",.5)));
            var start=new BlockPos(part.equals("oak")?97:106,151,100);
            level.setBlockAndUpdate(start,Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(start.east(2),Blocks.BARREL.defaultBlockState());
            ((Container)level.getBlockEntity(start.east(2))).setItem(4,new ItemStack(Items.SLIME_BALL,2));
        }
        var meta=Json.obj("temporary",temporary);
        Semantics.stamp(meta);
        var profile=BuildMod.profile(level);
        var bp=new Blueprint("crew-separate","team-quarters",profile.id(),"Quarters",parts,cells,List.of(),entities,containers,meta);
        ProfileComparison.stamp(bp,profile);
        BlueprintIO.write(FabricLoader.getInstance().getConfigDir().resolve("rsl/crew.rsbp"),bp);
        var original=command(owner,"plan crew - - - creative oak=97,151,100 ash=106,151,100","PLANNED");
        var key=original.get("deploymentId").getAsString();
        command(worker,"status "+key,"FORBIDDEN");
        for(var right:List.of("view","build"))
            command(owner,"grant "+key+" 1 "+worker.getUUID()+" "+right+" ash","GRANTED");
        var visible=command(worker,"status "+key,"READY");
        var pages=new JsonArray();
        var sections=new HashSet<String>();
        int page=1,total;
        do {
            var rows=command(worker,"changes "+key+" "+page,"CHANGES");
            pages.add(rows);
            total=rows.get("pages").getAsInt();
            for(var e:rows.getAsJsonArray("entries")) {
                var entry=e.getAsJsonObject();
                sections.add(entry.get("section").getAsString());
                check(entry.getAsJsonObject("row").get("part").getAsString().equals("ash"),"Unshared part in edits");
            }
        } while(++page<=total);
        check(sections.containsAll(Set.of("changes","entities","initialLoad")),"Missing change categories");
        var bill=new TreeMap<String,Integer>();
        for(var element:visible.getAsJsonArray("materials")) {
            var row=element.getAsJsonObject();
            var line=row.getAsJsonObject("line");
            check(line.get("part").getAsString().equals("ash"),"Unshared part in materials");
            bill.merge(line.get("id").getAsString(),row.get("needed").getAsInt(),Integer::sum);
        }
        check(bill.equals(Map.of("minecraft:stone",2,"minecraft:red_bed",1,"minecraft:armor_stand",1,
                "minecraft:slime_ball",14,"minecraft:glass",1)),"Mixed group costs "+bill);
        var first=command(worker,"apply "+key+" 1 2","APPLIED");
        var partial=command(worker,"resume "+key+" 1 16","PART_COMPLETE");
        var still=command(owner,"status "+key,"READY");
        check(level.getBlockState(new BlockPos(98,151,100)).isAir()
                && !still.getAsJsonArray("diff").isEmpty(),"Owner's wing built without the owner");
        var done=command(owner,"resume "+key+" 1 16","COMPLETE");
        check(done.getAsJsonArray("entities").size()==2 && done.getAsJsonArray("diff").isEmpty(),
                "Missing final entity or site check");
        var bed=dev.rsl.engine.NativeBlocks.decode("minecraft:red_bed",Map.of()).getBlock();
        for(int start:List.of(97,106)) {
            var p=new BlockPos(start,151,100);
            check(level.getBlockState(p.above()).is(bed) && level.getBlockState(p.above().east()).is(bed)
                    && level.getBlockState(p.east(3)).isAir()
                    && ((Container)level.getBlockEntity(p.east(2))).getItem(4).getCount()==16,"Wrong final load at "+p);
        }
        return Json.obj("ownerPlan",original,"shared",visible,"workerPages",pages,"workerMaterials",bill,
                "firstBatch",first,"scopeComplete",partial,"beforeOwner",still,"whole",done,
                "survival",mixed(level));
    }

    private static JsonObject mixed(ServerLevel level) throws IOException {
        var start=new BlockPos(101,157,105);
        var actor=player(level,new UUID(22110,5),"RslFieldE",start.east(2).south(2),false);
        for (int x=0;x<5;x++) level.setBlockAndUpdate(start.east(x).below(),Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(start.east(2),Blocks.BARREL.defaultBlockState());
        level.setBlockAndUpdate(start.east(2).south(3),Blocks.BARREL.defaultBlockState());
        var target=(Container)level.getBlockEntity(start.east(2));
        var supply=(Container)level.getBlockEntity(start.east(2).south(3));
        target.setItem(4,new ItemStack(Items.SLIME_BALL,2));
        supply.setItem(5,new ItemStack(Items.SLIME_BALL,7));
        var bag=actor.getInventory();
        var bed=dev.rsl.engine.NativeBlocks.decode("minecraft:red_bed",Map.of()).getBlock();
        bag.setItem(0,new ItemStack(Items.ARMOR_STAND));
        bag.setItem(1,new ItemStack(Items.SLIME_BALL,4));
        bag.setItem(2,new ItemStack(Items.SLIME_BALL,3));
        bag.setItem(3,new ItemStack(bed.asItem()));
        bag.setItem(4,new ItemStack(Blocks.SLIME_BLOCK.asItem()));
        var cells=List.of(cell("wing",0,0,"red_bed",Map.of("facing","east","part","foot")),
                cell("wing",1,0,"red_bed",Map.of("facing","east","part","head")),cell("wing",2,0,"barrel",Map.of()));
        var limit=new Pos(4,1,0);
        var profile=BuildMod.profile(level);
        var meta=Json.obj("temporary",List.of(Json.obj("part","wing","pos",new Pos(3,0,0),"id","minecraft:slime_block")));
        Semantics.stamp(meta);
        var container=Json.obj("part","wing","pos",new Pos(2,0,0),"id","minecraft:barrel",
                "inventory",List.of(Json.obj("slot",4,"id","minecraft:slime_ball","count",16)));
        var entity=Json.obj("part","wing","name","wing.post","id","minecraft:armor_stand",
                "pos",Json.obj("x",4.5,"y",0,"z",.5));
        var part=new Blueprint.Part("wing","minecraft:overworld",Pos.ZERO,Pos.ZERO,limit,Pos.ZERO,limit);
        var bp=new Blueprint("mixed-budget","mixed-budget-build",profile.id(),"Supply",List.of(part),cells,
                List.of(),List.of(entity),List.of(container),meta);
        ProfileComparison.stamp(bp,profile);
        BlueprintIO.write(FabricLoader.getInstance().getConfigDir().resolve("rsl/mixed.rsbp"),bp);
        var original=command(actor,"plan mixed 101 157 105 survival","PLANNED");
        var key=original.get("deploymentId").getAsString();
        command(actor,"supply "+key+" 1 103 157 108","REVISED");
        var bill=command(actor,"materials "+key+" 1","MATERIALS");
        var demand=new TreeMap<String,Integer>();
        for (var row:bill.getAsJsonArray("entries")) {
            var line=row.getAsJsonObject().getAsJsonObject("row");
            check(line.get("shortage").getAsInt()==0,"Unexpected shortage "+line);
            demand.merge(line.getAsJsonObject("line").get("id").getAsString(),line.get("needed").getAsInt(),Integer::sum);
        }
        check(demand.equals(Map.of("minecraft:red_bed",1,"minecraft:armor_stand",1,"minecraft:slime_ball",14,
                "minecraft:slime_block",1)),"Wrong survival demand "+demand);
        var step=original.getAsJsonArray("entities").get(0).getAsJsonObject().get("step").getAsInt();
        var support=start.east(4).below();
        var hit=new BlockHitResult(Vec3.atCenterOf(support).add(0,.5,0),Direction.UP,support,false);
        actor.gameMode.useItemOn(actor,level,actor.getMainHandItem(),InteractionHand.MAIN_HAND,hit);
        var details=command(actor,"inspect "+key+" "+step,"DETAIL");
        var uuid=details.getAsJsonObject("actual").getAsJsonArray("unbound").get(0).getAsString();
        command(actor,"bind "+key+" 2 "+step+" "+uuid,"REVISED");
        var first=command(actor,"apply "+key+" 3 1","APPLIED");
        check(level.getBlockState(start.east(3)).is(Blocks.SLIME_BLOCK),"Missing temporary brace");
        var done=command(actor,"resume "+key+" 3 8","COMPLETE");
        check(target.getItem(4).getCount()==16 && supply.isEmpty() && bag.isEmpty()
                && level.getBlockState(start).is(bed) && level.getBlockState(start.east()).is(bed)
                && level.getBlockState(start.east(3)).isAir(),"Consumption does not match the materials page");
        return Json.obj("bill",bill,"expected",demand,"entity",uuid,"firstBatch",first,"complete",done,
                "initial",2,"fromInventory",List.of(4,3),"fromSupply",7,"final",target.getItem(4).getCount(),
                "supplyEmpty",supply.isEmpty(),"inventoryEmpty",bag.isEmpty(),"temporaryRemoved",true);
    }
}

