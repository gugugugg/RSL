package dev.rsl.farm.mixin;

import dev.rsl.farm.FarmRun;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.damagesource.DamageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LivingEntity.class)
abstract class DeathLoot {
    @Inject(method = "dropAllDeathLoot", at = @At("HEAD"))
    private void farm$begin(ServerLevel level, DamageSource damage, CallbackInfo ci) {
        FarmRun.death(level, (LivingEntity)(Object)this, damage, true);
        dev.rsl.farm.TrialHistory.death(level,(LivingEntity)(Object)this,damage,true);
    }

    @Inject(method = "dropAllDeathLoot", at = @At("RETURN"))
    private void farm$end(ServerLevel level, DamageSource damage, CallbackInfo ci) {
        FarmRun.death(level, (LivingEntity)(Object)this, damage, false);
        dev.rsl.farm.TrialHistory.death(level,(LivingEntity)(Object)this,damage,false);
    }
}
