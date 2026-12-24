package com.metalmc.glredirect;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.GeneratorAdapter;
import org.objectweb.asm.commons.Method;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public final class MigrationRules {
    public static final String RESOURCE = "/glredirect/metalmc_mixin_compat.json";

    private static final int SCHEMA_VERSION = 1;
    private static final Pattern FIELD_DESC = Pattern.compile("\\[*(?:[ZCBSIFJD]|L[\\w$/]+;)");
    private static final Pattern METHOD_DESC = Pattern.compile("\\((?:\\[*(?:[ZCBSIFJD]|L[\\w$/]+;))*\\)(?:V|\\[*(?:[ZCBSIFJD]|L[\\w$/]+;))");
    private static final Pattern MEMBER_NAME = Pattern.compile("[\\w$]+");
    private static final Pattern INTERNAL_CLASS = Pattern.compile("[\\w$]+(/[\\w$]+)+");
    private static final Set<String> ROOT_KEYS = Set.of(
            "schema_version",
            "global_types",
            "member_mappings",
            "type_adapters",
            "class_relocations"
    );
    private static final Set<String> MEMBER_KEYS = Set.of("owner", "name", "from", "to");
    private static final Set<String> ADAPTER_KEYS = Set.of("from", "to", "owner", "name");
    private static final Set<String> RELOCATION_KEYS = Set.of("from", "to");

    private static final ClassNode MISSING = new ClassNode();

    private final Map<String, String> globalTypes;
    private final Map<String, Member> memberMappings;
    private final Map<Pair, Member> typeAdapters;
    private final Map<String, String> classRelocations;
    private final Set<String> markers;
    private final List<Path> roots;
    private final Map<String, ClassNode> classCache = new ConcurrentHashMap<>();
    private final Hierarchy hierarchy;
    private final Index index;

    public record Pair(String from, String to) {
    }

    public record Member(String owner, String name, String descriptor) {
    }

    public record Query(
            String owner,
            String name,
            String descriptor,
            boolean isStatic,
            boolean isWrite,
            boolean isInterface
    ) {
    }

    private record Index(Map<String, List<Path>> classLocations) {
        static Index empty() {
            return new Index(Map.of());
        }
    }

    private MigrationRules(
            Map<String, String> globalTypes,
            Map<String, Member> memberMappings,
            Map<Pair, Member> typeAdapters,
            Map<String, String> classRelocations,
            List<Path> roots
    ) {
        this.globalTypes = globalTypes;
        this.memberMappings = memberMappings;
        this.typeAdapters = typeAdapters;
        this.classRelocations = classRelocations;
        this.roots = roots;
        this.markers = buildMarkers(globalTypes, memberMappings, classRelocations);
        this.hierarchy = new Hierarchy(this::loadClass);
        this.index = Index.empty();
    }

    public static MigrationRules bundled(List<Path> roots) {
        String json = readResource(RESOURCE);
        return parse(json, roots);
    }

    public static MigrationRules parse(String json, List<Path> roots) {
        Map<String, Object> root = requireObject(MiniJson.parse(json), "migration root");
        for (String key : root.keySet()) {
            if (!ROOT_KEYS.contains(key)) {
                throw new IllegalArgumentException("Unexpected key in migration config: " + key);
            }
        }
        Object versionObj = root.get("schema_version");
        if (!(versionObj instanceof Number num) || num.longValue() != SCHEMA_VERSION) {
            throw new IllegalArgumentException("migration schema_version must be " + SCHEMA_VERSION);
        }

        Map<String, String> globalTypes = new LinkedHashMap<>();
        if (root.containsKey("global_types")) {
            Map<String, Object> obj = requireObject(root.get("global_types"), "global_types");
            for (Map.Entry<String, Object> entry : obj.entrySet()) {
                String from = requireFieldDesc(entry.getKey(), "global_types key");
                String to = requireFieldDesc(requireString(entry.getValue(), "global_types[" + from + "]"), "global_types value");
                globalTypes.put(from, to);
            }
        }

        Map<String, Member> memberMappings = new LinkedHashMap<>();
        if (root.containsKey("member_mappings")) {
            List<Object> arr = requireArray(root.get("member_mappings"), "member_mappings");
            for (int i = 0; i < arr.size(); i++) {
                String ctx = "member_mappings[" + i + "]";
                Map<String, Object> entry = requireObject(arr.get(i), ctx);
                requireExactKeys(entry, MEMBER_KEYS, ctx);
                String owner = requireInternalClass(requireString(entry.get("owner"), ctx + ".owner"), ctx + ".owner");
                String name = requireMemberName(requireString(entry.get("name"), ctx + ".name"), ctx + ".name");
                String from = requireDesc(requireString(entry.get("from"), ctx + ".from"), ctx + ".from");
                String to = requireDesc(requireString(entry.get("to"), ctx + ".to"), ctx + ".to");
                if (from.startsWith("(") != to.startsWith("(")) {
                    throw new IllegalArgumentException(ctx + " from/to descriptor kinds must match");
                }
                String key = owner + "." + name + from;
                if (memberMappings.containsKey(key)) {
                    throw new IllegalArgumentException("Duplicate member mapping: " + key);
                }
                memberMappings.put(key, new Member(owner, name, to));
            }
        }

        Map<Pair, Member> typeAdapters = new LinkedHashMap<>();
        if (root.containsKey("type_adapters")) {
            List<Object> arr = requireArray(root.get("type_adapters"), "type_adapters");
            for (int i = 0; i < arr.size(); i++) {
                String ctx = "type_adapters[" + i + "]";
                Map<String, Object> entry = requireObject(arr.get(i), ctx);
                requireExactKeys(entry, ADAPTER_KEYS, ctx);
                String from = requireFieldDesc(requireString(entry.get("from"), ctx + ".from"), ctx + ".from");
                String to = requireFieldDesc(requireString(entry.get("to"), ctx + ".to"), ctx + ".to");
                String owner = requireInternalClass(requireString(entry.get("owner"), ctx + ".owner"), ctx + ".owner");
                String name = requireMemberName(requireString(entry.get("name"), ctx + ".name"), ctx + ".name");
                String desc = "(" + from + ")" + to;
                Pair pair = new Pair(from, to);
                if (typeAdapters.containsKey(pair)) {
                    throw new IllegalArgumentException("Duplicate type adapter: " + from + " -> " + to);
                }
                typeAdapters.put(pair, new Member(owner, name, desc));
            }
        }

        Map<String, String> classRelocations = new LinkedHashMap<>();
        if (root.containsKey("class_relocations")) {
            List<Object> arr = requireArray(root.get("class_relocations"), "class_relocations");
            for (int i = 0; i < arr.size(); i++) {
                String ctx = "class_relocations[" + i + "]";
                Map<String, Object> entry = requireObject(arr.get(i), ctx);
                requireExactKeys(entry, RELOCATION_KEYS, ctx);
                String from = requireInternalClass(requireString(entry.get("from"), ctx + ".from"), ctx + ".from");
                String to = requireInternalClass(requireString(entry.get("to"), ctx + ".to"), ctx + ".to");
                if (from.startsWith("java/") || to.startsWith("java/")) {
                    throw new IllegalArgumentException(ctx + " must not relocate java/* classes");
                }
                if (from.equals(to)) {
                    throw new IllegalArgumentException(ctx + " relocation source equals target: " + from);
                }
                if (classRelocations.containsKey(from)) {
                    throw new IllegalArgumentException("Duplicate class relocation: " + from);
                }
                classRelocations.put(from, to);
            }
            for (Map.Entry<String, String> entry : classRelocations.entrySet()) {
                if (classRelocations.containsKey(entry.getValue())) {
                    throw new IllegalArgumentException("Chained class relocation is not allowed: " + entry.getKey() + " -> " + entry.getValue());
                }
            }
        }

        List<Path> safeRoots = roots == null ? List.of() : List.copyOf(roots);
        return new MigrationRules(
                Collections.unmodifiableMap(globalTypes),
                Collections.unmodifiableMap(memberMappings),
                Collections.unmodifiableMap(typeAdapters),
                Collections.unmodifiableMap(classRelocations),
                safeRoots
        );
    }

    public boolean isEmpty() {
        return globalTypes.isEmpty() && memberMappings.isEmpty() && typeAdapters.isEmpty() && classRelocations.isEmpty();
    }

    public Set<String> markers() {
        return markers;
    }

    public Map<String, String> relocations() {
        return classRelocations;
    }

    public boolean isRelocated(String internalName) {
        return classRelocations.containsKey(internalName);
    }

    public boolean touches(ClassNode node) {
        if (isEmpty() || node == null) {
            return false;
        }
        if (node.superName != null && classRelocations.containsKey(node.superName)) {
            return true;
        }
        if (node.interfaces != null) {
            for (String iface : node.interfaces) {
                if (classRelocations.containsKey(iface)) {
                    return true;
                }
            }
        }
        return !markers.isEmpty();
    }

    public String remapDescriptor(String descriptor) {
        if (descriptor == null) {
            return null;
        }
        if (descriptor.startsWith("(")) {
            Type[] args = Type.getArgumentTypes(descriptor);
            Type ret = Type.getReturnType(descriptor);
            boolean changed = false;
            Type[] mappedArgs = new Type[args.length];
            for (int i = 0; i < args.length; i++) {
                String d = args[i].getDescriptor();
                String mapped = globalTypes.getOrDefault(d, d);
                if (!mapped.equals(d)) {
                    changed = true;
                }
                mappedArgs[i] = Type.getType(mapped);
            }
            String retDesc = ret.getDescriptor();
            String mappedRet = globalTypes.getOrDefault(retDesc, retDesc);
            if (!mappedRet.equals(retDesc)) {
                changed = true;
            }
            return changed ? Type.getMethodDescriptor(Type.getType(mappedRet), mappedArgs) : descriptor;
        }
        return globalTypes.getOrDefault(descriptor, descriptor);
    }

    public Optional<Member> resolveTarget(Query query) {
        if (query == null) {
            return Optional.empty();
        }
        String key = query.owner() + "." + query.name() + query.descriptor();
        Member explicit = memberMappings.get(key);
        if (explicit != null) {
            return Optional.of(explicit);
        }

        String remapped = remapDescriptor(query.descriptor());
        if (remapped.equals(query.descriptor())) {
            return Optional.empty();
        }

        ClassNode ownerNode = loadClass(query.owner());
        if (ownerNode == null) {
            return Optional.empty();
        }
        Hierarchy.Declaration decl = hierarchy.resolve(ownerNode, query.name(), remapped);
        if (decl == null) {
            return Optional.empty();
        }
        if ((decl.access() & Opcodes.ACC_PUBLIC) == 0) {
            return Optional.empty();
        }
        boolean declStatic = (decl.access() & Opcodes.ACC_STATIC) != 0;
        if (declStatic != query.isStatic()) {
            return Optional.empty();
        }
        if (query.isWrite() && (decl.access() & Opcodes.ACC_FINAL) != 0) {
            return Optional.empty();
        }
        if (query.descriptor().startsWith("(")) {
            ClassNode declOwner = loadClass(decl.owner());
            boolean declInterface = declOwner != null && (declOwner.access & Opcodes.ACC_INTERFACE) != 0;
            if (declInterface != query.isInterface() && !declStatic) {
                return Optional.empty();
            }
        }
        return Optional.of(new Member(decl.owner(), query.name(), remapped));
    }

    public boolean canConvert(Type from, Type to) {
        if (from.equals(to)) {
            return true;
        }
        if (typeAdapters.containsKey(new Pair(from.getDescriptor(), to.getDescriptor()))) {
            return true;
        }
        if (isBoxPair(from, to)) {
            return true;
        }
        return isWidening(from, to);
    }

    public boolean emitConversion(GeneratorAdapter mv, Type from, Type to) {
        if (from.equals(to)) {
            return true;
        }
        Member adapter = typeAdapters.get(new Pair(from.getDescriptor(), to.getDescriptor()));
        if (adapter != null) {
            mv.invokeStatic(Type.getObjectType(adapter.owner()), new Method(adapter.name(), adapter.descriptor()));
            return true;
        }
        if (isPrimitive(from) && isWrapperOf(to, from)) {
            mv.box(from);
            return true;
        }
        if (isWrapper(from) && isPrimitive(to) && isWrapperOf(from, to)) {
            mv.unbox(to);
            return true;
        }
        if (isWidening(from, to)) {
            mv.cast(from, to);
            return true;
        }
        return false;
    }

    public ClassNode loadClass(String internalName) {
        if (internalName == null || !isSafeResourcePath(internalName)) {
            return null;
        }
        ClassNode cached = classCache.get(internalName);
        if (cached != null) {
            return cached == MISSING ? null : cached;
        }
        ClassNode loaded = readClassHeader(internalName);
        classCache.put(internalName, loaded == null ? MISSING : loaded);
        return loaded;
    }

    private ClassNode readClassHeader(String internalName) {
        String entry = internalName + ".class";
        if (internalName.startsWith("java/")) {
            try (InputStream in = Object.class.getResourceAsStream("/" + entry)) {
                if (in != null) {
                    return parseHeader(in.readAllBytes());
                }
            } catch (IOException ignored) {
            }
        }
        List<Path> candidates = index.classLocations().getOrDefault(internalName, roots);
        for (Path root : candidates) {
            Path resolved = root.resolve(entry);
            if (Files.isRegularFile(resolved)) {
                try {
                    return parseHeader(Files.readAllBytes(resolved));
                } catch (IOException ignored) {
                }
            }
        }
        try (InputStream in = MigrationRules.class.getClassLoader().getResourceAsStream(entry)) {
            if (in != null) {
                return parseHeader(in.readAllBytes());
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static ClassNode parseHeader(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node;
    }

    private static boolean isSafeResourcePath(String internalName) {
        return !internalName.isEmpty()
                && !internalName.startsWith("/")
                && !internalName.contains("..")
                && internalName.indexOf('\\') < 0
                && internalName.indexOf(':') < 0;
    }

    private static Set<String> buildMarkers(
            Map<String, String> globalTypes,
            Map<String, Member> memberMappings,
            Map<String, String> classRelocations
    ) {
        Set<String> set = new LinkedHashSet<>();
        for (String desc : globalTypes.keySet()) {
            set.add(desc);
            if (desc.startsWith("L") && desc.endsWith(";")) {
                set.add(desc.substring(1, desc.length() - 1));
            }
        }
        for (Member member : memberMappings.values()) {
            set.add(member.owner());
        }
        for (String key : memberMappings.keySet()) {
            int dot = key.indexOf('.');
            if (dot > 0) {
                set.add(key.substring(0, dot));
            }
        }
        set.addAll(classRelocations.keySet());
        return Collections.unmodifiableSet(set);
    }

    private static boolean isPrimitive(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN, Type.CHAR, Type.BYTE, Type.SHORT, Type.INT, Type.FLOAT, Type.LONG, Type.DOUBLE -> true;
            default -> false;
        };
    }

    private static boolean isWrapper(Type type) {
        if (type.getSort() != Type.OBJECT) {
            return false;
        }
        return switch (type.getInternalName()) {
            case "java/lang/Boolean",
                 "java/lang/Byte",
                 "java/lang/Character",
                 "java/lang/Short",
                 "java/lang/Integer",
                 "java/lang/Long",
                 "java/lang/Float",
                 "java/lang/Double" -> true;
            default -> false;
        };
    }

    private static boolean isWrapperOf(Type wrapper, Type primitive) {
        if (wrapper.getSort() != Type.OBJECT) {
            return false;
        }
        String name = wrapper.getInternalName();
        return switch (primitive.getSort()) {
            case Type.BOOLEAN -> "java/lang/Boolean".equals(name);
            case Type.BYTE -> "java/lang/Byte".equals(name);
            case Type.CHAR -> "java/lang/Character".equals(name);
            case Type.SHORT -> "java/lang/Short".equals(name);
            case Type.INT -> "java/lang/Integer".equals(name);
            case Type.LONG -> "java/lang/Long".equals(name);
            case Type.FLOAT -> "java/lang/Float".equals(name);
            case Type.DOUBLE -> "java/lang/Double".equals(name);
            default -> false;
        };
    }

    private static boolean isBoxPair(Type from, Type to) {
        return (isPrimitive(from) && isWrapperOf(to, from)) || (isWrapper(from) && isPrimitive(to) && isWrapperOf(from, to));
    }

    private static boolean isWidening(Type from, Type to) {
        int fs = from.getSort();
        int ts = to.getSort();
        return switch (fs) {
            case Type.BYTE -> ts == Type.SHORT || ts == Type.INT || ts == Type.LONG || ts == Type.FLOAT || ts == Type.DOUBLE;
            case Type.CHAR, Type.SHORT -> ts == Type.INT || ts == Type.LONG || ts == Type.FLOAT || ts == Type.DOUBLE;
            case Type.INT -> ts == Type.LONG || ts == Type.DOUBLE;
            case Type.FLOAT -> ts == Type.DOUBLE;
            default -> false;
        };
    }

    private static String readResource(String path) {
        try (InputStream in = MigrationRules.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("Missing bundled resource: " + path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read bundled resource: " + path, e);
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

    private static String requireString(Object value, String context) {
        if (value instanceof String s && !s.isEmpty()) {
            return s;
        }
        throw new IllegalArgumentException(context + " must be a non-empty string");
    }

    private static String requireFieldDesc(String value, String context) {
        if (!FIELD_DESC.matcher(value).matches()) {
            throw new IllegalArgumentException(context + " is not a valid field descriptor: " + value);
        }
        return value;
    }

    private static String requireDesc(String value, String context) {
        if (!FIELD_DESC.matcher(value).matches() && !METHOD_DESC.matcher(value).matches()) {
            throw new IllegalArgumentException(context + " is not a valid descriptor: " + value);
        }
        return value;
    }

    private static String requireMemberName(String value, String context) {
        if (!MEMBER_NAME.matcher(value).matches()) {
            throw new IllegalArgumentException(context + " is not a valid member name: " + value);
        }
        return value;
    }

    private static String requireInternalClass(String value, String context) {
        if (!INTERNAL_CLASS.matcher(value).matches()) {
            throw new IllegalArgumentException(context + " is not a valid internal class name: " + value);
        }
        return value;
    }
}
