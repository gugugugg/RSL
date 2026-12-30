package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.core.dispenser.*;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin({EmptyBucketDispenseBehavior.class,FillBucketDispenseBehavior.class,
        DropItemDispenseBehavior.class,InsertIntoContainerDispenseBehavior.class})
abstract class DispenseAttempts {
    @Inject(method="execute",at=@At("RETURN"))
    private void rsl$attempt(BlockSource source,ItemStack stack,CallbackInfoReturnable<DispenseBehavior.DispenseResult> callback) {
        var actions=TrialHistory.actions();
        if(actions==null)return;
        Object behavior=this;
        String role=behavior instanceof EmptyBucketDispenseBehavior?"emptyBucket":
                behavior instanceof FillBucketDispenseBehavior?"fillBucket":
                behavior instanceof InsertIntoContainerDispenseBehavior?"insert":"eject";
        actions.behavior(source,role,callback.getReturnValue());
    }
}
