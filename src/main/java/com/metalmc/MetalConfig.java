package com.metalmc;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/**
 * Persistent MetalMC configuration (config/metalmc.properties) with automatic
 * hardware profile tuning for Intel iGPU vs AMD dGPU Macs running Metal 2.4.
 */
public final class MetalConfig {
    public enum HardwareProfile {
        AUTO,
        INTEL_IGPU,
        AMD_DGPU,
        APPLE_SILICON
    }

    private static final String CONFIG_FILE = "config/metalmc.properties";
    private static volatile MetalConfig instance;

    public HardwareProfile profile = HardwareProfile.AUTO;
    public HardwareProfile detectedProfile = HardwareProfile.INTEL_IGPU;
    public float renderScale = 1.0f;
    public boolean fsrUpscaling = true;
    public float casSharpness = 0.45f;
    public boolean framePacing = true;
    public boolean bufferRenaming = true;
    public boolean subtleEnhancements = false;
    public boolean shaderDiagLogs = true;
    public int chunkUploadBudgetPerFrame = 8;

    private MetalConfig() {}

    public static MetalConfig get() {
        MetalConfig c = instance;
        if (c == null) {
            synchronized (MetalConfig.class) {
                c = instance;
                if (c == null) {
                    c = load();
                    instance = c;
                }
            }
        }
        return c;
    }

    public HardwareProfile effectiveProfile() {
        return profile == HardwareProfile.AUTO ? detectedProfile : profile;
    }

    public void detectHardwareProfile(String gpuName) {
        String lower = gpuName == null ? "" : gpuName.toLowerCase(Locale.ROOT);
        if (lower.contains("amd") || lower.contains("radeon")) {
            detectedProfile = HardwareProfile.AMD_DGPU;
        } else if (lower.contains("apple")) {
            detectedProfile = HardwareProfile.APPLE_SILICON;
        } else {
            detectedProfile = HardwareProfile.INTEL_IGPU;
        }
        if (profile == HardwareProfile.AUTO) {
            applyProfileDefaults(detectedProfile);
        }
        MetalMCMod.LOGGER.info(
            "[MetalMC] Hardware profile: {} (gpu='{}', renderScale={}, fsr={}, pacing={}, renaming={}, chunkBudget={})",
            effectiveProfile(), gpuName, renderScale, fsrUpscaling, framePacing, bufferRenaming, chunkUploadBudgetPerFrame
        );
    }

    private void applyProfileDefaults(HardwareProfile p) {
        switch (p) {
            case INTEL_IGPU -> {
                if (chunkUploadBudgetPerFrame == 8) chunkUploadBudgetPerFrame = 6;
            }
            case AMD_DGPU -> {
                if (chunkUploadBudgetPerFrame == 8) chunkUploadBudgetPerFrame = 12;
            }
            case APPLE_SILICON -> {
                if (chunkUploadBudgetPerFrame == 8) chunkUploadBudgetPerFrame = 16;
            }
            default -> {}
        }
    }

    private static MetalConfig load() {
        MetalConfig cfg = new MetalConfig();
        Path path = Path.of(CONFIG_FILE);
        Properties props = new Properties();
        boolean existed = Files.isRegularFile(path);
        if (existed) {
            try (InputStream in = Files.newInputStream(path)) {
                props.load(in);
            } catch (IOException e) {
                MetalMCMod.LOGGER.warn("[MetalMC] Failed to read {}: {}", CONFIG_FILE, e.getMessage());
            }
        }
        cfg.profile = parseProfile(props.getProperty("profile", "AUTO"));
        cfg.renderScale = clamp(parseFloat(props.getProperty("renderScale"), 1.0f), 0.25f, 2.0f);
        cfg.fsrUpscaling = parseBool(props.getProperty("fsrUpscaling"), true);
        cfg.casSharpness = clamp(parseFloat(props.getProperty("casSharpness"), 0.45f), 0.0f, 1.0f);
        cfg.framePacing = parseBool(props.getProperty("framePacing"), true);
        cfg.bufferRenaming = parseBool(props.getProperty("bufferRenaming"), true);
        cfg.subtleEnhancements = parseBool(props.getProperty("subtleEnhancements"), false);
        cfg.shaderDiagLogs = parseBool(props.getProperty("shaderDiagLogs"), true);
        cfg.chunkUploadBudgetPerFrame = Math.max(1, Math.min(64, parseInt(props.getProperty("chunkUploadBudgetPerFrame"), 8)));

        // Allow JVM system properties to override config file values
        String sysScale = System.getProperty("metalmc.renderScale", System.getenv("METALMC_RENDER_SCALE"));
        if (sysScale != null && !sysScale.isBlank()) {
            cfg.renderScale = clamp(parseFloat(sysScale, cfg.renderScale), 0.25f, 2.0f);
        }
        if (System.getProperty("metalmc.fsr") != null) {
            cfg.fsrUpscaling = Boolean.parseBoolean(System.getProperty("metalmc.fsr"));
        }
        if (System.getProperty("metalmc.enhancements") != null) {
            cfg.subtleEnhancements = Boolean.parseBoolean(System.getProperty("metalmc.enhancements"));
        }

        if (!existed) {
            cfg.save();
        }
        return cfg;
    }

    public void save() {
        Path path = Path.of(CONFIG_FILE);
        Properties props = new Properties();
        props.setProperty("profile", profile.name());
        props.setProperty("renderScale", Float.toString(renderScale));
        props.setProperty("fsrUpscaling", Boolean.toString(fsrUpscaling));
        props.setProperty("casSharpness", Float.toString(casSharpness));
        props.setProperty("framePacing", Boolean.toString(framePacing));
        props.setProperty("bufferRenaming", Boolean.toString(bufferRenaming));
        props.setProperty("subtleEnhancements", Boolean.toString(subtleEnhancements));
        props.setProperty("shaderDiagLogs", Boolean.toString(shaderDiagLogs));
        props.setProperty("chunkUploadBudgetPerFrame", Integer.toString(chunkUploadBudgetPerFrame));
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            try (OutputStream out = Files.newOutputStream(path)) {
                props.store(out, "MetalMC (Metal 2.4 / Intel Mac / Forge 1.20.1) configuration");
            }
        } catch (IOException e) {
            MetalMCMod.LOGGER.warn("[MetalMC] Failed to write {}: {}", CONFIG_FILE, e.getMessage());
        }
    }

    private static HardwareProfile parseProfile(String raw) {
        if (raw == null) return HardwareProfile.AUTO;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "INTEL_IGPU", "INTEL", "IGPU" -> HardwareProfile.INTEL_IGPU;
            case "AMD_DGPU", "AMD", "DGPU" -> HardwareProfile.AMD_DGPU;
            case "APPLE_SILICON", "APPLE", "M" -> HardwareProfile.APPLE_SILICON;
            default -> HardwareProfile.AUTO;
        };
    }

    private static float parseFloat(String raw, float fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try { return Float.parseFloat(raw.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try { return Integer.parseInt(raw.trim()); } catch (NumberFormatException e) { return fallback; }
    }

    private static boolean parseBool(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        return Boolean.parseBoolean(raw.trim());
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
