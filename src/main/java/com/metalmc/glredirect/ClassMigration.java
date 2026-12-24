package com.metalmc.glredirect;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.GeneratorAdapter;
import org.objectweb.asm.commons.Method;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class ClassMigration {
    private final MigrationRules rules;
    private final ClassNode caller;
    private final Set<String> names = new LinkedHashSet<>();
    private final List<MethodNode> bridges = new ArrayList<>();
    private boolean changed;

    private ClassMigration(MigrationRules rules, ClassNode caller) {
        this.rules = rules;
        this.caller = caller;
        if (caller.methods != null) {
            for (MethodNode m : caller.methods) {
                names.add(m.name);
            }
        }
    }

    public static ClassNode rewrite(MigrationRules rules, ClassNode source) {
        if (rules == null || rules.isEmpty() || source == null) {
            return null;
        }
        if (rules.isRelocated(source.name) || GlCandidateScanner.mixinAnnotation(source)) {
            return null;
        }
        if (!rules.touches(source)) {
            return null;
        }

        ClassNode copy = new ClassNode();
        source.accept(copy);

        ClassMigration migration = new ClassMigration(rules, copy);
        migration.rewriteMembers();

        ClassNode output = copy;
        boolean relocated = false;
        if (!rules.relocations().isEmpty()) {
            ClassNode remapped = new ClassNode();
            SimpleRemapper remapper = new SimpleRemapper(rules.relocations());
            copy.accept(new ClassRemapper(remapped, remapper));
            if (hasCollisions(remapped)) {
                return null;
            }
            output = remapped;
            relocated = true;
        }

        if (!migration.changed && !relocated) {
            return null;
        }
        if (!migration.bridges.isEmpty()) {
            if (output.methods == null) {
                output.methods = new ArrayList<>();
            }
            output.methods.addAll(migration.bridges);
        }
        return output;
    }

    private void rewriteMembers() {
        if (caller.methods == null) {
            return;
        }
        for (MethodNode method : caller.methods) {
            InsnList insns = method.instructions;
            if (insns == null) {
                continue;
            }
            for (AbstractInsnNode insn = insns.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof FieldInsnNode fieldInsn) {
                    boolean isStatic = fieldInsn.getOpcode() == Opcodes.GETSTATIC || fieldInsn.getOpcode() == Opcodes.PUTSTATIC;
                    boolean isWrite = fieldInsn.getOpcode() == Opcodes.PUTSTATIC || fieldInsn.getOpcode() == Opcodes.PUTFIELD;
                    MigrationRules.Query query = new MigrationRules.Query(
                            fieldInsn.owner,
                            fieldInsn.name,
                            fieldInsn.desc,
                            isStatic,
                            isWrite,
                            false
                    );
                    Optional<MigrationRules.Member> targetOpt = rules.resolveTarget(query);
                    if (targetOpt.isPresent()) {
                        MigrationRules.Member target = targetOpt.get();
                        fieldInsn.owner = target.owner();
                        fieldInsn.name = target.name();
                        fieldInsn.desc = target.descriptor();
                        changed = true;
                    }
                } else if (insn instanceof MethodInsnNode methodInsn) {
                    if (methodInsn.getOpcode() == Opcodes.INVOKESPECIAL) {
                        continue;
                    }
                    boolean isStatic = methodInsn.getOpcode() == Opcodes.INVOKESTATIC;
                    boolean isInterface = methodInsn.getOpcode() == Opcodes.INVOKEINTERFACE || methodInsn.itf;
                    MigrationRules.Query query = new MigrationRules.Query(
                            methodInsn.owner,
                            methodInsn.name,
                            methodInsn.desc,
                            isStatic,
                            false,
                            isInterface
                    );
                    Optional<MigrationRules.Member> targetOpt = rules.resolveTarget(query);
                    if (targetOpt.isPresent()) {
                        MigrationRules.Member target = targetOpt.get();
                        methodInsn.owner = target.owner();
                        methodInsn.name = target.name();
                        methodInsn.desc = target.descriptor();
                        changed = true;
                    }
                } else if (insn instanceof LdcInsnNode ldcInsn) {
                    Object rewritten = rewriteConstant(ldcInsn.cst);
                    if (rewritten != ldcInsn.cst) {
                        ldcInsn.cst = rewritten;
                        changed = true;
                    }
                } else if (insn instanceof InvokeDynamicInsnNode indyInsn) {
                    Handle bsm = rewriteHandle(indyInsn.bsm);
                    if (bsm != indyInsn.bsm) {
                        indyInsn.bsm = bsm;
                        changed = true;
                    }
                    if (indyInsn.bsmArgs != null) {
                        Object[] args = indyInsn.bsmArgs.clone();
                        boolean argChanged = false;
                        for (int i = 0; i < args.length; i++) {
                            Object rewritten = rewriteConstant(args[i]);
                            if (rewritten != args[i]) {
                                args[i] = rewritten;
                                argChanged = true;
                            }
                        }
                        if (argChanged) {
                            indyInsn.bsmArgs = args;
                            changed = true;
                        }
                    }
                }
            }
        }
    }

    private Object rewriteConstant(Object cst) {
        if (cst instanceof Handle handle) {
            return rewriteHandle(handle);
        }
        if (cst instanceof ConstantDynamic cd) {
            Handle bsm = rewriteHandle(cd.getBootstrapMethod());
            int count = cd.getBootstrapMethodArgumentCount();
            Object[] args = new Object[count];
            boolean argChanged = bsm != cd.getBootstrapMethod();
            for (int i = 0; i < count; i++) {
                Object orig = cd.getBootstrapMethodArgument(i);
                Object updated = rewriteConstant(orig);
                args[i] = updated;
                if (updated != orig) {
                    argChanged = true;
                }
            }
            if (!argChanged) {
                return cd;
            }
            return new ConstantDynamic(cd.getName(), cd.getDescriptor(), bsm, args);
        }
        return cst;
    }

    private Handle rewriteHandle(Handle handle) {
        int tag = handle.getTag();
        boolean isField = tag == Opcodes.H_GETFIELD || tag == Opcodes.H_GETSTATIC || tag == Opcodes.H_PUTFIELD || tag == Opcodes.H_PUTSTATIC;
        boolean isStatic = tag == Opcodes.H_GETSTATIC || tag == Opcodes.H_PUTSTATIC || tag == Opcodes.H_INVOKESTATIC;
        boolean isWrite = tag == Opcodes.H_PUTFIELD || tag == Opcodes.H_PUTSTATIC;
        boolean isInterface = tag == Opcodes.H_INVOKEINTERFACE || handle.isInterface();

        MigrationRules.Query query = new MigrationRules.Query(
                handle.getOwner(),
                handle.getName(),
                handle.getDesc(),
                isStatic,
                isWrite,
                isInterface
        );
        Optional<MigrationRules.Member> targetOpt = rules.resolveTarget(query);
        if (targetOpt.isEmpty()) {
            return handle;
        }
        MigrationRules.Member target = targetOpt.get();
        if (target.descriptor().equals(handle.getDesc())) {
            return new Handle(tag, target.owner(), target.name(), target.descriptor(), isInterface);
        }
        return adapt(handle, target, isStatic, isWrite, isField, isInterface);
    }

    private Handle adapt(
            Handle original,
            MigrationRules.Member target,
            boolean isStatic,
            boolean isWrite,
            boolean isField,
            boolean isInterface
    ) {
        List<Type> params = new ArrayList<>();
        if (!isStatic) {
            params.add(Type.getObjectType(original.getOwner()));
        }
        if (isField && isWrite) {
            params.add(Type.getType(original.getDesc()));
        } else if (!isField) {
            params.addAll(List.of(Type.getArgumentTypes(original.getDesc())));
        }
        Type returnType = isField
                ? (isWrite ? Type.VOID_TYPE : Type.getType(original.getDesc()))
                : Type.getReturnType(original.getDesc());
        String bridgeDesc = Type.getMethodDescriptor(returnType, params.toArray(Type[]::new));

        boolean callerIsInterface = (caller.access & Opcodes.ACC_INTERFACE) != 0;
        int majorVersion = caller.version & 0xFFFF;
        if (callerIsInterface && majorVersion < 52) {
            return original;
        }

        int n = bridges.size();
        String bridgeName;
        do {
            bridgeName = "metalmc$bridge$" + n++;
        } while (!names.add(bridgeName));

        int visibility = (callerIsInterface && majorVersion < 53) ? Opcodes.ACC_PUBLIC : Opcodes.ACC_PRIVATE;
        MethodNode bridge = new MethodNode(
                visibility | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                bridgeName,
                bridgeDesc,
                null,
                null
        );
        GeneratorAdapter mv = new GeneratorAdapter(bridge, bridge.access, bridgeName, bridgeDesc);
        mv.visitCode();

        if (!isStatic) {
            mv.loadArg(0);
        }
        int argOffset = isStatic ? 0 : 1;
        if (isField) {
            Type origType = Type.getType(original.getDesc());
            Type targetType = Type.getType(target.descriptor());
            if (isWrite) {
                mv.loadArg(argOffset);
                if (!rules.emitConversion(mv, origType, targetType)) {
                    return original;
                }
                if (isStatic) {
                    mv.putStatic(Type.getObjectType(target.owner()), target.name(), targetType);
                } else {
                    mv.putField(Type.getObjectType(target.owner()), target.name(), targetType);
                }
            } else {
                if (isStatic) {
                    mv.getStatic(Type.getObjectType(target.owner()), target.name(), targetType);
                } else {
                    mv.getField(Type.getObjectType(target.owner()), target.name(), targetType);
                }
                if (!rules.emitConversion(mv, targetType, origType)) {
                    return original;
                }
            }
        } else {
            Type[] origArgs = Type.getArgumentTypes(original.getDesc());
            Type[] targetArgs = Type.getArgumentTypes(target.descriptor());
            if (origArgs.length != targetArgs.length) {
                return original;
            }
            for (int i = 0; i < origArgs.length; i++) {
                mv.loadArg(argOffset + i);
                if (!rules.emitConversion(mv, origArgs[i], targetArgs[i])) {
                    return original;
                }
            }
            Type ownerType = Type.getObjectType(target.owner());
            Method targetMethod = new Method(target.name(), target.descriptor());
            if (isStatic) {
                mv.invokeStatic(ownerType, targetMethod);
            } else if (isInterface) {
                mv.invokeInterface(ownerType, targetMethod);
            } else {
                mv.invokeVirtual(ownerType, targetMethod);
            }
            Type origRet = Type.getReturnType(original.getDesc());
            Type targetRet = Type.getReturnType(target.descriptor());
            if (origRet.getSort() != Type.VOID && !rules.emitConversion(mv, targetRet, origRet)) {
                return original;
            }
        }
        mv.returnValue();
        mv.endMethod();
        bridges.add(bridge);
        return new Handle(Opcodes.H_INVOKESTATIC, caller.name, bridgeName, bridgeDesc, callerIsInterface);
    }

    private static boolean hasCollisions(ClassNode node) {
        Set<String> fields = new LinkedHashSet<>();
        if (node.fields != null) {
            for (FieldNode f : node.fields) {
                if (!fields.add(f.name + ":" + f.desc)) {
                    return true;
                }
            }
        }
        Set<String> methods = new LinkedHashSet<>();
        if (node.methods != null) {
            for (MethodNode m : node.methods) {
                if (!methods.add(m.name + m.desc)) {
                    return true;
                }
            }
        }
        return false;
    }
}
