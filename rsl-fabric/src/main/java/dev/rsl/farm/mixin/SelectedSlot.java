package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DispenserBlockEntity.class)
abstract class SelectedSlot {
    @Inject(method="getRandomSlot",at=@At("RETURN"))
    private void rsl$selected(RandomSource random,CallbackInfoReturnable<Integer> callback) {
        var actions=TrialHistory.actions();
        if(actions!=null)actions.selected((DispenserBlockEntity)(Object)this,callback.getReturnValueI());
    }
}
