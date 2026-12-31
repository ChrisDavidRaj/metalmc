package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.render.MVBO;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexBuffer;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Clean MetalMVBO delegation for non-terrain VertexBuffers (sky, stars, clouds, world border, mod VBOs).
 */
@Mixin(VertexBuffer.class)
public abstract class VertexBufferMixin {
    @Shadow private int vertexBufferId;
    @Shadow private int indexBufferId;
    @Shadow private int arrayObjectId;

    @Unique private MVBO metalmc$vbo;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void metalmc$initVbo(VertexBuffer.Usage usage, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            this.metalmc$vbo = new MVBO(usage == VertexBuffer.Usage.STATIC);
        }
    }

    @Inject(method = "upload", at = @At("HEAD"), cancellable = true)
    private void metalmc$upload(BufferBuilder.RenderedBuffer rendered, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        try {
            if (this.metalmc$vbo != null) {
                this.metalmc$vbo.upload(rendered);
            }
        } finally {
            if (rendered != null) {
                rendered.release();
            }
            ci.cancel();
        }
    }

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void metalmc$draw(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (this.metalmc$vbo != null) {
            this.metalmc$vbo.draw(RenderSystem.getShader());
        }
        ci.cancel();
    }

    @Inject(method = "_drawWithShader", at = @At("HEAD"), cancellable = true)
    private void metalmc$drawWithShader(Matrix4f modelView, Matrix4f projection, ShaderInstance shader, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (this.metalmc$vbo != null) {
            this.metalmc$vbo.drawWithShader(modelView, projection, shader);
        }
        ci.cancel();
    }

    @Inject(method = "close", at = @At("HEAD"), cancellable = true)
    private void metalmc$close(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        if (this.metalmc$vbo != null) {
            this.metalmc$vbo.close();
        }
        if (this.vertexBufferId > 0) GlStateManager._glDeleteBuffers(this.vertexBufferId);
        if (this.indexBufferId > 0) GlStateManager._glDeleteBuffers(this.indexBufferId);
        if (this.arrayObjectId > 0) GlStateManager._glDeleteVertexArrays(this.arrayObjectId);
        this.vertexBufferId = -1;
        this.indexBufferId = -1;
        this.arrayObjectId = -1;
        ci.cancel();
    }

    @Inject(method = "isInvalid", at = @At("HEAD"), cancellable = true)
    private void metalmc$isInvalid(CallbackInfoReturnable<Boolean> cir) {
        if (MetalMCMod.isMacOS()) {
            cir.setReturnValue(this.metalmc$vbo == null || this.metalmc$vbo.isInvalid() || this.vertexBufferId < 0);
        }
    }
}
