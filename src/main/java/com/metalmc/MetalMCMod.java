package com.metalmc;

import com.metalmc.render.MRenderSystem;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

@Mod(MetalMCMod.MOD_ID)
public class MetalMCMod {
    public static final String MOD_ID = "metalmc";
    public static final Logger LOGGER = LoggerFactory.getLogger("MetalMC");
    private static final boolean IS_MACOS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")
        && !Boolean.getBoolean("metalmc.disabled");

    public MetalMCMod() {
        if (IS_MACOS) {
            LOGGER.info("[MetalMC] macOS detected — Apple Metal backend armed for Vanilla 1.20.1.");
        } else {
            LOGGER.warn("[MetalMC] Metal backend disabled; using default OpenGL pipeline.");
        }
    }

    public static boolean isActive() {
        return IS_MACOS && MRenderSystem.isInitialized();
    }

    public static boolean isMacOS() {
        return IS_MACOS;
    }
}
