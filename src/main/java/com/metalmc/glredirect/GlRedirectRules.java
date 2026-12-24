package com.metalmc.glredirect;

import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class GlRedirectRules {
    public static final String DISPATCH = "com/metalmc/integration/opengl/GlCallsiteDispatch";
    public static final String GL_PREFIX = "org/lwjgl/opengl/";
    public static final String GL_STATE_MANAGER = "com/mojang/blaze3d/platform/GlStateManager";
    public static final String GL_FAMILY = "org/lwjgl/opengl/GL*";
    public static final String GL_CAPABILITIES = "org/lwjgl/opengl/GLCapabilities";
    public static final String CAPABILITY_METHOD = "capability";
    public static final String CAPABILITY_DESCRIPTOR = "(Ljava/lang/String;)Z";
    public static final String MAPPINGS_RESOURCE = "/glredirect/metalmc_gl_redirect_mappings.json";
    public static final String EXCLUSIONS_RESOURCE = "/glredirect/metalmc_gl_redirect_exclusions.json";

    private static final int SCHEMA_VERSION = 1;
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+");
    private static final Pattern PREFIX = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*\\.");
    private static final Pattern MOD_ID = Pattern.compile("[a-z][a-z0-9_]{1,63}");
    private static final Pattern GL_FAMILY_MEMBER = Pattern.compile("org/lwjgl/opengl/GL[1-4][0-9]C?");
    private static final Set<String> MAPPING_KEYS = Set.of("source_owner", "name", "descriptor", "target_owner", "target_name");
    private static final Set<String> EXCLUSION_KEYS = Set.of("id", "reason", "mods", "prefixes");
    private static final Set<String> MAPPINGS_ROOT_KEYS = Set.of("schema_version", "mappings");
    private static final Set<String> EXCLUSIONS_ROOT_KEYS = Set.of("schema_version", "exclusions");

    private static final List<String> BUILTIN_EXCLUDED_PREFIXES = List.of(
            "java.",
            "javax.",
            "jdk.",
            "sun.",
            "com.sun.",
            "org.lwjgl.",
            "net.minecraft.",
            "net.minecraftforge.",
            "com.metalmc.",
            "org.spongepowered.",
            "cpw.mods.",
            "com.mojang."
    );

    private final Set<String> mappings;
    private final Set<String> servedFunctions;
    private final List<Exclusion> exclusions;
    private final Map<String, Exclusion> exclusionsByMod;
    private final Set<String> sourceCovered;

    public record Exclusion(String id, String reason, Set<String> mods, List<String> prefixes) {
        public boolean matchesClass(String dotName) {
            for (String prefix : prefixes) {
                if (dotName.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }

    private GlRedirectRules(
            Set<String> mappings,
            Set<String> servedFunctions,
            List<Exclusion> exclusions,
            Map<String, Exclusion> exclusionsByMod,
            Set<String> sourceCovered
    ) {
        this.mappings = mappings;
        this.servedFunctions = servedFunctions;
        this.exclusions = exclusions;
        this.exclusionsByMod = exclusionsByMod;
        this.sourceCovered = sourceCovered;
    }

    public static GlRedirectRules loadBundled() {
        String mappingsJson = readResource(MAPPINGS_RESOURCE);
        String exclusionsJson = readResource(EXCLUSIONS_RESOURCE);
        return parse(mappingsJson, exclusionsJson);
    }

    public static GlRedirectRules parse(String mappingsJson, String exclusionsJson) {
        Map<String, Object> mappingsRoot = requireObject(MiniJson.parse(mappingsJson), "mappings root");
        requireExactKeys(mappingsRoot, MAPPINGS_ROOT_KEYS, "mappings root");
        requireSchemaVersion(mappingsRoot, "mappings");

        List<Object> mappingList = requireArray(mappingsRoot.get("mappings"), "mappings");
        if (mappingList.isEmpty()) {
            throw new IllegalArgumentException("mappings must not be empty");
        }

        Set<String> mappings = new LinkedHashSet<>();
        Set<String> servedFunctions = new LinkedHashSet<>();
        for (int i = 0; i < mappingList.size(); i++) {
            String context = "mappings[" + i + "]";
            Map<String, Object> entry = requireObject(mappingList.get(i), context);
            requireExactKeys(entry, MAPPING_KEYS, context);

            String sourceOwner = requireNonEmptyString(entry.get("source_owner"), context + ".source_owner");
            String name = requireNonEmptyString(entry.get("name"), context + ".name");
            String descriptor = requireNonEmptyString(entry.get("descriptor"), context + ".descriptor");
            String targetOwner = requireNonEmptyString(entry.get("target_owner"), context + ".target_owner");
            String targetName = requireNonEmptyString(entry.get("target_name"), context + ".target_name");

            if (!descriptor.startsWith("(")) {
                throw new IllegalArgumentException(context + ".descriptor must be a method descriptor");
            }
            if (!DISPATCH.equals(targetOwner)) {
                throw new IllegalArgumentException(context + ".target_owner must be " + DISPATCH);
            }
            if (!name.equals(targetName)) {
                throw new IllegalArgumentException(context + ".target_name must equal name");
            }
            if (!sourceOwner.equals(GL_FAMILY) && !sourceOwner.startsWith(GL_PREFIX) && !sourceOwner.equals(GL_STATE_MANAGER)) {
                throw new IllegalArgumentException(context + ".source_owner is not a supported GL owner: " + sourceOwner);
            }

            String key = key(sourceOwner, name, descriptor);
            if (!mappings.add(key)) {
                throw new IllegalArgumentException("Duplicate mapping: " + key);
            }
            servedFunctions.add(name);
        }

        Map<String, Object> exclusionsRoot = requireObject(MiniJson.parse(exclusionsJson), "exclusions root");
        requireExactKeys(exclusionsRoot, EXCLUSIONS_ROOT_KEYS, "exclusions root");
        requireSchemaVersion(exclusionsRoot, "exclusions");

        List<Exclusion> exclusions = new ArrayList<>();
        Map<String, Exclusion> exclusionsByMod = new LinkedHashMap<>();
        Set<String> seenIds = new LinkedHashSet<>();

        Exclusion builtin = new Exclusion("builtin", "built-in excluded packages", Set.of(), BUILTIN_EXCLUDED_PREFIXES);
        exclusions.add(builtin);
        seenIds.add(builtin.id());

        List<Object> exclusionList = requireArray(exclusionsRoot.get("exclusions"), "exclusions");
        for (int i = 0; i < exclusionList.size(); i++) {
            String context = "exclusions[" + i + "]";
            Map<String, Object> entry = requireObject(exclusionList.get(i), context);
            requireExactKeys(entry, EXCLUSION_KEYS, context);

            String id = requireNonEmptyString(entry.get("id"), context + ".id");
            if (!ID.matcher(id).matches()) {
                throw new IllegalArgumentException(context + ".id does not match " + ID.pattern());
            }
            if (!seenIds.add(id)) {
                throw new IllegalArgumentException("Duplicate exclusion id: " + id);
            }

            String reason = requireNonEmptyString(entry.get("reason"), context + ".reason");

            List<Object> modList = requireArray(entry.get("mods"), context + ".mods");
            Set<String> mods = new LinkedHashSet<>();
            for (Object modObj : modList) {
                String modId = requireNonEmptyString(modObj, context + ".mods[]");
                if (!MOD_ID.matcher(modId).matches()) {
                    throw new IllegalArgumentException(context + ".mods[] invalid mod id: " + modId);
                }
                if (!mods.add(modId)) {
                    throw new IllegalArgumentException("Duplicate mod id in " + context + ": " + modId);
                }
                if (exclusionsByMod.containsKey(modId)) {
                    throw new IllegalArgumentException("Mod id '" + modId + "' appears in multiple exclusions");
                }
            }

            List<Object> prefixList = requireArray(entry.get("prefixes"), context + ".prefixes");
            if (prefixList.isEmpty()) {
                throw new IllegalArgumentException(context + ".prefixes must not be empty");
            }
            List<String> prefixes = new ArrayList<>(prefixList.size());
            for (Object prefixObj : prefixList) {
                String prefix = requireNonEmptyString(prefixObj, context + ".prefixes[]");
                if (!PREFIX.matcher(prefix).matches()) {
                    throw new IllegalArgumentException(context + ".prefixes[] invalid prefix: " + prefix);
                }
                prefixes.add(prefix);
            }

            Exclusion exclusion = new Exclusion(
                    id,
                    reason,
                    Collections.unmodifiableSet(mods),
                    Collections.unmodifiableList(prefixes)
            );
            exclusions.add(exclusion);
            for (String modId : mods) {
                exclusionsByMod.put(modId, exclusion);
            }
        }

        return new GlRedirectRules(
                Collections.unmodifiableSet(mappings),
                Collections.unmodifiableSet(servedFunctions),
                Collections.unmodifiableList(exclusions),
                Collections.unmodifiableMap(exclusionsByMod),
                Set.of()
        );
    }

    public GlRedirectRules withSourceCovered(Set<String> covered) {
        if (covered == null || covered.isEmpty()) {
            return this;
        }
        return new GlRedirectRules(
                mappings,
                servedFunctions,
                exclusions,
                exclusionsByMod,
                Collections.unmodifiableSet(new LinkedHashSet<>(covered))
        );
    }

    public boolean isGlOwner(String owner) {
        return owner != null
                && owner.startsWith(GL_PREFIX)
                && !owner.startsWith("org/lwjgl/opengl/GLDebugMessage");
    }

    public boolean isFamilyMember(String owner) {
        return owner != null && GL_FAMILY_MEMBER.matcher(owner).matches();
    }

    public boolean isMapped(String owner, String name, String descriptor) {
        if (owner == null || GL_FAMILY.equals(owner)) {
            return false;
        }
        if (mappings.contains(key(owner, name, descriptor))) {
            return true;
        }
        return isFamilyMember(owner) && mappings.contains(key(GL_FAMILY, name, descriptor));
    }

    public boolean isSourceCovered(String owner, String name, String descriptor) {
        return sourceCovered.contains(key(owner, name, descriptor));
    }

    public int sourceCoveredCount() {
        return sourceCovered.size();
    }

    public int mappingCount() {
        return mappings.size();
    }

    public boolean isFunctionServed(String name) {
        return servedFunctions.contains(name);
    }

    public boolean isCapabilityRead(int opcode, String owner, String descriptor) {
        return opcode == Opcodes.GETFIELD && GL_CAPABILITIES.equals(owner) && "Z".equals(descriptor);
    }

    public boolean isFunctionAddressRead(int opcode, String owner, String descriptor) {
        return opcode == Opcodes.GETFIELD && GL_CAPABILITIES.equals(owner) && "J".equals(descriptor);
    }

    public boolean isRedirectSite(String owner, String name, String descriptor) {
        return isGlOwner(owner) || (GL_STATE_MANAGER.equals(owner) && isMapped(owner, name, descriptor));
    }

    public Exclusion exclusionFor(String dotName) {
        if (dotName == null) {
            return null;
        }
        for (Exclusion exclusion : exclusions) {
            if (exclusion.matchesClass(dotName)) {
                return exclusion;
            }
        }
        return null;
    }

    public Exclusion exclusionForMods(Collection<String> modIds) {
        if (modIds == null) {
            return null;
        }
        for (String modId : modIds) {
            Exclusion exclusion = exclusionsByMod.get(modId);
            if (exclusion != null) {
                return exclusion;
            }
        }
        return null;
    }

    public static String key(String owner, String name, String descriptor) {
        return owner + "." + name + descriptor;
    }

    private static String readResource(String path) {
        try (InputStream in = GlRedirectRules.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing bundled resource: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read bundled resource: " + path, e);
        }
    }

    private static void requireSchemaVersion(Map<String, Object> root, String label) {
        Object version = root.get("schema_version");
        if (!(version instanceof Number num) || num.longValue() != SCHEMA_VERSION) {
            throw new IllegalArgumentException(label + " schema_version must be " + SCHEMA_VERSION);
        }
    }

    private static void requireExactKeys(Map<String, Object> map, Set<String> expected, String context) {
        if (!map.keySet().equals(expected)) {
            throw new IllegalArgumentException(context + " keys must be " + expected + ", got " + map.keySet());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> requireObject(Object value, String context) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new IllegalArgumentException(context + " must be a JSON object");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> requireArray(Object value, String context) {
        if (value instanceof List<?> list) {
            return (List<Object>) list;
        }
        throw new IllegalArgumentException(context + " must be a JSON array");
    }

    private static String requireNonEmptyString(Object value, String context) {
        if (value instanceof String s && !s.isEmpty()) {
            return s;
        }
        throw new IllegalArgumentException(context + " must be a non-empty string");
    }
}
