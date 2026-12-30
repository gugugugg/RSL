package dev.rsl.farm.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import java.util.List;
import java.util.Set;

public final class FarmSelection implements IMixinConfigPlugin {
    public boolean shouldApplyMixin(String target, String mixin) {
        if (mixin.endsWith(".FarmSmoke"))
            return "farm-client".equals(System.getProperty("rsl.mode")) && System.getProperty("fabric.client.gametest") != null;
        String mode=System.getProperty("rsl.mode","");
        if (mixin.endsWith(".EntityMotion") || mixin.endsWith(".ItemMerge") || mixin.endsWith(".HopperTransfer")
                || mixin.endsWith(".FurnaceTransfer") || mixin.endsWith(".ChestHalves")
                || mixin.endsWith(".Dispensing") || mixin.endsWith(".SelectedSlot")
                || mixin.endsWith(".DispenseAttempts") || mixin.endsWith(".EjectedItem"))
            return mode.equals("execute") || mode.equals("batch");
        return mode.startsWith("farm") || mode.equals("execute") || mode.equals("batch");
    }
    public void onLoad(String pkg) {}
    public String getRefMapperConfig() { return null; }
    public void acceptTargets(Set<String> own, Set<String> others) {}
    public List<String> getMixins() { return null; }
    public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
