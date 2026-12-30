package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.Hopper;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Observe complete transfers after source decrement, including movement through two hoppers in one tick. */
@Mixin(HopperBlockEntity.class)
abstract class HopperTransfer {
    @Shadow private int cooldownTime;
    private static final String PICKUP="addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/entity/item/ItemEntity;)Z";
    private static final String OFFER="addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/Container;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/core/Direction;)Lnet/minecraft/world/item/ItemStack;";
    @Inject(method={"ejectItems","suckInItems",PICKUP},at=@At("RETURN"))
    private static void rsl$transfer(CallbackInfoReturnable<Boolean> ci) {
        if(ci.getReturnValueZ())TrialHistory.transferred();
    }
    @Inject(method="pushItemsTick",at=@At(value="INVOKE",
            target="Lnet/minecraft/world/level/block/entity/HopperBlockEntity;isOnCooldown()Z"))
    private static void rsl$beforeTick(Level level,BlockPos pos,BlockState state,HopperBlockEntity hopper,CallbackInfo ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.tick(hopper,state,((HopperTransfer)(Object)hopper).cooldownTime,true);
    }
    @Inject(method="pushItemsTick",at=@At("RETURN"))
    private static void rsl$afterTick(Level level,BlockPos pos,BlockState state,HopperBlockEntity hopper,CallbackInfo ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.tick(hopper,state,0,false);
    }
    @Inject(method="ejectItems",at=@At("HEAD"))
    private static void rsl$push(Level level,BlockPos pos,HopperBlockEntity hopper,CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.push(hopper);
    }
    @Inject(method="getAttachedContainer",at=@At("RETURN"))
    private static void rsl$attached(Level level,BlockPos pos,HopperBlockEntity hopper,CallbackInfoReturnable<Container> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.attached(hopper,ci.getReturnValue());
    }
    @Inject(method="isFullContainer",at=@At("RETURN"))
    private static void rsl$full(Container receiver,Direction side,CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.full(receiver,ci.getReturnValueZ());
    }
    @Inject(method="ejectItems",at=@At("RETURN"))
    private static void rsl$pushed(Level level,BlockPos pos,HopperBlockEntity hopper,CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.done(hopper,"hopper",ci.getReturnValueZ());
    }
    @Inject(method="tryTakeInItemFromSlot",at=@At(value="INVOKE",
            target="Lnet/minecraft/world/Container;removeItem(II)Lnet/minecraft/world/item/ItemStack;"))
    private static void rsl$pull(Hopper hopper,Container source,int slot,Direction side,CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.pull(hopper,source,slot);
    }
    @Inject(method="tryTakeInItemFromSlot",at=@At("RETURN"))
    private static void rsl$pulled(Hopper hopper,Container source,int slot,Direction side,CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.done(hopper,"hopperPull",ci.getReturnValueZ());
    }
    @Inject(method=PICKUP,at=@At("HEAD"))
    private static void rsl$pickup(Container hopper,ItemEntity item,CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.pickup(hopper,item);
    }
    @Inject(method=PICKUP,at=@At("RETURN"))
    private static void rsl$picked(Container hopper,ItemEntity item,CallbackInfoReturnable<Boolean> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.done(hopper,"hopperPickup",ci.getReturnValueZ());
    }
    @Inject(method=OFFER,at=@At("HEAD"))
    private static void rsl$offer(Container from,Container to,ItemStack stack,Direction side,CallbackInfoReturnable<ItemStack> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.offer(from,to,stack,side);
    }
    @Inject(method=OFFER,at=@At("RETURN"))
    private static void rsl$returned(Container from,Container to,ItemStack stack,Direction side,CallbackInfoReturnable<ItemStack> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.returned(from,to,ci.getReturnValue());
    }
    // The vanilla read resolves any loot table before we inspect the recipient.
    @Inject(method="tryMoveInItem",at=@At(value="INVOKE",
            target="Lnet/minecraft/world/Container;getItem(I)Lnet/minecraft/world/item/ItemStack;",
            ordinal=0,shift=At.Shift.AFTER))
    private static void rsl$receiving(Container from,Container to,ItemStack stack,int slot,Direction side,
                                      CallbackInfoReturnable<ItemStack> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.receiving(to,slot,true);
    }
    @Inject(method="tryMoveInItem",at=@At("RETURN"))
    private static void rsl$received(Container from,Container to,ItemStack stack,int slot,Direction side,
                                     CallbackInfoReturnable<ItemStack> ci) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.hoppers.receiving(to,slot,false);
    }
}
