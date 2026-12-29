package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Observe complete transfers after source decrement, including movement through two hoppers in one tick. */
@Mixin(HopperBlockEntity.class)
abstract class HopperTransfer {
    @Inject(method={"ejectItems","suckInItems",
            "addItem(Lnet/minecraft/world/Container;Lnet/minecraft/world/entity/item/ItemEntity;)Z"},at=@At("RETURN"))
    private static void rsl$transfer(CallbackInfoReturnable<Boolean> ci) {
        if(ci.getReturnValueZ())TrialHistory.transferred();
    }
}
