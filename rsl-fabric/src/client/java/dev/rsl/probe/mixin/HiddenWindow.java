package dev.rsl.probe.mixin;

import com.mojang.blaze3d.platform.Window;
import org.lwjgl.sdl.SDLVideo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Window.class)
abstract class HiddenWindow {
    @Redirect(method = "show", at = @At(value = "INVOKE", target = "Lorg/lwjgl/sdl/SDLVideo;SDL_ShowWindow(J)Z"))
    private boolean rsl$avoidRaisingTestWindow(long window) {
        return System.getProperty("fabric.client.gametest") != null || SDLVideo.SDL_ShowWindow(window);
    }
}
