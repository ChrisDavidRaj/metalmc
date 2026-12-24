package com.metalmc.glredirect;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class GlSourceCoverage {
    private static final String MIXIN_DESCRIPTOR = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String OVERWRITE_DESCRIPTOR = "Lorg/spongepowered/asm/mixin/Overwrite;";

    private final Map<String, String> superNames = new LinkedHashMap<>();
    private final Map<String, Set<String>> staticMethods = new LinkedHashMap<>();
    private final Map<String, Set<String>> overwrittenMethods = new LinkedHashMap<>();

    public void addLwjglClass(byte[] bytecode) {
        ClassNode node = new ClassNode();
        new ClassReader(bytecode).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        superNames.put(node.name, node.superName);
        if (node.methods == null || node.methods.isEmpty()) {
            return;
        }
        Set<String> methods = staticMethods.computeIfAbsent(node.name, k -> new LinkedHashSet<>());
        for (MethodNode method : node.methods) {
            if ((method.access & Opcodes.ACC_STATIC) != 0) {
                methods.add(method.name + method.desc);
            }
        }
    }

    public void addOwnMixin(byte[] bytecode) {
        ClassNode node = new ClassNode();
        new ClassReader(bytecode).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        Set<String> targets = mixinTargets(node);
        if (targets.isEmpty() || node.methods == null) {
            return;
        }
        for (MethodNode method : node.methods) {
            if ((method.access & Opcodes.ACC_STATIC) == 0) {
                continue;
            }
            if (!hasAnnotation(method.visibleAnnotations, OVERWRITE_DESCRIPTOR)
                    && !hasAnnotation(method.invisibleAnnotations, OVERWRITE_DESCRIPTOR)) {
                continue;
            }
            String sig = method.name + method.desc;
            for (String target : targets) {
                overwrittenMethods.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(sig);
            }
        }
    }

    public Set<String> overwritten() {
        Set<String> result = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : overwrittenMethods.entrySet()) {
            for (String sig : entry.getValue()) {
                result.add(entry.getKey() + "." + sig);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    public Set<String> coveredCallSites() {
        Set<String> covered = new LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : overwrittenMethods.entrySet()) {
            for (String sig : entry.getValue()) {
                covered.add(entry.getKey() + "." + sig);
            }
        }
        for (String owner : superNames.keySet()) {
            String cursor = owner;
            Set<String> visited = new LinkedHashSet<>();
            while (cursor != null && visited.add(cursor)) {
                Set<String> overwritten = overwrittenMethods.get(cursor);
                if (overwritten != null) {
                    for (String sig : overwritten) {
                        covered.add(owner + "." + sig);
                    }
                }
                cursor = superNames.get(cursor);
            }
        }
        return Collections.unmodifiableSet(covered);
    }

    private static Set<String> mixinTargets(ClassNode node) {
        AnnotationNode mixin = findAnnotation(node.invisibleAnnotations, MIXIN_DESCRIPTOR);
        if (mixin == null) {
            mixin = findAnnotation(node.visibleAnnotations, MIXIN_DESCRIPTOR);
        }
        if (mixin == null || mixin.values == null) {
            return Set.of();
        }
        Set<String> targets = new LinkedHashSet<>();
        for (int i = 0; i + 1 < mixin.values.size(); i += 2) {
            String key = (String) mixin.values.get(i);
            Object val = mixin.values.get(i + 1);
            if ("value".equals(key) && val instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Type type) {
                        targets.add(type.getInternalName());
                    }
                }
            } else if ("targets".equals(key) && val instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String s && !s.isEmpty()) {
                        targets.add(s.replace('.', '/'));
                    }
                }
            }
        }
        return targets;
    }

    private static boolean hasAnnotation(List<AnnotationNode> annotations, String descriptor) {
        return findAnnotation(annotations, descriptor) != null;
    }

    private static AnnotationNode findAnnotation(List<AnnotationNode> annotations, String descriptor) {
        if (annotations == null) {
            return null;
        }
        for (AnnotationNode annotation : annotations) {
            if (descriptor.equals(annotation.desc)) {
                return annotation;
            }
        }
        return null;
    }
}
