package com.metalmc.glredirect;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class GlCallRewriter {
    private static final int MISSING_LIMIT = 32;

    private final GlRedirectRules rules;

    public enum Outcome {
        NO_GL,
        INCOMPLETE,
        REWRITTEN
    }

    public record Result(
            Outcome outcome,
            int direct,
            int ldc,
            int indy,
            int unmapped,
            int unsupported,
            List<String> missing,
            int capabilities
    ) {
    }

    public GlCallRewriter(GlRedirectRules rules) {
        this.rules = rules;
    }

    public Result rewrite(ClassNode classNode) {
        int direct = 0;
        int ldc = 0;
        int indy = 0;
        int unmapped = 0;
        int unsupported = 0;
        int capabilities = 0;
        Set<String> missing = new LinkedHashSet<>();
        List<Runnable> edits = new ArrayList<>();

        if (classNode.methods != null) {
            for (MethodNode method : classNode.methods) {
                InsnList insns = method.instructions;
                if (insns == null) {
                    continue;
                }
                for (AbstractInsnNode insn = insns.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode methodInsn) {
                        if (!rules.isRedirectSite(methodInsn.owner, methodInsn.name, methodInsn.desc)) {
                            continue;
                        }
                        if (methodInsn.getOpcode() == Opcodes.INVOKESTATIC && !methodInsn.itf) {
                            if (rules.isMapped(methodInsn.owner, methodInsn.name, methodInsn.desc)) {
                                direct++;
                                MethodInsnNode target = methodInsn;
                                edits.add(() -> target.owner = GlRedirectRules.DISPATCH);
                                continue;
                            }
                            if (rules.isSourceCovered(methodInsn.owner, methodInsn.name, methodInsn.desc)) {
                                continue;
                            }
                        }
                        unmapped++;
                        recordMissing(missing, GlRedirectRules.key(methodInsn.owner, methodInsn.name, methodInsn.desc));
                    } else if (insn instanceof FieldInsnNode fieldInsn) {
                        if (rules.isCapabilityRead(fieldInsn.getOpcode(), fieldInsn.owner, fieldInsn.desc)) {
                            capabilities++;
                            FieldInsnNode target = fieldInsn;
                            edits.add(() -> {
                                InsnList replacement = new InsnList();
                                replacement.add(new InsnNode(Opcodes.POP));
                                replacement.add(new LdcInsnNode(target.name));
                                replacement.add(new MethodInsnNode(
                                        Opcodes.INVOKESTATIC,
                                        GlRedirectRules.DISPATCH,
                                        GlRedirectRules.CAPABILITY_METHOD,
                                        GlRedirectRules.CAPABILITY_DESCRIPTOR,
                                        false
                                ));
                                insns.insertBefore(target, replacement);
                                insns.remove(target);
                            });
                        } else if (rules.isFunctionAddressRead(fieldInsn.getOpcode(), fieldInsn.owner, fieldInsn.desc)) {
                            capabilities++;
                            boolean served = rules.isFunctionServed(fieldInsn.name);
                            FieldInsnNode target = fieldInsn;
                            edits.add(() -> {
                                InsnList replacement = new InsnList();
                                replacement.add(new InsnNode(Opcodes.POP));
                                replacement.add(new InsnNode(served ? Opcodes.LCONST_1 : Opcodes.LCONST_0));
                                insns.insertBefore(target, replacement);
                                insns.remove(target);
                            });
                        } else if (rules.isGlOwner(fieldInsn.owner)) {
                            unmapped++;
                            recordMissing(missing, GlRedirectRules.key(fieldInsn.owner, fieldInsn.name, ":" + fieldInsn.desc));
                        }
                    } else if (insn instanceof LdcInsnNode ldcInsn) {
                        Object cst = ldcInsn.cst;
                        if (cst instanceof Handle handle) {
                            if (rules.isRedirectSite(handle.getOwner(), handle.getName(), handle.getDesc())) {
                                if (handle.getTag() == Opcodes.H_INVOKESTATIC
                                        && !handle.isInterface()
                                        && rules.isMapped(handle.getOwner(), handle.getName(), handle.getDesc())) {
                                    ldc++;
                                    Handle replacement = new Handle(
                                            Opcodes.H_INVOKESTATIC,
                                            GlRedirectRules.DISPATCH,
                                            handle.getName(),
                                            handle.getDesc(),
                                            false
                                    );
                                    LdcInsnNode target = ldcInsn;
                                    edits.add(() -> target.cst = replacement);
                                } else if (handle.getTag() != Opcodes.H_INVOKESTATIC
                                        || handle.isInterface()
                                        || !rules.isSourceCovered(handle.getOwner(), handle.getName(), handle.getDesc())) {
                                    unmapped++;
                                    recordMissing(missing, GlRedirectRules.key(handle.getOwner(), handle.getName(), handle.getDesc()));
                                }
                            }
                        } else if (cst instanceof ConstantDynamic) {
                            unsupported++;
                            recordMissing(missing, "[ConstantDynamic]");
                        }
                    } else if (insn instanceof InvokeDynamicInsnNode indyInsn) {
                        Object[] args = indyInsn.bsmArgs;
                        if (args == null) {
                            continue;
                        }
                        for (int i = 0; i < args.length; i++) {
                            Object arg = args[i];
                            if (arg instanceof Handle handle) {
                                if (rules.isRedirectSite(handle.getOwner(), handle.getName(), handle.getDesc())) {
                                    if (handle.getTag() == Opcodes.H_INVOKESTATIC
                                            && !handle.isInterface()
                                            && rules.isMapped(handle.getOwner(), handle.getName(), handle.getDesc())) {
                                        indy++;
                                        Handle replacement = new Handle(
                                                Opcodes.H_INVOKESTATIC,
                                                GlRedirectRules.DISPATCH,
                                                handle.getName(),
                                                handle.getDesc(),
                                                false
                                        );
                                        int index = i;
                                        InvokeDynamicInsnNode target = indyInsn;
                                        edits.add(() -> target.bsmArgs[index] = replacement);
                                    } else if (handle.getTag() != Opcodes.H_INVOKESTATIC
                                            || handle.isInterface()
                                            || !rules.isSourceCovered(handle.getOwner(), handle.getName(), handle.getDesc())) {
                                        unmapped++;
                                        recordMissing(missing, GlRedirectRules.key(handle.getOwner(), handle.getName(), handle.getDesc()));
                                    }
                                }
                            } else if (arg instanceof ConstantDynamic) {
                                unsupported++;
                                recordMissing(missing, "[ConstantDynamic]");
                            }
                        }
                    }
                }
            }
        }

        if (unmapped > 0 || unsupported > 0) {
            return new Result(
                    Outcome.INCOMPLETE,
                    direct,
                    ldc,
                    indy,
                    unmapped,
                    unsupported,
                    Collections.unmodifiableList(new ArrayList<>(missing)),
                    capabilities
            );
        }

        if (edits.isEmpty()) {
            return new Result(Outcome.NO_GL, 0, 0, 0, 0, 0, List.of(), 0);
        }

        for (Runnable edit : edits) {
            edit.run();
        }
        return new Result(Outcome.REWRITTEN, direct, ldc, indy, 0, 0, List.of(), capabilities);
    }

    private static void recordMissing(Set<String> missing, String item) {
        if (missing.size() < MISSING_LIMIT) {
            missing.add(item);
        }
    }
}
