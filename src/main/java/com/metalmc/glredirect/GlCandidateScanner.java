package com.metalmc.glredirect;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

public final class GlCandidateScanner {
    private static final String MIXIN_DESCRIPTOR = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final int HIT_GL = 1;
    private static final int HIT_TYPE = 2;

    private final GlRedirectRules rules;
    private final GlCallRewriter rewriter;
    private final List<String> typeMarkers;
    private final List<String> gsmSelectors;

    public record Incomplete(String className, int unmapped, int unsupported, List<String> missing) {
    }

    public record Result(
            Set<String> candidates,
            Map<String, String> mixinExcluded,
            Map<String, String> excluded,
            int classes,
            Set<String> typeCandidates,
            List<Incomplete> incomplete
    ) {
        public static Result empty() {
            return new Result(Set.of(), Map.of(), Map.of(), 0, Set.of(), List.of());
        }
    }

    private static final class Collector {
        final Set<String> candidates = new LinkedHashSet<>();
        final Map<String, String> mixinExcluded = new LinkedHashMap<>();
        final Map<String, String> excluded = new LinkedHashMap<>();
        final Set<String> typeCandidates = new LinkedHashSet<>();
        final List<Incomplete> incomplete = new ArrayList<>();
        int classes;

        Result build() {
            return new Result(
                    Collections.unmodifiableSet(candidates),
                    Collections.unmodifiableMap(mixinExcluded),
                    Collections.unmodifiableMap(excluded),
                    classes,
                    Collections.unmodifiableSet(typeCandidates),
                    Collections.unmodifiableList(incomplete)
            );
        }
    }

    private static final class PathFilterCheck {
        private final BiPredicate<String, String> filter;
        private final Map<String, Boolean> dirCache = new HashMap<>();

        PathFilterCheck(BiPredicate<String, String> filter) {
            this.filter = filter;
        }

        boolean allows(String entryName) {
            if (filter == null) {
                return true;
            }
            int slash = 0;
            while ((slash = entryName.indexOf('/', slash)) >= 0) {
                String dir = entryName.substring(0, slash + 1);
                Boolean allowed = dirCache.get(dir);
                if (allowed == null) {
                    allowed = filter.test(dir, "");
                    dirCache.put(dir, allowed);
                }
                if (!allowed) {
                    return false;
                }
                slash++;
            }
            return filter.test(entryName, "");
        }
    }

    public GlCandidateScanner(GlRedirectRules rules) {
        this(rules, List.of());
    }

    public GlCandidateScanner(GlRedirectRules rules, Collection<String> typeMarkers) {
        this.rules = rules;
        this.rewriter = new GlCallRewriter(rules);
        List<String> markers = new ArrayList<>();
        if (typeMarkers != null) {
            for (String marker : typeMarkers) {
                if (marker != null && !marker.isEmpty()) {
                    markers.add(marker);
                }
            }
        }
        this.typeMarkers = List.copyOf(markers);
        this.gsmSelectors = List.of();
    }

    public Result scan(Path root) throws IOException {
        Collector collector = new Collector();
        Path normalized = root.toAbsolutePath().normalize();
        Files.walkFileTree(normalized, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                String rel = normalized.relativize(file).toString().replace('\\', '/');
                if (rel.endsWith(".class")) {
                    scanClass(Files.readAllBytes(file), collector);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return collector.build();
    }

    public Result scanJar(Path jarPath, BiPredicate<String, String> filter) throws IOException {
        Collector collector = new Collector();
        PathFilterCheck check = new PathFilterCheck(filter);
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!isPlainEntryName(name) || !name.endsWith(".class") || !check.allows(name)) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    scanClass(in.readAllBytes(), collector);
                }
            }
        }
        return collector.build();
    }

    public Result scanNestedJar(Path nestedJarPath, BiPredicate<String, String> filter) throws IOException {
        Collector collector = new Collector();
        PathFilterCheck check = new PathFilterCheck(filter);
        Set<String> seen = new LinkedHashSet<>();
        byte[] jarBytes = Files.readAllBytes(nestedJarPath);
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!isPlainEntryName(name)) {
                    continue;
                }
                if (!seen.add(name)) {
                    throw new IOException("Duplicate entry in nested jar: " + name);
                }
                if (!name.endsWith(".class") || !check.allows(name)) {
                    continue;
                }
                scanClass(zis.readAllBytes(), collector);
            }
        } catch (ZipException e) {
            return null;
        }
        return collector.build();
    }

    public static List<String> listJarClasses(Path jarPath, BiPredicate<String, String> filter) throws IOException {
        List<String> result = new ArrayList<>();
        PathFilterCheck check = new PathFilterCheck(filter);
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!isPlainEntryName(name) || !name.endsWith(".class") || !check.allows(name)) {
                    continue;
                }
                result.add(name.substring(0, name.length() - 6));
            }
        }
        return result;
    }

    public void scanClass(
            byte[] bytecode,
            Set<String> candidates,
            Map<String, String> mixinExcluded,
            Map<String, String> excluded
    ) {
        Collector collector = new Collector();
        scanClass(bytecode, collector);
        candidates.addAll(collector.candidates);
        mixinExcluded.putAll(collector.mixinExcluded);
        excluded.putAll(collector.excluded);
    }

    private void scanClass(byte[] bytecode, Collector collector) {
        collector.classes++;
        int hits = constantHits(bytecode);
        if (hits == 0) {
            return;
        }
        boolean hasGl = (hits & HIT_GL) != 0;
        boolean hasType = (hits & HIT_TYPE) != 0;

        ClassNode node = new ClassNode();
        int readFlags = hasGl
                ? (ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES)
                : (ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        try {
            new ClassReader(bytecode).accept(node, readFlags);
        } catch (RuntimeException e) {
            return;
        }

        if (node.name == null) {
            return;
        }
        String dotName = node.name.replace('/', '.');
        boolean isMixin = mixinAnnotation(node);

        if (hasType && !isMixin) {
            collector.typeCandidates.add(dotName);
        }
        if (!hasGl) {
            return;
        }

        GlRedirectRules.Exclusion exclusion = rules.exclusionFor(dotName);
        if (exclusion != null) {
            collector.excluded.put(dotName, exclusion.id());
            return;
        }

        GlCallRewriter.Result result = rewriter.rewrite(node);
        if (result.outcome() == GlCallRewriter.Outcome.NO_GL) {
            return;
        }

        if (isMixin) {
            collector.mixinExcluded.put(dotName, "mixin");
            return;
        }

        if (result.outcome() == GlCallRewriter.Outcome.INCOMPLETE) {
            collector.incomplete.add(new Incomplete(
                    dotName,
                    result.unmapped(),
                    result.unsupported(),
                    result.missing()
            ));
            collector.candidates.add(dotName);
        } else {
            collector.candidates.add(dotName);
        }
    }

    public boolean referencesGl(byte[] bytecode) {
        return (constantHits(bytecode) & HIT_GL) != 0;
    }

    public static boolean mixinAnnotation(ClassNode node) {
        return hasAnnotation(node.invisibleAnnotations, MIXIN_DESCRIPTOR)
                || hasAnnotation(node.visibleAnnotations, MIXIN_DESCRIPTOR);
    }

    private int constantHits(byte[] bytecode) {
        String text = new String(bytecode, StandardCharsets.ISO_8859_1);
        int hits = 0;
        if (text.contains(GlRedirectRules.GL_PREFIX)) {
            hits |= HIT_GL;
        } else if (text.contains(GlRedirectRules.GL_STATE_MANAGER)) {
            if (gsmSelectors.isEmpty()) {
                hits |= HIT_GL;
            } else {
                for (String selector : gsmSelectors) {
                    if (text.contains(selector)) {
                        hits |= HIT_GL;
                        break;
                    }
                }
            }
        }
        if (!typeMarkers.isEmpty()) {
            for (String marker : typeMarkers) {
                if (text.contains(marker)) {
                    hits |= HIT_TYPE;
                    break;
                }
            }
        }
        return hits;
    }

    static boolean isPlainEntryName(String name) {
        if (name == null || name.isEmpty() || name.startsWith("/") || name.indexOf('\\') >= 0 || name.contains("//")) {
            return false;
        }
        int start = 0;
        int len = name.length();
        while (start < len) {
            int slash = name.indexOf('/', start);
            int end = slash < 0 ? len : slash;
            int segLen = end - start;
            if (segLen == 0) {
                return false;
            }
            if (segLen == 1 && name.charAt(start) == '.') {
                return false;
            }
            if (segLen == 2 && name.charAt(start) == '.' && name.charAt(start + 1) == '.') {
                return false;
            }
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        return true;
    }

    private static boolean hasAnnotation(List<AnnotationNode> annotations, String descriptor) {
        if (annotations == null) {
            return false;
        }
        for (AnnotationNode annotation : annotations) {
            if (descriptor.equals(annotation.desc)) {
                return true;
            }
        }
        return false;
    }
}
