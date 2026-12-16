package com.metalmc.mixin.chunk;

import com.metalmc.MetalMCMod;
import com.metalmc.world.MWorldRenderer;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Consumer;

/**
 * Notifies MWorldRenderer on client chunk load and unload.
 */
@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheMixin {

    @Inject(method = "replaceWithPacketData", at = @At("RETURN"))
    private void metalmc$onChunkLoad(
        int x, int z, FriendlyByteBuf buf, CompoundTag tag,
        Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> consumer,
        CallbackInfoReturnable<LevelChunk> cir
    ) {
        if (MetalMCMod.isMacOS() && cir.getReturnValue() != null) {
            MWorldRenderer wr = MWorldRenderer.getInstance();
            if (wr != null) {
                wr.onChunkLoaded(x, z);
            }
        }
    }

    @Inject(method = "drop", at = @At("HEAD"))
    private void metalmc$onChunkUnload(int x, int z, CallbackInfo ci) {
        if (MetalMCMod.isMacOS()) {
            MWorldRenderer wr = MWorldRenderer.getInstance();
            if (wr != null) {
                wr.onChunkUnloaded(x, z);
            }
        }
    }
}
