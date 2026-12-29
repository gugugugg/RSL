package dev.rsl.probe.mixin;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/** The control JVM runs without either of the timing observation injections. */
public final class ProbeSelection implements IMixinConfigPlugin {
    private static final String MODE = System.getProperty("rsl.mode", "");

    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        return switch (mixin.substring(mixin.lastIndexOf('.') + 1)) {
            case "BlockEvents", "WireEvents" -> Set.of("baseline", "resume", "branch", "branch-origin", "missing", "swap",
                    "reference", "calibrate", "reference-on", "runner-on", "execute", "batch", "profile-mismatch").contains(MODE);
            case "SpawnWindow", "MobCapEvents", "SpawnEvents" -> Set.of("spawn", "afk", "empty").contains(MODE);
            case "HiddenWindow" -> System.getProperty("fabric.client.gametest") != null;
            default -> false;
        };
    }

    @Override public void onLoad(String pkg) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> own, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    @Override public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
