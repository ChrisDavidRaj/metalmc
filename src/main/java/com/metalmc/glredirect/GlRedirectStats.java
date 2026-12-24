package com.metalmc.glredirect;

import java.util.Map;
import java.util.TreeMap;

public final class GlRedirectStats {
    public static final String PREFIX = "metalmc.glRedirect.stats.";

    private static int processedClasses;
    private static int rewrittenSites;
    private static int rewrittenCapabilities;
    private static int incompleteClasses;
    private static int unmappedSites;
    private static final Map<String, Integer> SKIPPED = new TreeMap<>();

    private GlRedirectStats() {
    }

    public static synchronized void scanned(int candidates) {
        System.setProperty(PREFIX + "candidates", Integer.toString(candidates));
        writeSkipped();
    }

    public static synchronized void processed(int sites, int capabilities) {
        processedClasses++;
        rewrittenSites += sites;
        rewrittenCapabilities += capabilities;
        System.setProperty(PREFIX + "classes", Integer.toString(processedClasses));
        System.setProperty(PREFIX + "sites", Integer.toString(rewrittenSites));
        System.setProperty(PREFIX + "capabilities", Integer.toString(rewrittenCapabilities));
    }

    public static synchronized void incomplete(int unmapped) {
        incompleteClasses++;
        unmappedSites += unmapped;
        System.setProperty(PREFIX + "incomplete", Integer.toString(incompleteClasses));
        System.setProperty(PREFIX + "unmapped", Integer.toString(unmappedSites));
    }

    public static synchronized void skipped(String reason) {
        SKIPPED.merge(reason, 1, Integer::sum);
        writeSkipped();
    }

    private static void writeSkipped() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> entry : SKIPPED.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        System.setProperty(PREFIX + "skipped", sb.toString());
    }
}
