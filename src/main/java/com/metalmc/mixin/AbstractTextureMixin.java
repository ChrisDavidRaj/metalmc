package com.metalmc.mixin;

import com.metalmc.MetalMCMod;
import com.metalmc.nativebridge.MetalNative;
import com.metalmc.render.MRenderSystem;
import com.metalmc.texture.MTexture;
import com.metalmc.texture.MTextureManager;
import com.metalmc.texture.MTextureSelector;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(AbstractTexture.class)
public abstract class AbstractTextureMixin {
    @Shadow protected int id;
    @Shadow protected boolean blur;
    @Shadow protected boolean mipmap;

    @Unique
    private MTexture metalmc$texture;

    @Inject(method = "getId", at = @At("HEAD"), cancellable = true)
    private void metalmc$getId(CallbackInfoReturnable<Integer> cir) {
        if (!MetalMCMod.isMacOS()) return;
        if (this.id == -1) {
            long ctx = MRenderSystem.ctx();
            if (ctx != 0L) {
                this.metalmc$texture = MTexture.create(ctx, 1, 1, 1, MTexture.FORMAT_RGBA8);
                if ((Object) this instanceof DynamicTexture) {
                    this.metalmc$texture.setStorageMode(MTexture.STORAGE_MANAGED);
                }
                this.id = this.metalmc$texture.handle();
            }
        }
        cir.setReturnValue(this.id);
    }

    @Inject(method = "releaseId", at = @At("HEAD"), cancellable = true)
    private void metalmc$releaseId(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        long ctx = MRenderSystem.ctx();
        if (ctx != 0L && (this.metalmc$texture != null || this.id > 0)) {
            com.metalmc.render.MCommandEncoder.flush(ctx);
        }
        if (this.metalmc$texture != null) {
            this.metalmc$texture.destroy(ctx);
            this.metalmc$texture = null;
        } else if (this.id > 0) {
            MTextureManager.unregister(this.id);
            if (ctx != 0L) MetalNative.destroyTexture(ctx, this.id);
        }
        this.id = -1;
        ci.cancel();
    }

    @Inject(method = "setFilter", at = @At("HEAD"), cancellable = true)
    private void metalmc$setFilter(boolean blur, boolean mipmap, CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        this.blur = blur;
        this.mipmap = mipmap;
        long ctx = MRenderSystem.ctx();
        int texId = this.id;
        if (this.metalmc$texture != null) {
            this.metalmc$texture.setFilter(ctx, blur, mipmap);
        } else if (texId > 0) {
            MTexture tex = MTextureManager.getOrCreate(texId);
            if (tex != null) tex.setFilter(ctx, blur, mipmap);
            else if (ctx != 0L) MetalNative.setTextureSampler(ctx, texId, blur, false, mipmap);
        }
        ci.cancel();
    }

    @Inject(method = "bind", at = @At("HEAD"), cancellable = true)
    private void metalmc$bind(CallbackInfo ci) {
        if (!MetalMCMod.isMacOS()) return;
        int texId = ((AbstractTexture) (Object) this).getId();
        if (this.metalmc$texture != null) {
            MTextureSelector.bind(MTextureSelector.getActiveUnit(), this.metalmc$texture);
        } else {
            MTextureSelector.bindId(MTextureSelector.getActiveUnit(), texId);
        }
        ci.cancel();
    }

    @Unique
    public MTexture metalmc$getTexture() {
        return this.metalmc$texture;
    }

    @Unique
    public void metalmc$setTexture(MTexture texture) {
        this.metalmc$texture = texture;
    }
}
