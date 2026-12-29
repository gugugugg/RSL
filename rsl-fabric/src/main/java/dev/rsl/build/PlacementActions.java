package dev.rsl.build;

import com.google.gson.JsonObject;
import dev.rsl.build.BuildPlan.*;
import dev.rsl.core.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.*;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.BlockHitResult;

import java.util.*;

import static dev.rsl.build.BuildSession.require;
import static dev.rsl.engine.NativeBlocks.*;

final class PlacementActions {
    record Action(JsonObject target, Stock stock, int spend, Runnable execute) {}
    private final WorldSite site;
    private final BuildSession session;
    private final ServerPlayer player;
    private final ServerLevel level;

    PlacementActions(BuildSession session) {
        this.session = session;
        site = session.site;
        player = session.player;
        level = site.level;
    }

    Action prepare(Step s, JsonObject before) {
        if (s.kind() == Kind.ENTITY) return spawn(s);
        if (s.kind() == Kind.SLOT) return fill(s,before);
        if (s.kind() == Kind.CLEAR || s.kind() == Kind.REMOVE_TEMP)
            return new Action(WorldSite.block(Blocks.AIR.defaultBlockState()),null,0,
                    () -> level.setBlockAndUpdate(blockPos(s.pos()),Blocks.AIR.defaultBlockState()));
        BlockState target = decode(s.block(),s.state());
        require(s.partner() != null || target.canSurvive(level,blockPos(s.pos())),"NEEDS_SUPPORT",s.location());
        var expected = WorldSite.block(target);
        if (adjustable(s)) return new Action(expected,null,0,() -> adjust(s));
        if (session.creative()) return new Action(expected,null,0,() -> install(s,target));
        require(s.cost() > 0 && s.item() != null, "UNOBTAINABLE",s.block());
        if (s.data().has("blockEntity")) {
            var wanted=s.data().getAsJsonObject("blockEntity");
            if (wanted.has("nbt") && !wanted.getAsJsonObject("nbt").isEmpty()) {
                var fresh=target.getBlock() instanceof EntityBlock type ? type.newBlockEntity(blockPos(s.pos()),target) : null;
                require(fresh!=null && WorldSite.nbtMatches(wanted,fresh.saveWithoutMetadata(level.registryAccess())),
                        "UNOBTAINABLE","Prepare the configured block in survival, then refresh "+s.location());
            }
        }
        var stock = Stock.find(site,s,s.cost());
        var hit = site.face(s,false);
        require(hit != null,"MOVE_CLOSER","No visible supporting face at " + s.location());
        return new Action(expected,stock,s.cost(),() -> stock.inHand(() -> place(s,hit)));
    }

    boolean adjustable(Step s) {
        if (!List.of("minecraft:lever","minecraft:repeater","minecraft:comparator").contains(s.block())) return false;
        var target=decode(s.block(),s.state());
        var live=level.getBlockState(blockPos(s.pos()));
        return live.is(target.getBlock()) && compatible(live,target,s);
    }

    private void adjust(Step step) {
        adjust(step,WorldSite.block(decode(step.block(),step.state())));
    }
    private void adjust(Step step,JsonObject target) {
        if (!adjustable(step)) return;
        boolean shift=player.isShiftKeyDown();
        try {
            player.setShiftKeyDown(false);
            int period=step.block().equals("minecraft:repeater")?4:2;
            for (int i=1;i<period;i++) {
                var current=level.getBlockState(blockPos(step.pos()));
                if (WorldSite.block(current).equals(target)) return;
                var front=site.face(step,true);
                require(front!=null,"MOVE_CLOSER","Cannot reach the adjustment surface");
                player.gameMode.useItemOn(player,level,player.getMainHandItem(),InteractionHand.MAIN_HAND,front);
            }
        } finally { player.setShiftKeyDown(shift); }
    }

    void fulfilPaid(Step s,BuildLedger.Intent intent) {
        // Only reached after both original snapshots and the complete debit have been reconciled.
        if (s.kind()==Kind.SLOT) {
            require(site.face(s,true)!=null,"MOVE_CLOSER","Container must be visible");
            var dst=site.container(s.pos());
            var stack=site.decodeStack(intent.expected().getAsJsonObject("stack"));
            require(dst!=null && dst.canPlaceItem(s.slot(),stack) && stack.getCount()<=dst.getMaxStackSize(stack),
                    "UNAVAILABLE","Destination no longer accepts this stack");
            if (s.block().equals("minecraft:hopper")) require(site.locked(s),"LOCK_HOPPER",s.location());
            dst.setItem(s.slot(),stack);
            dst.setChanged();
            return;
        }
        var hit=site.face(s,false);
        require(s.physical() && hit!=null,"MOVE_CLOSER",s.location());
        var bag=player.getInventory();
        int selected=bag.getSelectedSlot();
        var original=bag.getItem(selected);
        var paid=site.decodeStack(intent.inventory().getAsJsonObject("stack")).copyWithCount(s.cost());
        try {
            bag.setItem(selected,paid);
            place(s,hit);
        } finally {
            bag.setItem(selected,original);
            bag.setChanged();
            player.inventoryMenu.broadcastChanges();
        }
    }

    private void install(Step s, BlockState state) {
        BlockPos p = blockPos(s.pos());
        if (state.is(Blocks.REDSTONE_WIRE)) {
            state = state.setValue(RedstoneWireBlock.NORTH,RedstoneSide.SIDE)
                    .setValue(RedstoneWireBlock.EAST,RedstoneSide.SIDE)
                    .setValue(RedstoneWireBlock.SOUTH,RedstoneSide.SIDE)
                    .setValue(RedstoneWireBlock.WEST,RedstoneSide.SIDE);
        }
        if (s.partner() != null) {
            var mate = session.partner(s);
            int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            level.setBlock(p,state,flags);
            var other = blockPos(mate.pos());
            level.setBlock(other,decode(mate.block(),mate.state()),flags);
            level.updateNeighborsAt(other,level.getBlockState(other).getBlock());
            level.updateNeighborsAt(p,state.getBlock());
        } else level.setBlockAndUpdate(p,state);
        // A diode placed beside an already active input schedules its first read in setPlacedBy.
        if (state.getBlock() instanceof DiodeBlock diode)
            diode.setPlacedBy(level,p,state,player,new ItemStack(diode));
        if (state.is(Blocks.REDSTONE_WIRE))
            level.setBlockAndUpdate(p,Block.updateFromNeighbourShapes(level.getBlockState(p),level,p));
        if (s.data().has("blockEntity")) {
            var node = s.data().getAsJsonObject("blockEntity");
            var be = level.getBlockEntity(p);
            require(be != null, "UNOBTAINABLE","Missing block entity " + s.location());
            if (node.has("nbt") && !node.getAsJsonObject("nbt").isEmpty()) {
                var config = WorldSite.nbt(node);
                require(!config.contains("Items") && !config.contains("LootTable"),"MIGRATE","Use explicit inventory slots");
                var merged = be.saveWithoutMetadata(level.registryAccess()).merge(config);
                be.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING,level.registryAccess(),merged));
                be.setChanged();
                level.sendBlockUpdated(p,state,state,Block.UPDATE_CLIENTS);
            }
        }
    }

    private void place(Step step, BlockHitResult hit) {
        var at = blockPos(step.pos());
        var hand = InteractionHand.MAIN_HAND;
        var item = player.getMainHandItem();
        require(step.fluid() || item.getItem() instanceof BlockItem,"UNOBTAINABLE","Select a placeable block");
        require(player.mayUseItemAt(at,hit.getDirection(),item),"FORBIDDEN",step.location());
        var target = decode(step.block(),step.state());
        float yaw = player.getYRot();
        float head = player.getYHeadRot();
        float pitch = player.getXRot();
        boolean shift = player.isShiftKeyDown();
        try {
            player.setShiftKeyDown(true);
            if (step.fluid()) {
                var ray=hit.getLocation().subtract(player.getEyePosition());
                player.setYRot((float)Math.toDegrees(Math.atan2(-ray.x,ray.z)));
                player.setYHeadRot(player.getYRot());
                player.setXRot((float)-Math.toDegrees(Math.atan2(ray.y,ray.horizontalDistance())));
                player.gameMode.useItem(player,level,item,hand);
                return;
            }
            var block = ((BlockItem)item.getItem()).getBlock();
            boolean matched = false;
            // Six-way placement reads the viewing direction (head), while horizontal blocks read body yaw.
            for (int direction = 0; direction < 6; direction++) {
                player.setYRot(direction < 4 ? direction * 90f : yaw);
                player.setYHeadRot(player.getYRot());
                player.setXRot(direction < 4 ? 0 : direction == 4 ? -90 : 90);
                var context = new BlockPlaceContext(player,hand,item,hit);
                require(context.getClickedPos().equals(at) && context.canPlace(),"BLOCKED",step.location());
                BlockState predicted = block.getStateForPlacement(context);
                if (predicted != null && predicted.is(target.getBlock()) && compatible(predicted,target,step)) {
                    matched = true;
                    break;
                }
            }
            require(matched,"UNOBTAINABLE","Placement face or orientation cannot produce " + target);
            for (int i = 0; i < step.cost(); i++) {
                BlockHitResult use = i == 0 ? hit : site.face(step,true);
                require(use != null,"MOVE_CLOSER","Lost placement face");
                var context = new BlockPlaceContext(player,hand,player.getMainHandItem(),use);
                require(context.getClickedPos().equals(at), "BLOCKED",step.location());
                player.gameMode.useItemOn(player,level,player.getMainHandItem(),hand,use);
                if (!level.getBlockState(at).is(target.getBlock())) return;
            }
            adjust(step);
        } finally {
            player.setYRot(yaw);
            player.setYHeadRot(head);
            player.setXRot(pitch);
            player.setShiftKeyDown(shift);
        }
    }

    private static boolean compatible(BlockState proposed, BlockState actual, Step step) {
        JsonObject a = WorldSite.block(proposed).getAsJsonObject("state");
        JsonObject b = WorldSite.block(actual).getAsJsonObject("state");
        var flexible = new ArrayList<>(List.of("delay","mode"));
        if (step.block().equals("minecraft:lever")) flexible.add("powered");
        if (step.cost() > 1) flexible.addAll(List.of("layers","candles","type"));
        for (String key : flexible) { a.remove(key); b.remove(key); }
        return a.equals(b);
    }

    private Action fill(Step s, JsonObject before) {
        var c = site.container(s.pos());
        require(c != null && before.has("stack"),"UNAVAILABLE","Container not accessible");
        var target = site.desired(s);
        var expected = Json.obj("slot",s.slot(),"stack",site.stack(target));
        require(c.canPlaceItem(s.slot(),target) && target.getCount() <= c.getMaxStackSize(target),"UNOBTAINABLE",s.location());
        if (session.creative()) return new Action(expected,null,0,() -> {
            c.setItem(s.slot(),target);
            c.setChanged();
        });
        require(site.face(s,true) != null, "MOVE_CLOSER","Container must be visible");
        int amount = site.needed(s,before);
        var stock = Stock.find(site,s,amount);
        return new Action(expected,stock,amount,() -> stock.transfer(c,s.slot(),amount));
    }

    private Action spawn(Step s) {
        require(session.creative(),"BRING_ENTITY","Bring and bind " + s.block() + " at " + s.location());
        var type = BuiltInRegistries.ENTITY_TYPE.getOptional(Identifier.parse(s.block())).orElseThrow();
        var entity = type.create(level, EntitySpawnReason.COMMAND);
        require(entity != null,"UNOBTAINABLE",s.block());
        UUID uuid = entity.getUUID();
        var data=s.data().getAsJsonObject("nbt");
        // Loading an empty dropped stack discards the entity before it reaches the world.
        if (entity instanceof net.minecraft.world.entity.item.ItemEntity dropped && data!=null && data.has("Item"))
            dropped.setItem(site.decodeStack(data.getAsJsonObject("Item")));
        if (s.data().has("nbt")) {
            var out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,level.registryAccess());
            entity.saveWithoutId(out);
            var merged = out.buildResult().merge(WorldSite.nbt(s.data()));
            entity.load(TagValueInput.create(ProblemReporter.DISCARDING,level.registryAccess(),merged));
            entity.setUUID(uuid);
        }
        entity.snapTo(WorldSite.worldPoint(s));
        if (s.data().has("size") && entity instanceof net.minecraft.world.entity.monster.cubemob.Slime slime)
            slime.setSize(s.data().get("size").getAsInt(),true);
        if (data!=null) {
            if (data.has("velocity")) {
                var v=data.getAsJsonObject("velocity");
                entity.setDeltaMovement(v.get("x").getAsDouble(),v.get("y").getAsDouble(),v.get("z").getAsDouble());
            }
            if (data.has("yaw")) { entity.setYRot(data.get("yaw").getAsFloat()); entity.setYHeadRot(entity.getYRot()); }
            if (data.has("pitch")) entity.setXRot(data.get("pitch").getAsFloat());
        }
        if (s.data().has("inventory")) {
            require(entity instanceof net.minecraft.world.Container,"UNOBTAINABLE","Entity has no inventory");
            var container=(net.minecraft.world.Container)entity;
            for (var e:s.data().getAsJsonArray("inventory")) {
                var row=e.getAsJsonObject();
                int slot=row.get("slot").getAsInt();
                var stack=site.decodeStack(row);
                require(slot>=0 && slot<container.getContainerSize() && container.canPlaceItem(slot,stack)
                        && stack.getCount()<=container.getMaxStackSize(stack),"UNOBTAINABLE","Invalid entity inventory slot");
                container.setItem(slot,stack);
            }
            container.setChanged();
        }
        require(level.noCollision(entity),"BLOCKED","Entity space occupied");
        return new Action(Json.obj("uuid",uuid,"matches",true),null,0,
                () -> require(level.addFreshEntity(entity),"ENTITY_REJECTED",s.location()+" "+s.block()));
    }

    Action undo(Step s, BuildLedger.Entry completed) {
        var initial = completed.intent().before();
        if (s.physical() && initial.has("id") && s.block().equals(initial.get("id").getAsString()) && adjustable(s))
            return new Action(initial,null,0,()->adjust(s,initial));
        if (s.fluid() && !session.creative())return collectSource(s,initial);
        if (s.kind() == Kind.ENTITY) {
            var entity = site.entity(s,UUID.fromString(completed.actual().get("uuid").getAsString()));
            require(entity != null && !entity.isVehicle() && !entity.isPassenger(),"SITE_CHANGED","Entity moved or occupied");
            require(!(entity instanceof net.minecraft.world.Container c) || c.isEmpty(),"MIGRATE","Empty the entity before undo");
            return new Action(new JsonObject(),null,0,entity::discard);
        }
        if (s.kind() == Kind.SLOT) {
            var container = site.container(s.pos());
            if (!session.creative()) {
                require(site.face(s,true)!=null,"MOVE_CLOSER","Container must be visible");
                var actual=container.getItem(s.slot());
                var before=site.decodeStack(initial.getAsJsonObject("stack"));
                int amount=actual.getCount()-before.getCount();
                require(amount>0 && container.canTakeItem(player.getInventory(),s.slot(),actual),
                        "RECOVER_MANUALLY","Check extraction rights on "+s.location());
                var returned=actual.copyWithCount(amount);
                var stock=Stock.incoming(site,returned,false);
                return new Action(initial,stock,-1,()->stock.withdraw(container,s.slot(),returned));
            }
            return new Action(initial,null,0,() -> {
                container.setItem(s.slot(),site.decodeStack(initial.getAsJsonObject("stack")));
                container.setChanged();
            });
        }
        var target = WorldSite.decodeSnapshot(initial);
        return new Action(initial,null,0,() -> {
            if (s.partner() != null) level.setBlockAndUpdate(blockPos(s.partner()),Blocks.AIR.defaultBlockState());
            level.setBlockAndUpdate(blockPos(s.pos()),target);
        });
    }

    private Action collectSource(Step s,JsonObject initial) {
        var at=blockPos(s.pos());
        var hit=site.face(s,true);
        require(hit!=null && hit.getBlockPos().equals(at),"MOVE_CLOSER","The source must be in view");
        require(level.getFluidState(at).isSource(),"FLUID_LEAK","This is no longer a source block");
        var collected=site.desired(s);
        var stock=Stock.incoming(site,collected,true);
        return new Action(initial,stock,-1,()->{
            var ray=hit.getLocation().subtract(player.getEyePosition());
            float yaw=player.getYRot(),head=player.getYHeadRot(),pitch=player.getXRot();
            try {
                player.setYRot((float)Math.toDegrees(Math.atan2(-ray.x,ray.z)));
                player.setYHeadRot(player.getYRot());
                player.setXRot((float)-Math.toDegrees(Math.atan2(ray.y,ray.horizontalDistance())));
                player.gameMode.useItem(player,level,player.getMainHandItem(),InteractionHand.MAIN_HAND);
            } finally {
                player.setYRot(yaw);
                player.setYHeadRot(head);
                player.setXRot(pitch);
            }
        });
    }
}
