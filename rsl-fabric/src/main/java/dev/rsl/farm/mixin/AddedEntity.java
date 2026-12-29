package dev.rsl.farm.mixin;

import dev.rsl.farm.FarmRun;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerLevel.class)
abstract class AddedEntity {
    @Inject(method = "addFreshEntity", at = @At("RETURN"))
    private void farm$added(Entity entity, CallbackInfoReturnable<Boolean> ci) {
        if (ci.getReturnValueZ()) FarmRun.added((ServerLevel)(Object)this, entity);
        if (ci.getReturnValueZ()) dev.rsl.farm.TrialHistory.added((ServerLevel)(Object)this,entity);
    }
}
