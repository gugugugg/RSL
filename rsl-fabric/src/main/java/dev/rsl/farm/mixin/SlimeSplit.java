package dev.rsl.farm.mixin;

import dev.rsl.farm.FarmRun;
import net.minecraft.world.entity.monster.cubemob.AbstractCubeMob;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractCubeMob.class)
abstract class SlimeSplit {
    @Inject(method = "remove", at = @At("HEAD"))
    private void farm$begin(Entity.RemovalReason reason, CallbackInfo ci) {
        FarmRun.split((AbstractCubeMob)(Object)this, true);
        dev.rsl.farm.TrialHistory.split((Entity)(Object)this,true);
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void farm$end(Entity.RemovalReason reason, CallbackInfo ci) {
        FarmRun.split((AbstractCubeMob)(Object)this, false);
        dev.rsl.farm.TrialHistory.split((Entity)(Object)this,false);
    }
}
