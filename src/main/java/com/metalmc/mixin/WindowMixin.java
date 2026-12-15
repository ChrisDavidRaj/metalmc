package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MRenderSystem;
import net.minecraftforge.fml.loading.ImmediateWindowHandler;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

@Mixin(com.mojang.blaze3d.platform.Window.class)
public abstract class WindowMixin {
    @Shadow private long window;
    @Shadow private int framebufferWidth;
    @Shadow private int framebufferHeight;

    @Redirect(
        method = "<init>",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraftforge/fml/loading/ImmediateWindowHandler;setupMinecraftWindow(Ljava/util/function/IntSupplier;Ljava/util/function/IntSupplier;Ljava/util/function/Supplier;Ljava/util/function/LongSupplier;)J"
        ),
        remap = false
    )
    private long metalmc$createNoApiWindow(IntSupplier width, IntSupplier height, Supplier<String> title, LongSupplier monitor) {
        if (!MetalMCMod.isMacOS()) {
            return ImmediateWindowHandler.setupMinecraftWindow(width, height, title, monitor);
        }
        long earlyWin = ImmediateWindowHandler.setupMinecraftWindow(width, height, title, monitor);
        if (earlyWin != 0L && GLFW.glfwGetWindowAttrib(earlyWin, GLFW.GLFW_CLIENT_API) != GLFW.GLFW_NO_API) {
            GLFW.glfwDestroyWindow(earlyWin);
            earlyWin = 0L;
        }
        if (earlyWin == 0L) {
            GLFW.glfwDefaultWindowHints();
            GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API);
            GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, GLFW.GLFW_TRUE);
            earlyWin = GLFW.glfwCreateWindow(
                Math.max(1, width.getAsInt()),
                Math.max(1, height.getAsInt()),
                title.get(),
                monitor.getAsLong(),
                0L
            );
        }
        return earlyWin;
    }

    @Redirect(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/glfw/GLFW;glfwMakeContextCurrent(J)V"),
        remap = false
    )
    private void metalmc$skipMakeContextCurrent(long win) {
        if (!MetalMCMod.isMacOS()) {
            GLFW.glfwMakeContextCurrent(win);
        }
    }

    @Redirect(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL;createCapabilities()Lorg/lwjgl/opengl/GLCapabilities;"),
        remap = false
    )
    private GLCapabilities metalmc$skipCreateCapabilities() {
        if (!MetalMCMod.isMacOS()) {
            return GL.createCapabilities();
        }
        return null;
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalmc$initMetal(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.initializeForWindow(this.window, this.framebufferWidth, this.framebufferHeight);
        }
    }

    @Inject(method = "onFramebufferResize", at = @At("RETURN"))
    private void metalmc$onResize(long win, int w, int h, CallbackInfo ci) {
        if (MetalMCMod.isMacOS() && win == this.window) {
            MRenderSystem.onResize(this.framebufferWidth, this.framebufferHeight);
        }
    }

    @Inject(method = "refreshFramebufferSize", at = @At("RETURN"))
    private void metalmc$onRefreshSize(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.onResize(this.framebufferWidth, this.framebufferHeight);
        }
    }

    @Inject(method = "updateVsync", at = @At("HEAD"), cancellable = true)
    private void metalmc$skipVsyncGlfw(boolean vsync, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            long ctx = MRenderSystem.ctx();
            if (ctx != 0L) {
                com.metalmc.nativebridge.MetalNative.setVsync(ctx, vsync);
            }
            ci.cancel();
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void metalmc$shutdownMetal(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MRenderSystem.shutdown();
        }
    }

    private static long glBenchFrames = 0L;
    private static final long GL_BENCH_EXIT = Long.getLong("metalmc.autoExitFrames", 0L);

    @Inject(method = "updateDisplay", at = @At("HEAD"))
    private void metalmc$openglBenchTick(CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) return;
        com.metalmc.MetalBenchRecorder.onFrame("OpenGL 4.1");
        if (GL_BENCH_EXIT <= 0L) return;
        glBenchFrames++;
        if (glBenchFrames == 900L || glBenchFrames == 1200L || glBenchFrames == GL_BENCH_EXIT) {
            MetalMCMod.LOGGER.info("[OpenGL-Bench] frame={}", glBenchFrames);
        }
        if (glBenchFrames >= GL_BENCH_EXIT) {
            MetalMCMod.LOGGER.info("[OpenGL-Bench] Reached autoExitFrames={}, stopping OpenGL baseline.", GL_BENCH_EXIT);
            System.exit(0);
        }
    }
}
