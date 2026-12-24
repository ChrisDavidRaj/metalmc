package com.metalmc.glredirect;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

public final class Hierarchy {
    private final Function<String, ClassNode> lookup;

    public Hierarchy(Function<String, ClassNode> lookup) {
        this.lookup = lookup;
    }

    public record Declaration(String owner, int access) {
    }

    public Declaration resolve(ClassNode start, String name, String descriptor) {
        if (start == null) {
            return null;
        }
        if (descriptor.startsWith("(")) {
            return resolveMethod(start, name, descriptor);
        }
        return resolveField(start, name, descriptor);
    }

    private Declaration resolveField(ClassNode start, String name, String descriptor) {
        Set<String> visited = new LinkedHashSet<>();
        return resolveFieldRecursive(start, name, descriptor, visited);
    }

    private Declaration resolveFieldRecursive(ClassNode node, String name, String descriptor, Set<String> visited) {
        if (node == null || !visited.add(node.name)) {
            return null;
        }
        if (node.fields != null) {
            for (FieldNode field : node.fields) {
                if (field.name.equals(name) && field.desc.equals(descriptor)) {
                    return new Declaration(node.name, field.access);
                }
            }
        }
        if (node.interfaces != null) {
            for (String iface : node.interfaces) {
                Declaration found = resolveFieldRecursive(lookup.apply(iface), name, descriptor, visited);
                if (found != null) {
                    return found;
                }
            }
        }
        if (node.superName != null) {
            return resolveFieldRecursive(lookup.apply(node.superName), name, descriptor, visited);
        }
        return null;
    }

    private Declaration resolveMethod(ClassNode start, String name, String descriptor) {
        List<ClassNode> chain = new ArrayList<>();
        Set<String> seenClasses = new LinkedHashSet<>();
        ClassNode cursor = start;
        while (cursor != null && seenClasses.add(cursor.name)) {
            chain.add(cursor);
            if (cursor.methods != null) {
                for (MethodNode method : cursor.methods) {
                    if (method.name.equals(name) && method.desc.equals(descriptor)) {
                        return new Declaration(cursor.name, method.access);
                    }
                }
            }
            cursor = cursor.superName == null ? null : lookup.apply(cursor.superName);
        }

        Map<String, ClassNode> interfaces = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        for (ClassNode cls : chain) {
            if (cls.interfaces != null) {
                for (String iface : cls.interfaces) {
                    if (!interfaces.containsKey(iface)) {
                        queue.add(iface);
                    }
                }
            }
        }
        while (!queue.isEmpty()) {
            String ifaceName = queue.removeFirst();
            if (interfaces.containsKey(ifaceName)) {
                continue;
            }
            ClassNode ifaceNode = lookup.apply(ifaceName);
            if (ifaceNode == null) {
                continue;
            }
            interfaces.put(ifaceName, ifaceNode);
            if (ifaceNode.interfaces != null) {
                for (String parent : ifaceNode.interfaces) {
                    if (!interfaces.containsKey(parent)) {
                        queue.add(parent);
                    }
                }
            }
        }

        Map<String, Declaration> candidates = new LinkedHashMap<>();
        for (ClassNode ifaceNode : interfaces.values()) {
            if (ifaceNode.methods == null) {
                continue;
            }
            for (MethodNode method : ifaceNode.methods) {
                if (method.name.equals(name) && method.desc.equals(descriptor)) {
                    if ((method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)) != 0) {
                        continue;
                    }
                    candidates.put(ifaceNode.name, new Declaration(ifaceNode.name, method.access));
                    break;
                }
            }
        }

        if (candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.values().iterator().next();
        }

        discardParents(candidates, interfaces);
        if (candidates.size() == 1) {
            return candidates.values().iterator().next();
        }

        Declaration concrete = null;
        int concreteCount = 0;
        for (Declaration decl : candidates.values()) {
            if ((decl.access() & Opcodes.ACC_ABSTRACT) == 0) {
                concrete = decl;
                concreteCount++;
            }
        }
        if (concreteCount == 1) {
            return concrete;
        }
        return candidates.values().iterator().next();
    }

    private static void discardParents(Map<String, Declaration> candidates, Map<String, ClassNode> interfaces) {
        Set<String> toRemove = new LinkedHashSet<>();
        for (String name : candidates.keySet()) {
            ClassNode node = interfaces.get(name);
            if (node == null || node.interfaces == null) {
                continue;
            }
            Deque<String> stack = new ArrayDeque<>(node.interfaces);
            Set<String> visited = new LinkedHashSet<>();
            while (!stack.isEmpty()) {
                String parent = stack.removeFirst();
                if (!visited.add(parent)) {
                    continue;
                }
                if (candidates.containsKey(parent)) {
                    toRemove.add(parent);
                }
                ClassNode parentNode = interfaces.get(parent);
                if (parentNode != null && parentNode.interfaces != null) {
                    stack.addAll(parentNode.interfaces);
                }
            }
        }
        for (String removed : toRemove) {
            candidates.remove(removed);
        }
    }
}
