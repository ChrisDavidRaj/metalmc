package com.metalmc;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dev-mode guard (-Dmetalmc.strict=true, default off) that logs once per unique
 * GL call site when a no-op/fallback stub is hit on the Metal backend.
 */
public final class MetalStrictGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger("MetalMC/Strict");
    private static final boolean STRICT = Boolean.getBoolean("metalmc.strict");
    private static final Set<String> SEEN_SITES = ConcurrentHashMap.newKeySet();

    private MetalStrictGuard() {}

    public static boolean isEnabled() {
        return STRICT;
    }

    public static void warnOnce(String callSite, String detail) {
        if (!STRICT) return;
        if (SEEN_SITES.add(callSite)) {
            LOGGER.warn("[MetalMC strict] Unrouted/no-op GL call site hit: {} ({})", callSite, detail);
        }
    }
}
