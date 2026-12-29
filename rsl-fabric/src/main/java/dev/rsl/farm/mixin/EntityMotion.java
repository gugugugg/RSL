package dev.rsl.farm.mixin;

import dev.rsl.farm.TrialHistory;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Entity.class)
abstract class EntityMotion {
    @Inject(method="setPos(DDD)V",at=@At("RETURN"))
    private void rsl$position(double x,double y,double z,CallbackInfo ci) {
        TrialHistory.moved((Entity)(Object)this);
    }
}
