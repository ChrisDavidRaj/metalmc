package com.metalmc.integration.opengl.glsl;

import com.metalmc.integration.opengl.glsl.GlslReflection.AttribInfo;
import com.metalmc.integration.opengl.glsl.GlslReflection.BindingKind;
import com.metalmc.integration.opengl.glsl.GlslReflection.ProgramLayout;
import com.metalmc.integration.opengl.glsl.GlslReflection.SamplerKind;
import com.metalmc.integration.opengl.glsl.GlslReflection.TextureBindingInfo;
import com.metalmc.integration.opengl.glsl.GlslReflection.UniformInfo;
import com.metalmc.integration.opengl.glsl.GlslReflection.VaryingInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java translator from OpenGL GLSL (1.10–4.50, vertex/fragment/compute) to
 * Apple Metal Shading Language (MSL 2.4). Zero external dependencies.
 */
public final class GlslToMslTranslator {

    private static final int MAX_TEXTURE_UNITS = 16;
    private static final int MAX_BUFFER_SLOTS = 12; // bound at Metal buffer indices 16..27
    private static final int GL_SEPARATE_ATTRIBS = 0x8C8D;

    private static final Set<String> GLSL_QUALIFIERS = Set.of(
        "const", "in", "out", "inout", "attribute", "varying", "uniform", "buffer", "shared",
        "flat", "smooth", "noperspective", "centroid", "sample", "invariant", "precise",
        "highp", "mediump", "lowp", "precision", "readonly", "writeonly", "coherent", "volatile", "restrict"
    );

    private static final Set<String> MSL_RESERVED_IDENT = Set.of(
        "half", "metal", "device", "constant", "thread", "threadgroup", "kernel",
        "vertex", "fragment", "filter", "address", "stage", "template", "typename",
        "class", "namespace", "using", "operator", "new", "delete", "this", "public",
        "private", "protected", "virtual", "override", "constexpr", "nullptr", "self", "super",
        "output", "input"
    );

    private static final Pattern LAYOUT_LOC_PATTERN = Pattern.compile("\\blocation\\s*=\\s*(\\d+)");
    private static final Pattern LAYOUT_BIND_PATTERN = Pattern.compile("\\bbinding\\s*=\\s*(\\d+)");
    private static final Pattern LAYOUT_LOCAL_X = Pattern.compile("\\blocal_size_x\\s*=\\s*(\\d+)");
    private static final Pattern LAYOUT_LOCAL_Y = Pattern.compile("\\blocal_size_y\\s*=\\s*(\\d+)");
    private static final Pattern LAYOUT_LOCAL_Z = Pattern.compile("\\blocal_size_z\\s*=\\s*(\\d+)");

    private GlslToMslTranslator() {}

    public static ProgramLayout translate(
        String vertexSrc,
        String fragmentSrc,
        String computeSrc,
        Map<String, Integer> attribBindings,
        Map<String, Integer> fragDataBindings,
        List<String> tfVaryings,
        int tfBufferMode
    ) {
        try {
            boolean hasCompute = computeSrc != null && !computeSrc.isBlank();
            boolean hasVertex = vertexSrc != null && !vertexSrc.isBlank();
            boolean hasFragment = fragmentSrc != null && !fragmentSrc.isBlank();

            if (!hasCompute && !hasVertex) {
                return ProgramLayout.error("Program has neither vertex nor compute shader");
            }

            ProgramBuilder b = new ProgramBuilder(
                attribBindings == null ? Collections.emptyMap() : attribBindings,
                fragDataBindings == null ? Collections.emptyMap() : fragDataBindings,
                tfVaryings == null ? Collections.emptyList() : tfVaryings,
                tfBufferMode
            );

            if (hasCompute) {
                GlslPreprocessor.Result cp = GlslPreprocessor.preprocess(computeSrc, Map.of());
                StageUnit cs = parseStage(cp.source(), StageKind.COMPUTE);
                b.registerStage(cs);
                return b.emitCompute(cs);
            } else {
                GlslPreprocessor.Result vp = GlslPreprocessor.preprocess(vertexSrc, Map.of());
                StageUnit vs = parseStage(vp.source(), StageKind.VERTEX);
                b.registerStage(vs);
                StageUnit fs = null;
                if (hasFragment) {
                    GlslPreprocessor.Result fp = GlslPreprocessor.preprocess(fragmentSrc, Map.of());
                    fs = parseStage(fp.source(), StageKind.FRAGMENT);
                    b.registerStage(fs);
                }
                return b.emitGraphics(vs, fs);
            }
        } catch (Throwable t) {
            return ProgramLayout.error("GLSL translation error: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private enum StageKind { VERTEX, FRAGMENT, COMPUTE }

    private record VarDecl(
        String storage,      // "in", "out", "uniform", "const", "buffer", "shared", "local"
        String glslType,
        String name,
        int arraySize,       // 0 if not array, -1 if unsized []
        String initializer,
        int location,        // -1 if unspecified
        int binding,         // -1 if unspecified
        boolean isFlat,
        boolean isNoPerspective,
        boolean isCentroid
    ) {}

    private record StructDecl(String name, List<VarDecl> fields, String blockInstance, boolean isUniformBlock, boolean isBufferBlock, int binding) {}

    private record FuncParam(String qualifier, String glslType, String name, int arraySize) {}

    private record FuncDecl(String returnType, String name, List<FuncParam> params, List<Token> bodyTokens) {}

    private static final class StageUnit {
        final StageKind kind;
        int localSizeX = 1, localSizeY = 1, localSizeZ = 1;
        final List<StructDecl> structs = new ArrayList<>();
        final List<VarDecl> ins = new ArrayList<>();
        final List<VarDecl> outs = new ArrayList<>();
        final List<VarDecl> uniforms = new ArrayList<>();
        final List<VarDecl> consts = new ArrayList<>();
        final List<VarDecl> shareds = new ArrayList<>();
        final List<VarDecl> globals = new ArrayList<>();
        final List<FuncDecl> functions = new ArrayList<>();
        final Set<String> usedBuiltins = new HashSet<>();
        final Map<String, String> blockFieldOwner = new HashMap<>(); // "inst.field" -> "field"
        final Map<String, String> anonUniformBlocks = new HashMap<>();

        StageUnit(StageKind kind) {
            this.kind = kind;
        }
    }

    // -------------------------------------------------------------------------
    // Tokenizer
    // -------------------------------------------------------------------------

    private enum TokKind { IDENT, NUMBER, SYMBOL, EOF }

    private record Token(TokKind kind, String text) {
        boolean is(String s) { return text.equals(s); }
    }

    private static List<Token> tokenize(String src) {
        List<Token> out = new ArrayList<>(Math.max(32, src.length() / 4));
        int n = src.length();
        int i = 0;
        while (i < n) {
            char c = src.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (isIdentStart(c)) {
                int s = i++;
                while (i < n && isIdentPart(src.charAt(i))) i++;
                out.add(new Token(TokKind.IDENT, src.substring(s, i)));
                continue;
            }
            if ((c >= '0' && c <= '9') || (c == '.' && i + 1 < n && src.charAt(i + 1) >= '0' && src.charAt(i + 1) <= '9')) {
                int s = i;
                if (c == '0' && i + 1 < n && (src.charAt(i + 1) == 'x' || src.charAt(i + 1) == 'X')) {
                    i += 2;
                    while (i < n && isHex(src.charAt(i))) i++;
                    while (i < n && (src.charAt(i) == 'u' || src.charAt(i) == 'U')) i++;
                } else {
                    while (i < n && ((src.charAt(i) >= '0' && src.charAt(i) <= '9') || src.charAt(i) == '.')) i++;
                    if (i < n && (src.charAt(i) == 'e' || src.charAt(i) == 'E')) {
                        i++;
                        if (i < n && (src.charAt(i) == '+' || src.charAt(i) == '-')) i++;
                        while (i < n && src.charAt(i) >= '0' && src.charAt(i) <= '9') i++;
                    }
                    while (i < n && (src.charAt(i) == 'f' || src.charAt(i) == 'F' || src.charAt(i) == 'u' || src.charAt(i) == 'U' || src.charAt(i) == 'l' || src.charAt(i) == 'L')) i++;
                }
                out.add(new Token(TokKind.NUMBER, src.substring(s, i)));
                continue;
            }
            // Multi-char operators
            if (i + 2 < n) {
                String tri = src.substring(i, i + 3);
                if (tri.equals("<<=") || tri.equals(">>=")) {
                    out.add(new Token(TokKind.SYMBOL, tri));
                    i += 3;
                    continue;
                }
            }
            if (i + 1 < n) {
                String di = src.substring(i, i + 2);
                if (di.equals("==") || di.equals("!=") || di.equals("<=") || di.equals(">=")
                    || di.equals("&&") || di.equals("||") || di.equals("^^")
                    || di.equals("++") || di.equals("--") || di.equals("+=") || di.equals("-=")
                    || di.equals("*=") || di.equals("/=") || di.equals("%=")
                    || di.equals("&=") || di.equals("|=") || di.equals("^=")
                    || di.equals("<<") || di.equals(">>")) {
                    out.add(new Token(TokKind.SYMBOL, di));
                    i += 2;
                    continue;
                }
            }
            out.add(new Token(TokKind.SYMBOL, String.valueOf(c)));
            i++;
        }
        return out;
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    // -------------------------------------------------------------------------
    // Stage Parser
    // -------------------------------------------------------------------------

    private static StageUnit parseStage(String source, StageKind kind) {
        StageUnit unit = new StageUnit(kind);
        List<Token> toks = tokenize(source);
        for (Token t : toks) {
            if (t.kind == TokKind.IDENT && t.text.startsWith("gl_")) {
                unit.usedBuiltins.add(t.text);
            }
        }

        int n = toks.size();
        int i = 0;
        while (i < n) {
            Token t = toks.get(i);
            if (t.is(";")) {
                i++;
                continue;
            }
            if (t.is("precision")) {
                while (i < n && !toks.get(i).is(";")) i++;
                if (i < n) i++;
                continue;
            }

            // Collect qualifiers and layout(...)
            int layoutLoc = -1;
            int layoutBind = -1;
            String storage = "";
            boolean isFlat = false, isNoPersp = false, isCentroid = false;
            boolean hasLayout = false;

            while (i < n) {
                Token q = toks.get(i);
                if (q.is("layout") && i + 1 < n && toks.get(i + 1).is("(")) {
                    hasLayout = true;
                    int close = findMatching(toks, i + 1, "(", ")");
                    if (close < 0) { i++; break; }
                    String inside = joinRaw(toks, i + 2, close);
                    Matcher ml = LAYOUT_LOC_PATTERN.matcher(inside);
                    if (ml.find()) layoutLoc = parseIntSafe(ml.group(1), -1);
                    Matcher mb = LAYOUT_BIND_PATTERN.matcher(inside);
                    if (mb.find()) layoutBind = parseIntSafe(mb.group(1), -1);
                    Matcher lx = LAYOUT_LOCAL_X.matcher(inside);
                    if (lx.find()) unit.localSizeX = Math.max(1, parseIntSafe(lx.group(1), 1));
                    Matcher ly = LAYOUT_LOCAL_Y.matcher(inside);
                    if (ly.find()) unit.localSizeY = Math.max(1, parseIntSafe(ly.group(1), 1));
                    Matcher lz = LAYOUT_LOCAL_Z.matcher(inside);
                    if (lz.find()) unit.localSizeZ = Math.max(1, parseIntSafe(lz.group(1), 1));
                    i = close + 1;
                    continue;
                }
                if (q.kind == TokKind.IDENT && GLSL_QUALIFIERS.contains(q.text)) {
                    switch (q.text) {
                        case "in", "attribute" -> storage = "in";
                        case "out" -> storage = "out";
                        case "varying" -> storage = (kind == StageKind.VERTEX) ? "out" : "in";
                        case "uniform" -> storage = "uniform";
                        case "buffer" -> storage = "buffer";
                        case "shared" -> storage = "shared";
                        case "const" -> { if (storage.isEmpty()) storage = "const"; }
                        case "flat" -> isFlat = true;
                        case "noperspective" -> isNoPersp = true;
                        case "centroid" -> isCentroid = true;
                        default -> {}
                    }
                    i++;
                    continue;
                }
                break;
            }

            if (i >= n) break;

            // Standalone layout(...); e.g. layout(local_size_x=...) in;
            if (toks.get(i).is(";")) {
                i++;
                continue;
            }

            // struct or interface block (uniform Block { ... } inst; or buffer Block { ... } inst;)
            if (toks.get(i).is("struct")) {
                i++;
                String sName = (i < n && toks.get(i).kind == TokKind.IDENT && !toks.get(i).is("{")) ? toks.get(i++).text : ("_GlStruct_" + unit.structs.size());
                if (i < n && toks.get(i).is("{")) {
                    int close = findMatching(toks, i, "{", "}");
                    if (close < 0) break;
                    List<VarDecl> fields = parseFieldList(toks, i + 1, close);
                    i = close + 1;
                    String inst = "";
                    if (i < n && toks.get(i).kind == TokKind.IDENT) {
                        inst = toks.get(i++).text;
                    }
                    unit.structs.add(new StructDecl(sName, fields, "", false, false, -1));
                    if (!inst.isEmpty()) {
                        unit.globals.add(new VarDecl(storage.isEmpty() ? "local" : storage, sName, inst, 0, "", layoutLoc, layoutBind, isFlat, isNoPersp, isCentroid));
                    }
                    while (i < n && !toks.get(i).is(";")) i++;
                    if (i < n) i++;
                    continue;
                }
            }

            // Check for uniform/buffer/in/out interface block: TypeName { ... } [inst];
            if ((storage.equals("uniform") || storage.equals("buffer") || storage.equals("in") || storage.equals("out"))
                && i + 1 < n && toks.get(i).kind == TokKind.IDENT && toks.get(i + 1).is("{")) {
                String blockName = toks.get(i).text;
                int close = findMatching(toks, i + 1, "{", "}");
                if (close < 0) break;
                List<VarDecl> fields = parseFieldList(toks, i + 2, close);
                i = close + 1;
                String inst = "";
                if (i < n && toks.get(i).kind == TokKind.IDENT) {
                    inst = toks.get(i++).text;
                }
                while (i < n && !toks.get(i).is(";")) i++;
                if (i < n) i++;

                if (storage.equals("uniform")) {
                    unit.structs.add(new StructDecl(blockName, fields, inst, true, false, layoutBind));
                    for (VarDecl f : fields) {
                        unit.uniforms.add(new VarDecl("uniform", f.glslType, f.name, f.arraySize, "", -1, -1, false, false, false));
                        if (!inst.isEmpty()) {
                            unit.blockFieldOwner.put(inst + "." + f.name, f.name);
                        }
                    }
                } else if (storage.equals("buffer")) {
                    unit.structs.add(new StructDecl(blockName, fields, inst, false, true, layoutBind));
                } else if (!blockName.equals("gl_PerVertex")) {
                    if (storage.equals("out")) {
                        for (VarDecl f : fields) {
                            if (!f.name.startsWith("gl_")) {
                                unit.outs.add(new VarDecl("out", f.glslType, f.name, f.arraySize, "", -1, -1, f.isFlat, f.isNoPerspective, f.isCentroid));
                            }
                            if (!inst.isEmpty()) unit.blockFieldOwner.put(inst + "." + f.name, f.name);
                        }
                    } else {
                        for (VarDecl f : fields) {
                            if (!f.name.startsWith("gl_")) {
                                unit.ins.add(new VarDecl("in", f.glslType, f.name, f.arraySize, "", -1, -1, f.isFlat, f.isNoPerspective, f.isCentroid));
                            }
                            if (!inst.isEmpty()) unit.blockFieldOwner.put(inst + "." + f.name, f.name);
                        }
                    }
                }
                continue;
            }

            // Regular declaration or function definition: Type Name ...
            if (toks.get(i).kind != TokKind.IDENT) {
                i++;
                continue;
            }
            String typeName = toks.get(i++).text;
            if (i >= n || toks.get(i).kind != TokKind.IDENT) {
                while (i < n && !toks.get(i).is(";")) i++;
                if (i < n) i++;
                continue;
            }
            String name = toks.get(i++).text;

            // Function definition or prototype
            if (i < n && toks.get(i).is("(")) {
                int closeParen = findMatching(toks, i, "(", ")");
                if (closeParen < 0) break;
                List<FuncParam> params = parseFuncParams(toks, i + 1, closeParen);
                i = closeParen + 1;
                if (i < n && toks.get(i).is("{")) {
                    int closeBrace = findMatching(toks, i, "{", "}");
                    if (closeBrace < 0) break;
                    List<Token> body = new ArrayList<>(toks.subList(i + 1, closeBrace));
                    unit.functions.add(new FuncDecl(typeName, name, params, body));
                    i = closeBrace + 1;
                } else {
                    // Prototype: skip ';'
                    while (i < n && !toks.get(i).is(";")) i++;
                    if (i < n) i++;
                }
                continue;
            }

            // One or more variable declarators separated by ',' ending in ';'
            i--; // back up to first declarator name
            while (i < n && !toks.get(i).is(";")) {
                if (toks.get(i).kind != TokKind.IDENT) {
                    i++;
                    continue;
                }
                String vName = toks.get(i++).text;
                int arrSize = 0;
                if (i < n && toks.get(i).is("[")) {
                    int closeBr = findMatching(toks, i, "[", "]");
                    if (closeBr < 0) break;
                    String sizeExpr = joinRaw(toks, i + 1, closeBr).trim();
                    arrSize = sizeExpr.isEmpty() ? -1 : parseConstArrayLen(sizeExpr, unit.consts);
                    i = closeBr + 1;
                }
                String init = "";
                if (i < n && toks.get(i).is("=")) {
                    i++;
                    int initStart = i;
                    int p = 0, br = 0, bc = 0;
                    while (i < n) {
                        Token tk = toks.get(i);
                        if (tk.is("(")) p++;
                        else if (tk.is(")")) p = Math.max(0, p - 1);
                        else if (tk.is("[")) br++;
                        else if (tk.is("]")) br = Math.max(0, br - 1);
                        else if (tk.is("{")) bc++;
                        else if (tk.is("}")) bc = Math.max(0, bc - 1);
                        else if (p == 0 && br == 0 && bc == 0 && (tk.is(",") || tk.is(";"))) break;
                        i++;
                    }
                    init = joinRaw(toks, initStart, i);
                }

                VarDecl decl = new VarDecl(storage, typeName, vName, arrSize, init, layoutLoc, layoutBind, isFlat, isNoPersp, isCentroid);
                switch (storage) {
                    case "in" -> { if (!vName.startsWith("gl_")) unit.ins.add(decl); }
                    case "out" -> { if (!vName.startsWith("gl_")) unit.outs.add(decl); }
                    case "uniform" -> unit.uniforms.add(decl);
                    case "const" -> unit.consts.add(decl);
                    case "shared" -> unit.shareds.add(decl);
                    default -> unit.globals.add(decl);
                }
                if (layoutLoc >= 0) layoutLoc++;
                if (i < n && toks.get(i).is(",")) i++;
            }
            if (i < n && toks.get(i).is(";")) i++;
        }

        return unit;
    }

    private static List<VarDecl> parseFieldList(List<Token> toks, int start, int end) {
        List<VarDecl> out = new ArrayList<>();
        int i = start;
        while (i < end) {
            boolean isFlat = false, isNoPersp = false, isCentroid = false;
            while (i < end && toks.get(i).kind == TokKind.IDENT && GLSL_QUALIFIERS.contains(toks.get(i).text)) {
                String q = toks.get(i).text;
                if (q.equals("flat")) isFlat = true;
                else if (q.equals("noperspective")) isNoPersp = true;
                else if (q.equals("centroid")) isCentroid = true;
                i++;
            }
            if (i >= end || toks.get(i).is(";")) { i++; continue; }
            if (toks.get(i).kind != TokKind.IDENT) { i++; continue; }
            String type = toks.get(i++).text;
            while (i < end && !toks.get(i).is(";")) {
                if (toks.get(i).kind != TokKind.IDENT) { i++; continue; }
                String name = toks.get(i++).text;
                int arr = 0;
                if (i < end && toks.get(i).is("[")) {
                    int cb = findMatching(toks, i, "[", "]");
                    if (cb < 0 || cb >= end) break;
                    String sx = joinRaw(toks, i + 1, cb).trim();
                    arr = sx.isEmpty() ? -1 : parseIntSafe(sx, -1);
                    i = cb + 1;
                }
                out.add(new VarDecl("", type, name, arr, "", -1, -1, isFlat, isNoPersp, isCentroid));
                if (i < end && toks.get(i).is(",")) i++;
            }
            if (i < end && toks.get(i).is(";")) i++;
        }
        return out;
    }

    private static List<FuncParam> parseFuncParams(List<Token> toks, int start, int end) {
        List<FuncParam> params = new ArrayList<>();
        int i = start;
        while (i < end) {
            while (i < end && toks.get(i).is(",")) i++;
            if (i >= end) break;
            String qual = "";
            while (i < end && toks.get(i).kind == TokKind.IDENT && GLSL_QUALIFIERS.contains(toks.get(i).text)) {
                String q = toks.get(i).text;
                if (q.equals("inout") || q.equals("out") || q.equals("const") || q.equals("in")) qual = q;
                i++;
            }
            if (i >= end || toks.get(i).kind != TokKind.IDENT) break;
            String type = toks.get(i++).text;
            if (type.equals("void") && (i >= end || toks.get(i).is(","))) {
                break;
            }
            String name = (i < end && toks.get(i).kind == TokKind.IDENT) ? toks.get(i++).text : ("_p" + params.size());
            int arr = 0;
            if (i < end && toks.get(i).is("[")) {
                int cb = findMatching(toks, i, "[", "]");
                if (cb >= 0 && cb < end) {
                    String sx = joinRaw(toks, i + 1, cb).trim();
                    arr = sx.isEmpty() ? -1 : parseIntSafe(sx, 0);
                    i = cb + 1;
                }
            }
            params.add(new FuncParam(qual, type, name, arr));
            while (i < end && !toks.get(i).is(",")) i++;
            if (i < end && toks.get(i).is(",")) i++;
        }
        return params;
    }

    private static int parseConstArrayLen(String expr, List<VarDecl> consts) {
        try {
            return Integer.parseInt(expr.replaceAll("[uUlL]", ""));
        } catch (NumberFormatException ignored) {
        }
        for (VarDecl c : consts) {
            if (c.name.equals(expr)) {
                try {
                    return Integer.parseInt(c.initializer.trim().replaceAll("[uUlL]", ""));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 1;
    }

    private static int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int findMatching(List<Token> toks, int openIdx, String open, String close) {
        int depth = 0;
        for (int i = openIdx; i < toks.size(); i++) {
            String t = toks.get(i).text;
            if (t.equals(open)) depth++;
            else if (t.equals(close)) {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static String joinRaw(List<Token> toks, int start, int end) {
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) {
            String t = toks.get(i).text;
            if (i > start) {
                String prev = toks.get(i - 1).text;
                if (needsSpace(prev, t)) sb.append(' ');
            }
            sb.append(t);
        }
        return sb.toString();
    }

    private static boolean needsSpace(String prev, String cur) {
        if (prev.isEmpty() || cur.isEmpty()) return false;
        char pc = prev.charAt(prev.length() - 1);
        char cc = cur.charAt(0);
        if (cc == ',' || cc == ';' || cc == ')' || cc == ']' || cc == '.' || cc == ':') return false;
        if (pc == '(' || pc == '[' || pc == '.' || pc == '!' || pc == '~') return false;
        if (isIdentPart(pc) && isIdentPart(cc)) return true;
        if (pc == ',' || pc == ';' || pc == ')') return true;
        return false;
    }

    // -------------------------------------------------------------------------
    // Program Builder & MSL Emitter
    // -------------------------------------------------------------------------

    private static final class ProgramBuilder {
        final Map<String, Integer> attribBindings;
        final Map<String, Integer> fragDataBindings;
        final List<String> tfVaryingNames;
        final int tfBufferMode;

        final Map<String, StructDecl> structs = new LinkedHashMap<>();
        final Map<String, VarDecl> allUniformDecls = new LinkedHashMap<>();
        final Map<String, VarDecl> samplerDecls = new LinkedHashMap<>();
        final Map<String, VarDecl> tboDecls = new LinkedHashMap<>();
        final Map<String, StructDecl> ssboDecls = new LinkedHashMap<>();
        final Map<String, Integer> uniformBlockBindings = new LinkedHashMap<>();

        final Map<String, UniformInfo> uniformsByName = new LinkedHashMap<>();
        final Map<Integer, UniformInfo> uniformsByLoc = new LinkedHashMap<>();
        final List<TextureBindingInfo> textureBindings = new ArrayList<>();
        final List<TextureBindingInfo> bufferBindings = new ArrayList<>();
        final Map<String, Integer> texSlotByName = new HashMap<>();
        final Map<String, Integer> bufSlotByName = new HashMap<>();
        final Map<String, BindingKind> kindByName = new HashMap<>();
        final Map<String, HelperDeps> stageHelperDeps = new HashMap<>();

        private static final class HelperDeps {
            boolean needsU;
            final Set<String> texDeps = new HashSet<>();
            final Set<String> bufDeps = new HashSet<>();
            boolean needsGlobals;
            boolean needsVertIn;
            boolean needsVertOut;
            boolean needsVid;
            boolean needsIid;
            boolean needsFragIn;
            boolean needsFragOut;
            boolean needsFrontFacing;
            boolean needsCsGid, needsCsLid, needsCsWgid, needsCsLidx, needsCsNwg;
            final Set<String> sharedDeps = new HashSet<>();

            boolean mergeFrom(HelperDeps o) {
                boolean ch = false;
                if (o.needsU && !needsU) { needsU = true; ch = true; }
                if (texDeps.addAll(o.texDeps)) ch = true;
                if (bufDeps.addAll(o.bufDeps)) ch = true;
                if (o.needsGlobals && !needsGlobals) { needsGlobals = true; ch = true; }
                if (o.needsVertIn && !needsVertIn) { needsVertIn = true; ch = true; }
                if (o.needsVertOut && !needsVertOut) { needsVertOut = true; ch = true; }
                if (o.needsVid && !needsVid) { needsVid = true; ch = true; }
                if (o.needsIid && !needsIid) { needsIid = true; ch = true; }
                if (o.needsFragIn && !needsFragIn) { needsFragIn = true; ch = true; }
                if (o.needsFragOut && !needsFragOut) { needsFragOut = true; ch = true; }
                if (o.needsFrontFacing && !needsFrontFacing) { needsFrontFacing = true; ch = true; }
                if (o.needsCsGid && !needsCsGid) { needsCsGid = true; ch = true; }
                if (o.needsCsLid && !needsCsLid) { needsCsLid = true; ch = true; }
                if (o.needsCsWgid && !needsCsWgid) { needsCsWgid = true; ch = true; }
                if (o.needsCsLidx && !needsCsLidx) { needsCsLidx = true; ch = true; }
                if (o.needsCsNwg && !needsCsNwg) { needsCsNwg = true; ch = true; }
                if (sharedDeps.addAll(o.sharedDeps)) ch = true;
                return ch;
            }
        }

        int uniformBufferSize = 0;
        int tboCompsOffset = 0;
        int nextUniformLoc = 0;
        int nextTexSlot = 0;
        int nextBufSlot = 0;

        ProgramBuilder(
            Map<String, Integer> attribBindings,
            Map<String, Integer> fragDataBindings,
            List<String> tfVaryingNames,
            int tfBufferMode
        ) {
            this.attribBindings = attribBindings;
            this.fragDataBindings = fragDataBindings;
            this.tfVaryingNames = tfVaryingNames;
            this.tfBufferMode = tfBufferMode;
        }

        void registerStage(StageUnit stage) {
            for (StructDecl sd : stage.structs) {
                if (sd.isBufferBlock) {
                    ssboDecls.putIfAbsent(sd.name, sd);
                } else if (sd.isUniformBlock) {
                    uniformBlockBindings.putIfAbsent(sd.name, sd.binding);
                } else {
                    structs.putIfAbsent(sd.name, sd);
                }
            }
            for (VarDecl u : stage.uniforms) {
                if (GlslReflection.isBufferSamplerType(u.glslType)) {
                    tboDecls.putIfAbsent(u.name, u);
                } else if (GlslReflection.isSamplerType(u.glslType)) {
                    samplerDecls.putIfAbsent(u.name, u);
                } else {
                    allUniformDecls.putIfAbsent(u.name, u);
                }
            }
        }

        void layoutBindingsAndUniforms() {
            // Samplers -> texture(0..15) + sampler(0..15)
            for (VarDecl s : samplerDecls.values()) {
                int slot = (s.binding >= 0 && s.binding < MAX_TEXTURE_UNITS) ? s.binding : nextTexSlot;
                while (slot < MAX_TEXTURE_UNITS && texSlotByName.containsValue(slot)) slot++;
                if (slot >= MAX_TEXTURE_UNITS) continue;
                if (slot >= nextTexSlot) nextTexSlot = slot + 1;
                BindingKind kind = bindingKindFor(s.glslType);
                SamplerKind skind = samplerKindFor(s.glslType);
                int loc = nextUniformLoc++;
                texSlotByName.put(s.name, slot);
                kindByName.put(s.name, kind);
                textureBindings.add(new TextureBindingInfo(s.name, kind, skind, slot, loc));
                UniformInfo ui = new UniformInfo(s.name, s.glslType, GlslReflection.glTypeForGlsl(s.glslType), -1, 1, 4, 1, 1, 1, true, false, slot, loc);
                uniformsByName.put(s.name, ui);
                uniformsByLoc.put(loc, ui);
            }

            // Texture Buffers -> buffer(16..27)
            for (VarDecl tb : tboDecls.values()) {
                int slot = (tb.binding >= 0 && tb.binding < MAX_BUFFER_SLOTS) ? tb.binding : nextBufSlot;
                while (slot < MAX_BUFFER_SLOTS && bufSlotByName.containsValue(slot)) slot++;
                if (slot >= MAX_BUFFER_SLOTS) continue;
                if (slot >= nextBufSlot) nextBufSlot = slot + 1;
                SamplerKind skind = samplerKindFor(tb.glslType);
                int loc = nextUniformLoc++;
                bufSlotByName.put(tb.name, slot);
                kindByName.put(tb.name, BindingKind.TEX_BUFFER);
                bufferBindings.add(new TextureBindingInfo(tb.name, BindingKind.TEX_BUFFER, skind, slot, loc));
                UniformInfo ui = new UniformInfo(tb.name, tb.glslType, GlslReflection.glTypeForGlsl(tb.glslType), -1, 1, 4, 1, 1, 1, true, true, slot, loc);
                uniformsByName.put(tb.name, ui);
                uniformsByLoc.put(loc, ui);
            }

            // SSBOs -> buffer(16..27)
            for (StructDecl ssbo : ssboDecls.values()) {
                int slot = (ssbo.binding >= 0 && ssbo.binding < MAX_BUFFER_SLOTS) ? ssbo.binding : nextBufSlot;
                while (slot < MAX_BUFFER_SLOTS && bufSlotByName.containsValue(slot)) slot++;
                if (slot >= MAX_BUFFER_SLOTS) continue;
                if (slot >= nextBufSlot) nextBufSlot = slot + 1;
                String key = ssbo.blockInstance.isEmpty() ? ssbo.name : ssbo.blockInstance;
                bufSlotByName.put(key, slot);
                kindByName.put(key, BindingKind.SSBO);
                bufferBindings.add(new TextureBindingInfo(key, BindingKind.SSBO, SamplerKind.FLOAT, slot, -1));
            }

            // Pack regular uniforms into GlUniforms using exact Metal struct alignment
            int off = 0;
            for (VarDecl u : allUniformDecls.values()) {
                int[] sa = GlslReflection.metalSizeAlign(u.glslType);
                int elemSize = sa[0];
                int align = sa[1];
                int arr = u.arraySize > 0 ? u.arraySize : 1;
                off = GlslReflection.alignUp(off, align);
                int loc = nextUniformLoc;
                nextUniformLoc += arr;
                UniformInfo ui = new UniformInfo(
                    u.name,
                    u.glslType,
                    GlslReflection.glTypeForGlsl(u.glslType),
                    off,
                    arr,
                    elemSize,
                    GlslReflection.scalarComponentCount(u.glslType),
                    GlslReflection.matrixRows(u.glslType),
                    GlslReflection.matrixCols(u.glslType),
                    false,
                    false,
                    -1,
                    loc
                );
                uniformsByName.put(u.name, ui);
                uniformsByLoc.put(loc, ui);
                off += elemSize * arr;
            }

            // Append int _gl_tbo_comps[12] so texelFetch on TBOs knows R/RG/RGB/RGBA stride
            off = GlslReflection.alignUp(off, 4);
            tboCompsOffset = off;
            off += 12 * 4;
            uniformBufferSize = GlslReflection.alignUp(Math.max(16, off), 16);
        }

        ProgramLayout emitGraphics(StageUnit vs, StageUnit fs) {
            layoutBindingsAndUniforms();

            // Assign vertex attribute locations
            List<AttribInfo> attrs = new ArrayList<>();
            Map<String, Integer> attrLocMap = new LinkedHashMap<>();
            Set<Integer> usedLocs = new HashSet<>();
            for (VarDecl in : vs.ins) {
                int loc = in.location;
                if (loc < 0) {
                    Integer bound = attribBindings.get(in.name);
                    if (bound != null) loc = bound;
                }
                if (loc >= 0) {
                    usedLocs.add(loc);
                    attrLocMap.put(in.name, loc);
                }
            }
            int nextAttr = 0;
            for (VarDecl in : vs.ins) {
                int loc = attrLocMap.getOrDefault(in.name, -1);
                if (loc < 0) {
                    while (usedLocs.contains(nextAttr)) nextAttr++;
                    loc = nextAttr++;
                    usedLocs.add(loc);
                    attrLocMap.put(in.name, loc);
                }
                attrs.add(new AttribInfo(
                    in.name,
                    in.glslType,
                    GlslReflection.glTypeForGlsl(in.glslType),
                    loc,
                    in.arraySize > 0 ? in.arraySize : 1,
                    GlslReflection.isIntegerType(in.glslType)
                ));
            }

            // Merge varyings across VS outs and FS ins
            Map<String, VaryingInfo> varyings = new LinkedHashMap<>();
            for (VarDecl o : vs.outs) {
                boolean flat = o.isFlat || GlslReflection.isIntegerType(o.glslType);
                varyings.put(o.name, new VaryingInfo(
                    o.name, o.glslType,
                    GlslReflection.scalarComponentCount(o.glslType),
                    GlslReflection.isIntegerType(o.glslType),
                    GlslReflection.isUnsignedType(o.glslType),
                    flat,
                    o.arraySize > 0 ? o.arraySize : 1
                ));
            }
            if (fs != null) {
                for (VarDecl fi : fs.ins) {
                    if (!varyings.containsKey(fi.name)) {
                        boolean flat = fi.isFlat || GlslReflection.isIntegerType(fi.glslType);
                        varyings.put(fi.name, new VaryingInfo(
                            fi.name, fi.glslType,
                            GlslReflection.scalarComponentCount(fi.glslType),
                            GlslReflection.isIntegerType(fi.glslType),
                            GlslReflection.isUnsignedType(fi.glslType),
                            flat,
                            fi.arraySize > 0 ? fi.arraySize : 1
                        ));
                    }
                }
            }

            // Resolve Transform Feedback varyings & stride
            List<VaryingInfo> tfList = new ArrayList<>();
            int tfFloats = 0;
            for (String raw : tfVaryingNames) {
                String name = raw.trim();
                if (name.isEmpty()) continue;
                if (name.equals("gl_Position")) {
                    tfList.add(new VaryingInfo("gl_Position", "vec4", 4, false, false, false, 1));
                    tfFloats += 4;
                    continue;
                }
                if (name.equals("gl_PointSize")) {
                    tfList.add(new VaryingInfo("gl_PointSize", "float", 1, false, false, false, 1));
                    tfFloats += 1;
                    continue;
                }
                VaryingInfo vi = varyings.get(name);
                if (vi != null) {
                    tfList.add(vi);
                    tfFloats += vi.componentCount() * vi.arraySize();
                } else {
                    // Check if user wrote "foo[0]" or struct name
                    int br = name.indexOf('[');
                    String base = br > 0 ? name.substring(0, br) : name;
                    VaryingInfo baseVi = varyings.get(base);
                    if (baseVi != null) {
                        tfList.add(new VaryingInfo(name, baseVi.glslType(), baseVi.componentCount(), baseVi.isInteger(), baseVi.isUnsigned(), baseVi.isFlat(), 1));
                        tfFloats += baseVi.componentCount();
                    }
                }
            }
            int tfBufCount = tfList.isEmpty() ? 0 : (tfBufferMode == GL_SEPARATE_ATTRIBS ? Math.min(ProgramLayout.MAX_TF_BUFFERS, tfList.size()) : 1);
            int[] tfBufferStrides = new int[tfBufCount];
            if (tfBufferMode == GL_SEPARATE_ATTRIBS && tfBufCount > 0) {
                for (int ti = 0; ti < tfBufCount; ti++) {
                    VaryingInfo vi = tfList.get(ti);
                    tfBufferStrides[ti] = vi.componentCount() * vi.arraySize() * 4;
                }
            } else if (tfBufCount == 1) {
                tfBufferStrides[0] = tfFloats * 4;
            }
            int tfStrideBytes = tfBufCount > 0 ? tfBufferStrides[0] : 0;

            // Emit MSL
            StringBuilder msl = new StringBuilder(8192);
            emitPreamble(msl);
            emitUserStructs(msl);
            emitUniformStruct(msl);

            // Vertex input struct (omitted for vertex-pulling shaders with zero attributes)
            if (!attrs.isEmpty()) {
                msl.append("struct GlVertIn {\n");
                for (AttribInfo a : attrs) {
                    msl.append("    ").append(toMslType(a.glslType())).append(' ').append(safeIdent(a.name()))
                        .append(" [[attribute(").append(a.location()).append(")]];\n");
                }
                msl.append("};\n\n");
            }

            // Varyings struct(s), consts, mutable globals struct, and helper functions
            boolean emitPointSize = vs.usedBuiltins.contains("gl_PointSize") || tfList.stream().anyMatch(v -> v.name().equals("gl_PointSize"));
            boolean hasTf = !tfList.isEmpty();
            boolean dualVertOutStructs = (fs != null && hasTf);
            emitConsts(msl, vs, "_vs_");
            if (fs == null) {
                // Metal 2.4 requires a void-returning vertex entry point when rasterizationEnabled = NO.
                // Omit stage-out attributes ([[position]], [[user(locnN)]]) since GlVaryings is local-only here.
                emitVaryingsStruct(msl, "GlVaryings", emitPointSize, varyings, false);
            } else {
                emitVaryingsStruct(msl, "GlVaryings", emitPointSize, varyings, true);
                if (hasTf) {
                    emitVaryingsStruct(msl, "GlVaryingsPlain", emitPointSize, varyings, false);
                }
            }
            emitGlobalsStruct(msl, vs, "_vs_");
            Map<String, String> vsHelperRename = emitHelpers(msl, vs, "_vs_", varyings, attrs, null, dualVertOutStructs);

            if (fs == null) {
                emitVertexMain(msl, vs, attrs, varyings, emitPointSize, tfList, vsHelperRename, "vs_main", "GlVaryings", true);
            } else {
                emitVertexMain(msl, vs, attrs, varyings, emitPointSize, tfList, vsHelperRename, "vs_main", "GlVaryings", false);
                if (hasTf) {
                    emitVertexMain(msl, vs, attrs, varyings, emitPointSize, tfList, vsHelperRename, "vs_main_discard", "GlVaryingsPlain", true);
                }
            }

            // Emit FS (if attached)
            if (fs != null) {
                emitConsts(msl, fs, "_fs_");
                List<VarDecl> fragOuts = buildFragOuts(fs);
                msl.append("struct GlFragOut {\n");
                for (VarDecl fo : fragOuts) {
                    msl.append("    ").append(toMslType(fo.glslType)).append(' ').append(safeIdent(fo.name))
                        .append(" [[color(").append(fo.location).append(")]];\n");
                }
                if (fs.usedBuiltins.contains("gl_FragDepth")) {
                    msl.append("    float _gl_frag_depth [[depth(any)]];\n");
                }
                msl.append("};\n\n");
                emitGlobalsStruct(msl, fs, "_fs_");
                Map<String, String> fsHelperRename = emitHelpers(msl, fs, "_fs_", varyings, attrs, fragOuts, false);
                emitFragmentMain(msl, fs, varyings, fragOuts, fsHelperRename);
            }

            return new ProgramLayout(
                msl.toString(),
                fs != null,
                false,
                uniformBufferSize,
                tboCompsOffset,
                tfStrideBytes,
                tfBufferMode,
                tfBufferStrides,
                1, 1, 1,
                Collections.unmodifiableMap(uniformsByName),
                Collections.unmodifiableMap(uniformsByLoc),
                Collections.unmodifiableList(attrs),
                Collections.unmodifiableMap(attrLocMap),
                Collections.unmodifiableList(textureBindings),
                Collections.unmodifiableList(bufferBindings),
                Collections.unmodifiableList(tfList),
                Collections.unmodifiableMap(uniformBlockBindings),
                ""
            );
        }

        ProgramLayout emitCompute(StageUnit cs) {
            layoutBindingsAndUniforms();
            StringBuilder msl = new StringBuilder(4096);
            emitPreamble(msl);
            emitUserStructs(msl);
            emitUniformStruct(msl);
            emitConsts(msl, cs, "_cs_");
            emitGlobalsStruct(msl, cs, "_cs_");
            Map<String, String> csHelperRename = emitHelpers(msl, cs, "_cs_", Map.of(), List.of(), null, false);

            FuncDecl mainFn = findMain(cs);
            msl.append("kernel void cs_main(\n");
            msl.append("    constant GlUniforms& _gl_u [[buffer(8)]],\n");
            emitTextureAndBufferParams(msl, true);
            msl.append("    uint3 _gl_gid [[thread_position_in_grid]],\n");
            msl.append("    uint3 _gl_lid [[thread_position_in_threadgroup]],\n");
            msl.append("    uint3 _gl_wgid [[threadgroup_position_in_grid]],\n");
            msl.append("    uint _gl_lidx [[thread_index_in_threadgroup]],\n");
            msl.append("    uint3 _gl_nwg [[threadgroups_per_grid]]\n");
            msl.append(") {\n");
            for (VarDecl sh : cs.shareds) {
                msl.append("    threadgroup ").append(toMslType(sh.glslType)).append(' ').append(safeIdent(sh.name));
                if (sh.arraySize > 0) msl.append('[').append(sh.arraySize).append(']');
                msl.append(";\n");
            }
            Map<String, String> csVarMap = buildVarMap(cs, List.of(), Map.of(), null, false);
            emitGlobalsInit(msl, cs, "_cs_", csVarMap, csHelperRename);
            if (mainFn != null) {
                emitBody(msl, mainFn.bodyTokens, cs, csVarMap, Map.of(), csHelperRename, "return;", false);
            }
            msl.append("}\n");

            return new ProgramLayout(
                msl.toString(),
                false,
                true,
                uniformBufferSize,
                tboCompsOffset,
                0,
                0x8C8C,
                new int[0],
                cs.localSizeX, cs.localSizeY, cs.localSizeZ,
                Collections.unmodifiableMap(uniformsByName),
                Collections.unmodifiableMap(uniformsByLoc),
                Collections.emptyList(),
                Collections.emptyMap(),
                Collections.unmodifiableList(textureBindings),
                Collections.unmodifiableList(bufferBindings),
                Collections.emptyList(),
                Collections.unmodifiableMap(uniformBlockBindings),
                ""
            );
        }

        private List<VarDecl> buildFragOuts(StageUnit fs) {
            List<VarDecl> outs = new ArrayList<>();
            int nextLoc = 0;
            Set<Integer> used = new HashSet<>();
            for (VarDecl o : fs.outs) {
                int loc = o.location;
                if (loc < 0) {
                    Integer bound = fragDataBindings.get(o.name);
                    if (bound != null) loc = bound;
                }
                if (loc < 0) {
                    while (used.contains(nextLoc)) nextLoc++;
                    loc = nextLoc++;
                }
                used.add(loc);
                outs.add(new VarDecl("out", o.glslType, o.name, 0, "", loc, -1, false, false, false));
            }
            // Detect all gl_FragData[0..7] indices referenced in fragment shader body/helpers
            Set<Integer> fragDataIndices = new TreeSet<>();
            for (FuncDecl fn : fs.functions) {
                List<Token> toks = fn.bodyTokens;
                for (int ti = 0; ti + 3 < toks.size(); ti++) {
                    if (toks.get(ti).is("gl_FragData") && toks.get(ti + 1).is("[") && toks.get(ti + 3).is("]")) {
                        try {
                            int idx = Integer.parseInt(toks.get(ti + 2).text);
                            if (idx >= 0 && idx < 8) {
                                fragDataIndices.add(idx);
                            }
                        } catch (NumberFormatException ignored) {
                            fragDataIndices.add(0);
                        }
                    }
                }
            }
            if (!fragDataIndices.isEmpty()) {
                for (int idx : fragDataIndices) {
                    if (!used.contains(idx)) {
                        String outName = (idx == 0) ? "_gl_frag_color" : ("_gl_frag_data_" + idx);
                        outs.add(new VarDecl("out", "vec4", outName, 0, "", idx, -1, false, false, false));
                        used.add(idx);
                    }
                }
            } else if (outs.isEmpty() || fs.usedBuiltins.contains("gl_FragColor") || fs.usedBuiltins.contains("gl_FragData")) {
                if (outs.stream().noneMatch(o -> o.location == 0)) {
                    outs.add(0, new VarDecl("out", "vec4", "_gl_frag_color", 0, "", 0, -1, false, false, false));
                }
            }
            outs.sort(Comparator.comparingInt(o -> o.location));
            return outs;
        }

        private void emitPreamble(StringBuilder msl) {
            msl.append("#include <metal_stdlib>\n");
            msl.append("using namespace metal;\n\n");
            msl.append("struct GlTfMeta {\n");
            msl.append("    uint outOffsetFloats[4];\n");
            msl.append("    uint maxVerts[4];\n");
            msl.append("    uint strideFloats[4];\n");
            msl.append("    uint baseVertex;\n");
            msl.append("    uint bufCount;\n");
            msl.append("    uint _pad0;\n");
            msl.append("    uint useOrigVid;\n");
            msl.append("};\n\n");
            msl.append("static inline float gl_mod(float x, float y) { return x - y * floor(x / y); }\n");
            msl.append("static inline float2 gl_mod(float2 x, float2 y) { return x - y * floor(x / y); }\n");
            msl.append("static inline float2 gl_mod(float2 x, float y) { return x - y * floor(x / y); }\n");
            msl.append("static inline float3 gl_mod(float3 x, float3 y) { return x - y * floor(x / y); }\n");
            msl.append("static inline float3 gl_mod(float3 x, float y) { return x - y * floor(x / y); }\n");
            msl.append("static inline float4 gl_mod(float4 x, float4 y) { return x - y * floor(x / y); }\n");
            msl.append("static inline float4 gl_mod(float4 x, float y) { return x - y * floor(x / y); }\n");
            msl.append("static inline float2x2 gl_mat2_diag(float d) { return float2x2(float2(d,0), float2(0,d)); }\n");
            msl.append("static inline float3x3 gl_mat3_diag(float d) { return float3x3(float3(d,0,0), float3(0,d,0), float3(0,0,d)); }\n");
            msl.append("static inline float4x4 gl_mat4_diag(float d) { return float4x4(float4(d,0,0,0), float4(0,d,0,0), float4(0,0,d,0), float4(0,0,0,d)); }\n");
            msl.append("static inline float3x3 gl_mat3_from_mat4(float4x4 m) { return float3x3(m[0].xyz, m[1].xyz, m[2].xyz); }\n");
            msl.append("static inline float4x4 gl_mat4_from_mat3(float3x3 m) { return float4x4(float4(m[0],0), float4(m[1],0), float4(m[2],0), float4(0,0,0,1)); }\n");
            msl.append("static inline float2x2 gl_mat2_c(float d) { return gl_mat2_diag(d); }\n");
            msl.append("static inline float2x2 gl_mat2_c(float2x2 m) { return m; }\n");
            msl.append("static inline float2x2 gl_mat2_c(float3x3 m) { return float2x2(m[0].xy, m[1].xy); }\n");
            msl.append("static inline float2x2 gl_mat2_c(float4x4 m) { return float2x2(m[0].xy, m[1].xy); }\n");
            msl.append("static inline float3x3 gl_mat3_c(float d) { return gl_mat3_diag(d); }\n");
            msl.append("static inline float3x3 gl_mat3_c(float3x3 m) { return m; }\n");
            msl.append("static inline float3x3 gl_mat3_c(float4x4 m) { return gl_mat3_from_mat4(m); }\n");
            msl.append("static inline float4x4 gl_mat4_c(float d) { return gl_mat4_diag(d); }\n");
            msl.append("static inline float4x4 gl_mat4_c(float4x4 m) { return m; }\n");
            msl.append("static inline float4x4 gl_mat4_c(float3x3 m) { return gl_mat4_from_mat3(m); }\n");
            msl.append("static inline int gl_floatBitsToInt(float v) { return as_type<int>(v); }\n");
            msl.append("static inline int2 gl_floatBitsToInt(float2 v) { return as_type<int2>(v); }\n");
            msl.append("static inline int3 gl_floatBitsToInt(float3 v) { return as_type<int3>(v); }\n");
            msl.append("static inline int4 gl_floatBitsToInt(float4 v) { return as_type<int4>(v); }\n");
            msl.append("static inline uint gl_floatBitsToUint(float v) { return as_type<uint>(v); }\n");
            msl.append("static inline uint2 gl_floatBitsToUint(float2 v) { return as_type<uint2>(v); }\n");
            msl.append("static inline uint3 gl_floatBitsToUint(float3 v) { return as_type<uint3>(v); }\n");
            msl.append("static inline uint4 gl_floatBitsToUint(float4 v) { return as_type<uint4>(v); }\n");
            msl.append("static inline float gl_intBitsToFloat(int v) { return as_type<float>(v); }\n");
            msl.append("static inline float2 gl_intBitsToFloat(int2 v) { return as_type<float2>(v); }\n");
            msl.append("static inline float3 gl_intBitsToFloat(int3 v) { return as_type<float3>(v); }\n");
            msl.append("static inline float4 gl_intBitsToFloat(int4 v) { return as_type<float4>(v); }\n");
            msl.append("static inline float gl_uintBitsToFloat(uint v) { return as_type<float>(v); }\n");
            msl.append("static inline float2 gl_uintBitsToFloat(uint2 v) { return as_type<float2>(v); }\n");
            msl.append("static inline float3 gl_uintBitsToFloat(uint3 v) { return as_type<float3>(v); }\n");
            msl.append("static inline float4 gl_uintBitsToFloat(uint4 v) { return as_type<float4>(v); }\n");
            msl.append("static inline float2x2 gl_inverse(float2x2 m) { float d = m[0][0]*m[1][1] - m[1][0]*m[0][1]; float inv = (d != 0.0f) ? (1.0f/d) : 0.0f; return float2x2(float2(m[1][1]*inv, -m[0][1]*inv), float2(-m[1][0]*inv, m[0][0]*inv)); }\n");
            msl.append("static inline float3x3 gl_inverse(float3x3 m) {\n");
            msl.append("    float3 c0 = cross(m[1], m[2]); float3 c1 = cross(m[2], m[0]); float3 c2 = cross(m[0], m[1]);\n");
            msl.append("    float d = dot(m[0], c0); float inv = (d != 0.0f) ? (1.0f/d) : 0.0f;\n");
            msl.append("    return transpose(float3x3(c0 * inv, c1 * inv, c2 * inv));\n");
            msl.append("}\n");
            msl.append("static inline float4x4 gl_inverse(float4x4 m) {\n");
            msl.append("    float c00 = m[2][2]*m[3][3] - m[3][2]*m[2][3]; float c02 = m[1][2]*m[3][3] - m[3][2]*m[1][3]; float c03 = m[1][2]*m[2][3] - m[2][2]*m[1][3];\n");
            msl.append("    float c04 = m[2][1]*m[3][3] - m[3][1]*m[2][3]; float c06 = m[1][1]*m[3][3] - m[3][1]*m[1][3]; float c07 = m[1][1]*m[2][3] - m[2][1]*m[1][3];\n");
            msl.append("    float c08 = m[2][1]*m[3][2] - m[3][1]*m[2][2]; float c10 = m[1][1]*m[3][2] - m[3][1]*m[1][2]; float c11 = m[1][1]*m[2][2] - m[2][1]*m[1][2];\n");
            msl.append("    float c12 = m[2][0]*m[3][3] - m[3][0]*m[2][3]; float c14 = m[1][0]*m[3][3] - m[3][0]*m[1][3]; float c15 = m[1][0]*m[2][3] - m[2][0]*m[1][3];\n");
            msl.append("    float c16 = m[2][0]*m[3][2] - m[3][0]*m[2][2]; float c18 = m[1][0]*m[3][2] - m[3][0]*m[1][2]; float c19 = m[1][0]*m[2][2] - m[2][0]*m[1][2];\n");
            msl.append("    float c20 = m[2][0]*m[3][1] - m[3][0]*m[2][1]; float c22 = m[1][0]*m[3][1] - m[3][0]*m[1][1]; float c23 = m[1][0]*m[2][1] - m[2][0]*m[1][1];\n");
            msl.append("    float4 f0(c00, c00, c02, c03); float4 f1(c04, c04, c06, c07); float4 f2(c08, c08, c10, c11);\n");
            msl.append("    float4 f3(c12, c12, c14, c15); float4 f4(c16, c16, c18, c19); float4 f5(c20, c20, c22, c23);\n");
            msl.append("    float4 v0(m[1][0], m[0][0], m[0][0], m[0][0]); float4 v1(m[1][1], m[0][1], m[0][1], m[0][1]);\n");
            msl.append("    float4 v2(m[1][2], m[0][2], m[0][2], m[0][2]); float4 v3(m[1][3], m[0][3], m[0][3], m[0][3]);\n");
            msl.append("    float4 sA(1,-1,1,-1); float4 sB(-1,1,-1,1);\n");
            msl.append("    float4 i0 = (v1*f0 - v2*f1 + v3*f2)*sA; float4 i1 = (v0*f0 - v2*f3 + v3*f4)*sB;\n");
            msl.append("    float4 i2 = (v0*f1 - v1*f3 + v3*f5)*sA; float4 i3 = (v0*f2 - v1*f4 + v2*f5)*sB;\n");
            msl.append("    float4x4 inv(i0, i1, i2, i3);\n");
            msl.append("    float det = dot(m[0], float4(inv[0][0], inv[1][0], inv[2][0], inv[3][0]));\n");
            msl.append("    return (det != 0.0f) ? (inv * (1.0f / det)) : gl_mat4_diag(1.0f);\n");
            msl.append("}\n");
            msl.append("static inline float4 gl_tbo_fetch_f4(device const float* b, int idx, int packed) {\n");
            msl.append("    int c = packed & 0xFF; if (c <= 0 || c > 4) c = 4;\n");
            msl.append("    int k = (packed >> 8) & 0xFF; int o = max(idx, 0) * c;\n");
            msl.append("    if (k == 0) return float4(b[o], c>1 ? b[o+1] : 0.0f, c>2 ? b[o+2] : 0.0f, c>3 ? b[o+3] : 1.0f);\n");
            msl.append("    if (k == 1) { device const uchar* p = (device const uchar*)b; return float4(p[o]/255.0f, c>1 ? p[o+1]/255.0f : 0.0f, c>2 ? p[o+2]/255.0f : 0.0f, c>3 ? p[o+3]/255.0f : 1.0f); }\n");
            msl.append("    if (k == 2) { device const char* p = (device const char*)b; return float4(max(-1.0f, p[o]/127.0f), c>1 ? max(-1.0f, p[o+1]/127.0f) : 0.0f, c>2 ? max(-1.0f, p[o+2]/127.0f) : 0.0f, c>3 ? max(-1.0f, p[o+3]/127.0f) : 1.0f); }\n");
            msl.append("    if (k == 3) { device const ushort* p = (device const ushort*)b; return float4(p[o]/65535.0f, c>1 ? p[o+1]/65535.0f : 0.0f, c>2 ? p[o+2]/65535.0f : 0.0f, c>3 ? p[o+3]/65535.0f : 1.0f); }\n");
            msl.append("    if (k == 4) { device const short* p = (device const short*)b; return float4(max(-1.0f, p[o]/32767.0f), c>1 ? max(-1.0f, p[o+1]/32767.0f) : 0.0f, c>2 ? max(-1.0f, p[o+2]/32767.0f) : 0.0f, c>3 ? max(-1.0f, p[o+3]/32767.0f) : 1.0f); }\n");
            msl.append("    device const half* p = (device const half*)b;\n");
            msl.append("    return float4(float(p[o]), c>1 ? float(p[o+1]) : 0.0f, c>2 ? float(p[o+2]) : 0.0f, c>3 ? float(p[o+3]) : 1.0f);\n");
            msl.append("}\n");
            msl.append("static inline int4 gl_tbo_fetch_i4(device const int* b, int idx, int packed) {\n");
            msl.append("    int c = packed & 0xFF; if (c <= 0 || c > 4) c = 4;\n");
            msl.append("    int k = (packed >> 8) & 0xFF; int o = max(idx, 0) * c;\n");
            msl.append("    if (k == 7) { device const char* p = (device const char*)b; return int4(p[o], c>1 ? p[o+1] : 0, c>2 ? p[o+2] : 0, c>3 ? p[o+3] : 1); }\n");
            msl.append("    if (k == 9) { device const short* p = (device const short*)b; return int4(p[o], c>1 ? p[o+1] : 0, c>2 ? p[o+2] : 0, c>3 ? p[o+3] : 1); }\n");
            msl.append("    return int4(b[o], c>1 ? b[o+1] : 0, c>2 ? b[o+2] : 0, c>3 ? b[o+3] : 1);\n");
            msl.append("}\n");
            msl.append("static inline uint4 gl_tbo_fetch_u4(device const uint* b, int idx, int packed) {\n");
            msl.append("    int c = packed & 0xFF; if (c <= 0 || c > 4) c = 4;\n");
            msl.append("    int k = (packed >> 8) & 0xFF; int o = max(idx, 0) * c;\n");
            msl.append("    if (k == 6) { device const uchar* p = (device const uchar*)b; return uint4(p[o], c>1 ? p[o+1] : 0u, c>2 ? p[o+2] : 0u, c>3 ? p[o+3] : 1u); }\n");
            msl.append("    if (k == 8) { device const ushort* p = (device const ushort*)b; return uint4(p[o], c>1 ? p[o+1] : 0u, c>2 ? p[o+2] : 0u, c>3 ? p[o+3] : 1u); }\n");
            msl.append("    return uint4(b[o], c>1 ? b[o+1] : 0u, c>2 ? b[o+2] : 0u, c>3 ? b[o+3] : 1u);\n");
            msl.append("}\n");
            // Texture sampling helpers
            msl.append("static inline float4 gl_tex(texture2d<float> t, sampler s, float2 uv) { return t.sample(s, uv); }\n");
            msl.append("static inline float4 gl_tex(texture2d<float> t, sampler s, float2 uv, float b) { return t.sample(s, uv, bias(b)); }\n");
            msl.append("static inline float4 gl_tex(texture2d_array<float> t, sampler s, float3 uv) { return t.sample(s, uv.xy, uint(max(int(round(uv.z)), 0))); }\n");
            msl.append("static inline float4 gl_tex(texture3d<float> t, sampler s, float3 uv) { return t.sample(s, uv); }\n");
            msl.append("static inline float4 gl_tex(texturecube<float> t, sampler s, float3 uv) { return t.sample(s, uv); }\n");
            msl.append("static inline float4 gl_tex_lod(texture2d<float> t, sampler s, float2 uv, float l) { return t.sample(s, uv, level(l)); }\n");
            msl.append("static inline float4 gl_tex_lod(texture2d_array<float> t, sampler s, float3 uv, float l) { return t.sample(s, uv.xy, uint(max(int(round(uv.z)), 0)), level(l)); }\n");
            msl.append("static inline float4 gl_tex_lod(texture3d<float> t, sampler s, float3 uv, float l) { return t.sample(s, uv, level(l)); }\n");
            msl.append("static inline float4 gl_tex_lod(texturecube<float> t, sampler s, float3 uv, float l) { return t.sample(s, uv, level(l)); }\n");
            msl.append("static inline float4 gl_tex_fetch(texture2d<float> t, int2 c, int l) { return t.read(uint2(max(c, int2(0))), uint(max(l, 0))); }\n");
            msl.append("static inline int4 gl_tex_fetch(texture2d<int> t, int2 c, int l) { return t.read(uint2(max(c, int2(0))), uint(max(l, 0))); }\n");
            msl.append("static inline uint4 gl_tex_fetch(texture2d<uint> t, int2 c, int l) { return t.read(uint2(max(c, int2(0))), uint(max(l, 0))); }\n");
            msl.append("static inline float4 gl_tex_fetch(texture2d_array<float> t, int3 c, int l) { return t.read(uint2(max(c.xy, int2(0))), uint(max(c.z, 0)), uint(max(l, 0))); }\n");
            msl.append("static inline int4 gl_tex_fetch(texture2d_array<int> t, int3 c, int l) { return t.read(uint2(max(c.xy, int2(0))), uint(max(c.z, 0)), uint(max(l, 0))); }\n");
            msl.append("static inline uint4 gl_tex_fetch(texture2d_array<uint> t, int3 c, int l) { return t.read(uint2(max(c.xy, int2(0))), uint(max(c.z, 0)), uint(max(l, 0))); }\n");
            msl.append("static inline float4 gl_tex_fetch(texture3d<float> t, int3 c, int l) { return t.read(uint3(max(c, int3(0))), uint(max(l, 0))); }\n");
            msl.append("static inline int4 gl_tex_fetch(texture3d<int> t, int3 c, int l) { return t.read(uint3(max(c, int3(0))), uint(max(l, 0))); }\n");
            msl.append("static inline uint4 gl_tex_fetch(texture3d<uint> t, int3 c, int l) { return t.read(uint3(max(c, int3(0))), uint(max(l, 0))); }\n");
            msl.append("static inline int2 gl_tex_size(texture2d<float> t, int l) { return int2(t.get_width(l), t.get_height(l)); }\n");
            msl.append("static inline int2 gl_tex_size(texture2d<int> t, int l) { return int2(t.get_width(l), t.get_height(l)); }\n");
            msl.append("static inline int2 gl_tex_size(texture2d<uint> t, int l) { return int2(t.get_width(l), t.get_height(l)); }\n");
            msl.append("static inline int3 gl_tex_size(texture2d_array<float> t, int l) { return int3(t.get_width(l), t.get_height(l), t.get_array_size()); }\n");
            msl.append("static inline int3 gl_tex_size(texture2d_array<int> t, int l) { return int3(t.get_width(l), t.get_height(l), t.get_array_size()); }\n");
            msl.append("static inline int3 gl_tex_size(texture2d_array<uint> t, int l) { return int3(t.get_width(l), t.get_height(l), t.get_array_size()); }\n");
            msl.append("static inline int3 gl_tex_size(texture3d<float> t, int l) { return int3(t.get_width(l), t.get_height(l), t.get_depth(l)); }\n");
            msl.append("static inline int3 gl_tex_size(texture3d<int> t, int l) { return int3(t.get_width(l), t.get_height(l), t.get_depth(l)); }\n");
            msl.append("static inline int3 gl_tex_size(texture3d<uint> t, int l) { return int3(t.get_width(l), t.get_height(l), t.get_depth(l)); }\n");
            msl.append("static inline int2 gl_tex_size(texturecube<float> t, int l) { return int2(t.get_width(l), t.get_height(l)); }\n");
            // Transform Feedback write helpers (Metal requires explicit thread address-space qualifier on ref params)
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, float v) { o[p++] = v; }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, float2 v) { o[p++] = v.x; o[p++] = v.y; }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, float3 v) { o[p++] = v.x; o[p++] = v.y; o[p++] = v.z; }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, float4 v) { o[p++] = v.x; o[p++] = v.y; o[p++] = v.z; o[p++] = v.w; }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, int v) { o[p++] = as_type<float>(v); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, int2 v) { o[p++] = as_type<float>(v.x); o[p++] = as_type<float>(v.y); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, int3 v) { o[p++] = as_type<float>(v.x); o[p++] = as_type<float>(v.y); o[p++] = as_type<float>(v.z); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, int4 v) { o[p++] = as_type<float>(v.x); o[p++] = as_type<float>(v.y); o[p++] = as_type<float>(v.z); o[p++] = as_type<float>(v.w); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, uint v) { o[p++] = as_type<float>(v); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, uint2 v) { o[p++] = as_type<float>(v.x); o[p++] = as_type<float>(v.y); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, uint3 v) { o[p++] = as_type<float>(v.x); o[p++] = as_type<float>(v.y); o[p++] = as_type<float>(v.z); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, uint4 v) { o[p++] = as_type<float>(v.x); o[p++] = as_type<float>(v.y); o[p++] = as_type<float>(v.z); o[p++] = as_type<float>(v.w); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, float2x2 m) { gl_tf_w(o, p, m[0]); gl_tf_w(o, p, m[1]); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, float3x3 m) { gl_tf_w(o, p, m[0]); gl_tf_w(o, p, m[1]); gl_tf_w(o, p, m[2]); }\n");
            msl.append("static inline void gl_tf_w(device float* o, thread uint& p, float4x4 m) { gl_tf_w(o, p, m[0]); gl_tf_w(o, p, m[1]); gl_tf_w(o, p, m[2]); gl_tf_w(o, p, m[3]); }\n\n");
        }

        private void emitUserStructs(StringBuilder msl) {
            for (StructDecl sd : structs.values()) {
                msl.append("struct ").append(safeIdent(sd.name)).append(" {\n");
                for (VarDecl f : sd.fields) {
                    msl.append("    ").append(toMslType(f.glslType)).append(' ').append(safeIdent(f.name));
                    if (f.arraySize > 0) msl.append('[').append(f.arraySize).append(']');
                    msl.append(";\n");
                }
                msl.append("};\n\n");
            }
        }

        private void emitUniformStruct(StringBuilder msl) {
            msl.append("struct GlUniforms {\n");
            for (UniformInfo u : uniformsByName.values()) {
                if (u.isSampler() || u.isBufferTexture()) continue;
                String mslType = switch (u.glslType()) {
                    case "bool" -> "int";
                    case "bvec2" -> "int2";
                    case "bvec3" -> "int3";
                    case "bvec4" -> "int4";
                    default -> toMslType(u.glslType());
                };
                msl.append("    ").append(mslType).append(' ').append(safeIdent(u.name()));
                if (u.arraySize() > 1) msl.append('[').append(u.arraySize()).append(']');
                msl.append(";\n");
            }
            msl.append("    int _gl_tbo_comps[12];\n");
            msl.append("};\n\n");
        }

        private String uniformExpr(String fieldName) {
            UniformInfo u = uniformsByName.get(fieldName);
            String raw = "_gl_u." + safeIdent(fieldName);
            if (u != null && u.arraySize() <= 1) {
                return switch (u.glslType()) {
                    case "bool" -> "(" + raw + " != 0)";
                    case "bvec2" -> "bool2(" + raw + ")";
                    case "bvec3" -> "bool3(" + raw + ")";
                    case "bvec4" -> "bool4(" + raw + ")";
                    default -> raw;
                };
            }
            return raw;
        }

        private void emitTextureAndBufferParams(StringBuilder msl, boolean trailingComma) {
            for (TextureBindingInfo tb : textureBindings) {
                msl.append("    ").append(toMslTexType(tb.kind(), tb.samplerKind())).append(" _t_").append(safeIdent(tb.name()))
                    .append(" [[texture(").append(tb.slot()).append(")]],\n");
                msl.append("    sampler _s_").append(safeIdent(tb.name()))
                    .append(" [[sampler(").append(tb.slot()).append(")]],\n");
            }
            for (TextureBindingInfo bb : bufferBindings) {
                String ptrType = switch (bb.samplerKind()) {
                    case INT -> "device const int*";
                    case UINT -> "device const uint*";
                    default -> "device const float*";
                };
                msl.append("    ").append(ptrType).append(" _b_").append(safeIdent(bb.name()))
                    .append(" [[buffer(").append(16 + bb.slot()).append(")]],\n");
            }
            if (!trailingComma && msl.length() >= 2 && msl.substring(msl.length() - 2).equals(",\n")) {
                msl.setLength(msl.length() - 2);
                msl.append('\n');
            }
        }

        private void emitConsts(StringBuilder msl, StageUnit stage, String prefix) {
            for (VarDecl c : stage.consts) {
                String cName = prefix + safeIdent(c.name);
                if (c.arraySize != 0) {
                    msl.append("constant ").append(toMslType(c.glslType)).append(' ').append(cName);
                    if (c.arraySize > 0) msl.append('[').append(c.arraySize).append(']');
                    else msl.append("[]");
                    msl.append(" = ").append(translateArrayInit(c.initializer, stage, prefix)).append(";\n");
                } else {
                    Map<String, String> constMap = new HashMap<>();
                    for (VarDecl prev : stage.consts) {
                        if (prev == c) break;
                        constMap.put(prev.name, prefix + safeIdent(prev.name));
                    }
                    msl.append("constant ").append(toMslType(c.glslType)).append(' ').append(cName)
                        .append(" = ").append(translateExprString(c.initializer, stage, constMap, Map.of(), Map.of())).append(";\n");
                }
            }
            if (!stage.consts.isEmpty()) msl.append('\n');
        }

        private void emitGlobalsStruct(StringBuilder msl, StageUnit stage, String prefix) {
            if (stage.globals.isEmpty()) return;
            msl.append("struct ").append(prefix).append("Globals {\n");
            for (VarDecl g : stage.globals) {
                msl.append("    ").append(toMslType(g.glslType)).append(' ').append(safeIdent(g.name));
                if (g.arraySize > 0) msl.append('[').append(g.arraySize).append(']');
                else if (g.arraySize < 0) msl.append("[1]");
                msl.append(";\n");
            }
            msl.append("};\n\n");
        }

        private void emitGlobalsInit(
            StringBuilder msl,
            StageUnit stage,
            String prefix,
            Map<String, String> varMap,
            Map<String, String> helperRename
        ) {
            if (stage.globals.isEmpty()) return;
            msl.append("    ").append(prefix).append("Globals _gl_g = {};\n");
            for (VarDecl g : stage.globals) {
                if (g.initializer.isEmpty()) continue;
                String lhs = "_gl_g." + safeIdent(g.name);
                if (g.arraySize > 0) {
                    List<List<Token>> elems = extractArrayInitElements(tokenize(g.initializer));
                    for (int idx = 0; idx < elems.size() && idx < g.arraySize; idx++) {
                        msl.append("    ").append(lhs).append('[').append(idx).append("] = ")
                            .append(translateExprTokens(elems.get(idx), stage, varMap, Set.of(), helperRename))
                            .append(";\n");
                    }
                } else {
                    msl.append("    ").append(lhs).append(" = ")
                        .append(translateExprString(g.initializer, stage, varMap, Map.of(), helperRename))
                        .append(";\n");
                }
            }
        }

        private List<List<Token>> extractArrayInitElements(List<Token> toks) {
            if (toks.size() >= 3 && toks.get(0).kind == TokKind.IDENT
                && (isGlslTypeName(toks.get(0).text) || structs.containsKey(toks.get(0).text))
                && toks.get(1).is("[")) {
                int br = findMatching(toks, 1, "[", "]");
                if (br >= 0 && br + 1 < toks.size() && toks.get(br + 1).is("(")) {
                    int cp = findMatching(toks, br + 1, "(", ")");
                    if (cp >= 0) {
                        return splitCallArgs(toks, br + 2, cp);
                    }
                }
            }
            if (toks.size() >= 2 && toks.get(0).is("{")) {
                int cb = findMatching(toks, 0, "{", "}");
                if (cb >= 0) {
                    return splitCallArgs(toks, 1, cb);
                }
            }
            return List.of();
        }

        private Set<String> collectShadowNames(FuncDecl fn) {
            Set<String> shadow = new HashSet<>();
            for (FuncParam p : fn.params) {
                shadow.add(p.name);
            }
            List<Token> body = fn.bodyTokens;
            int n = body.size();
            for (int i = 0; i < n; i++) {
                Token t = body.get(i);
                if (t.kind == TokKind.IDENT
                    && (isGlslTypeName(t.text) || structs.containsKey(t.text))
                    && i + 1 < n && body.get(i + 1).kind == TokKind.IDENT) {
                    shadow.add(body.get(i + 1).text);
                    int scan = i + 2;
                    int dp = 0, db = 0, dc = 0;
                    while (scan < n) {
                        Token st = body.get(scan);
                        if (st.is("(")) dp++;
                        else if (st.is(")")) dp = Math.max(0, dp - 1);
                        else if (st.is("[")) db++;
                        else if (st.is("]")) db = Math.max(0, db - 1);
                        else if (st.is("{")) dc++;
                        else if (st.is("}")) dc = Math.max(0, dc - 1);
                        else if (dp == 0 && db == 0 && dc == 0) {
                            if (st.is(";")) break;
                            if (st.is(",") && scan + 1 < n && body.get(scan + 1).kind == TokKind.IDENT) {
                                shadow.add(body.get(scan + 1).text);
                            }
                        }
                        scan++;
                    }
                }
            }
            return shadow;
        }

        private Map<String, String> emitHelpers(
            StringBuilder msl,
            StageUnit stage,
            String prefix,
            Map<String, VaryingInfo> varyings,
            List<AttribInfo> attrs,
            List<VarDecl> fragOuts,
            boolean dualVertOutStructs
        ) {
            Map<String, String> rename = new HashMap<>();
            for (FuncDecl fn : stage.functions) {
                if (!fn.name.equals("main")) {
                    rename.put(fn.name, prefix + safeIdent(fn.name));
                }
            }
            if (rename.isEmpty()) {
                stageHelperDeps.clear();
                return rename;
            }

            Set<String> globalNames = new HashSet<>();
            for (VarDecl g : stage.globals) globalNames.add(g.name);
            Set<String> attrNames = new HashSet<>();
            for (AttribInfo a : attrs) attrNames.add(a.name());
            Set<String> varyingNames = new HashSet<>(varyings.keySet());
            Set<String> fragOutNames = new HashSet<>();
            if (fragOuts != null) {
                for (VarDecl fo : fragOuts) fragOutNames.add(fo.name);
            }
            Set<String> sharedNames = new HashSet<>();
            for (VarDecl sh : stage.shareds) sharedNames.add(sh.name);
            Set<String> blockInstances = new HashSet<>();
            for (String dotted : stage.blockFieldOwner.keySet()) {
                int dot = dotted.indexOf('.');
                if (dot > 0) blockInstances.add(dotted.substring(0, dot));
            }
            Set<String> texNames = new HashSet<>();
            for (TextureBindingInfo tb : textureBindings) texNames.add(tb.name());
            Set<String> bufNames = new HashSet<>();
            for (TextureBindingInfo bb : bufferBindings) bufNames.add(bb.name());

            stageHelperDeps.clear();
            Map<String, Set<String>> directCalls = new HashMap<>();
            for (FuncDecl fn : stage.functions) {
                if (fn.name.equals("main")) continue;
                HelperDeps d = new HelperDeps();
                Set<String> calls = new HashSet<>();
                Set<String> shadow = collectShadowNames(fn);
                List<Token> body = fn.bodyTokens;
                int bn = body.size();
                for (int ti = 0; ti < bn; ti++) {
                    Token tk = body.get(ti);
                    if (tk.kind != TokKind.IDENT) continue;
                    boolean isMember = (ti > 0 && body.get(ti - 1).is("."));
                    boolean isCall = (ti + 1 < bn && body.get(ti + 1).is("("));
                    if (!isMember && isCall && rename.containsKey(tk.text)) {
                        calls.add(tk.text);
                    }
                    if (isMember || isCall || shadow.contains(tk.text)) continue;

                    String id = tk.text;
                    if (texNames.contains(id)) d.texDeps.add(id);
                    if (bufNames.contains(id)) d.bufDeps.add(id);
                    if (allUniformDecls.containsKey(id) || tboDecls.containsKey(id) || blockInstances.contains(id)) {
                        d.needsU = true;
                    }
                    if (globalNames.contains(id)) d.needsGlobals = true;

                    if (stage.kind == StageKind.VERTEX) {
                        if (attrNames.contains(id)) d.needsVertIn = true;
                        if (varyingNames.contains(id) || id.equals("gl_Position") || id.equals("gl_PointSize")) d.needsVertOut = true;
                        if (id.equals("gl_VertexID")) d.needsVid = true;
                        if (id.equals("gl_InstanceID")) d.needsIid = true;
                    } else if (stage.kind == StageKind.FRAGMENT) {
                        if (varyingNames.contains(id) || id.equals("gl_FragCoord")) d.needsFragIn = true;
                        if (fragOutNames.contains(id) || id.equals("gl_FragColor") || id.equals("gl_FragData") || id.equals("gl_FragDepth")) {
                            d.needsFragOut = true;
                        }
                        if (id.equals("gl_FrontFacing")) d.needsFrontFacing = true;
                    } else {
                        if (id.equals("gl_GlobalInvocationID")) d.needsCsGid = true;
                        if (id.equals("gl_LocalInvocationID")) d.needsCsLid = true;
                        if (id.equals("gl_WorkGroupID")) d.needsCsWgid = true;
                        if (id.equals("gl_LocalInvocationIndex")) d.needsCsLidx = true;
                        if (id.equals("gl_NumWorkGroups")) d.needsCsNwg = true;
                        if (sharedNames.contains(id)) d.sharedDeps.add(id);
                    }
                }
                stageHelperDeps.put(fn.name, d);
                directCalls.put(fn.name, calls);
            }

            boolean changed = true;
            while (changed) {
                changed = false;
                for (Map.Entry<String, Set<String>> e : directCalls.entrySet()) {
                    HelperDeps caller = stageHelperDeps.get(e.getKey());
                    if (caller == null) continue;
                    for (String calleeName : e.getValue()) {
                        HelperDeps callee = stageHelperDeps.get(calleeName);
                        if (callee != null && caller.mergeFrom(callee)) {
                            changed = true;
                        }
                    }
                }
            }

            // Build signatures once so forward declarations, definitions, and rewriteCall stay 1:1
            Map<String, String> signatures = new LinkedHashMap<>();
            for (FuncDecl fn : stage.functions) {
                if (fn.name.equals("main")) continue;
                String mslName = rename.get(fn.name);
                HelperDeps d = stageHelperDeps.getOrDefault(fn.name, new HelperDeps());
                StringBuilder sig = new StringBuilder();
                if (stage.kind == StageKind.VERTEX && dualVertOutStructs && d.needsVertOut) {
                    sig.append("template <typename _GlVOut>\n");
                }
                sig.append("static ").append(toMslType(fn.returnType)).append(' ').append(mslName).append('(');
                List<String> ps = new ArrayList<>();
                for (FuncParam p : fn.params) {
                    String pt = toMslType(p.glslType);
                    String pn = safeIdent(p.name);
                    boolean isOut = p.qualifier.equals("out") || p.qualifier.equals("inout");
                    if (p.arraySize > 0) {
                        ps.add((isOut ? "thread " : "thread const ") + pt + " (&" + pn + ")[" + p.arraySize + "]");
                    } else if (isOut) {
                        ps.add("thread " + pt + "& " + pn);
                    } else {
                        ps.add(pt + " " + pn);
                    }
                }
                ps.addAll(buildHelperExtraParams(stage, d, prefix, attrs, dualVertOutStructs));
                sig.append(String.join(", ", ps)).append(')');
                signatures.put(fn.name, sig.toString());
            }

            // Emit forward declarations so helpers calling helpers defined later compile cleanly
            for (String sig : signatures.values()) {
                msl.append(sig).append(";\n");
            }
            if (!signatures.isEmpty()) msl.append('\n');

            Map<String, String> globalMap = buildVarMap(stage, attrs, varyings, fragOuts, stage.kind == StageKind.VERTEX);
            for (FuncDecl fn : stage.functions) {
                if (fn.name.equals("main")) continue;
                msl.append(signatures.get(fn.name)).append(" {\n");
                Map<String, String> localMap = new HashMap<>(globalMap);
                for (FuncParam p : fn.params) {
                    localMap.remove(p.name); // parameter shadows global
                }
                emitBody(msl, fn.bodyTokens, stage, localMap, Map.of(), rename, null, true);
                msl.append("}\n\n");
            }
            return rename;
        }

        private List<String> buildHelperExtraParams(
            StageUnit stage,
            HelperDeps d,
            String prefix,
            List<AttribInfo> attrs,
            boolean dualVertOutStructs
        ) {
            List<String> ps = new ArrayList<>();
            if (d.needsU) {
                ps.add("constant GlUniforms& _gl_u");
            }
            for (TextureBindingInfo tb : textureBindings) {
                if (d.texDeps.contains(tb.name())) {
                    String sn = safeIdent(tb.name());
                    ps.add(toMslTexType(tb.kind(), tb.samplerKind()) + " _t_" + sn);
                    ps.add("sampler _s_" + sn);
                }
            }
            for (TextureBindingInfo bb : bufferBindings) {
                if (d.bufDeps.contains(bb.name())) {
                    String ptrType = switch (bb.samplerKind()) {
                        case INT -> "device const int*";
                        case UINT -> "device const uint*";
                        default -> "device const float*";
                    };
                    ps.add(ptrType + " _b_" + safeIdent(bb.name()));
                }
            }
            if (d.needsGlobals && !stage.globals.isEmpty()) {
                ps.add("thread " + prefix + "Globals& _gl_g");
            }
            if (stage.kind == StageKind.VERTEX) {
                if (d.needsVertIn && !attrs.isEmpty()) ps.add("thread const GlVertIn& _gl_in");
                if (d.needsVertOut) ps.add((dualVertOutStructs ? "thread _GlVOut& _gl_out" : "thread GlVaryings& _gl_out"));
                if (d.needsVid) ps.add("uint _gl_logical_vid");
                if (d.needsIid) ps.add("uint _gl_iid");
            } else if (stage.kind == StageKind.FRAGMENT) {
                if (d.needsFragIn) ps.add("thread const GlVaryings& _gl_in");
                if (d.needsFragOut) ps.add("thread GlFragOut& _gl_fout");
                if (d.needsFrontFacing) ps.add("bool _gl_front_facing");
            } else {
                if (d.needsCsGid) ps.add("uint3 _gl_gid");
                if (d.needsCsLid) ps.add("uint3 _gl_lid");
                if (d.needsCsWgid) ps.add("uint3 _gl_wgid");
                if (d.needsCsLidx) ps.add("uint _gl_lidx");
                if (d.needsCsNwg) ps.add("uint3 _gl_nwg");
                for (VarDecl sh : stage.shareds) {
                    if (d.sharedDeps.contains(sh.name)) {
                        String st = toMslType(sh.glslType);
                        String sn = safeIdent(sh.name);
                        ps.add(sh.arraySize != 0 ? ("threadgroup " + st + "* " + sn) : ("threadgroup " + st + "& " + sn));
                    }
                }
            }
            return ps;
        }

        private List<String> buildHelperExtraArgs(StageUnit stage, String fnName) {
            HelperDeps d = stageHelperDeps.get(fnName);
            if (d == null) return List.of();
            List<String> extra = new ArrayList<>();
            if (d.needsU) {
                extra.add("_gl_u");
            }
            for (TextureBindingInfo tb : textureBindings) {
                if (d.texDeps.contains(tb.name())) {
                    String sn = safeIdent(tb.name());
                    extra.add("_t_" + sn);
                    extra.add("_s_" + sn);
                }
            }
            for (TextureBindingInfo bb : bufferBindings) {
                if (d.bufDeps.contains(bb.name())) {
                    extra.add("_b_" + safeIdent(bb.name()));
                }
            }
            if (d.needsGlobals && !stage.globals.isEmpty()) {
                extra.add("_gl_g");
            }
            if (stage.kind == StageKind.VERTEX) {
                if (d.needsVertIn) {
                    // Only added in buildHelperExtraParams when !attrs.isEmpty(); checking varMap or attrs at call site
                    extra.add("_gl_in");
                }
                if (d.needsVertOut) extra.add("_gl_out");
                if (d.needsVid) extra.add("_gl_logical_vid");
                if (d.needsIid) extra.add("_gl_iid");
            } else if (stage.kind == StageKind.FRAGMENT) {
                if (d.needsFragIn) extra.add("_gl_in");
                if (d.needsFragOut) extra.add("_gl_fout");
                if (d.needsFrontFacing) extra.add("_gl_front_facing");
            } else {
                if (d.needsCsGid) extra.add("_gl_gid");
                if (d.needsCsLid) extra.add("_gl_lid");
                if (d.needsCsWgid) extra.add("_gl_wgid");
                if (d.needsCsLidx) extra.add("_gl_lidx");
                if (d.needsCsNwg) extra.add("_gl_nwg");
                for (VarDecl sh : stage.shareds) {
                    if (d.sharedDeps.contains(sh.name)) {
                        extra.add(safeIdent(sh.name));
                    }
                }
            }
            return extra;
        }

        private void emitVaryingsStruct(
            StringBuilder msl,
            String structName,
            boolean emitPointSize,
            Map<String, VaryingInfo> varyings,
            boolean withAttributes
        ) {
            msl.append("struct ").append(structName).append(" {\n");
            msl.append("    float4 _gl_pos").append(withAttributes ? " [[position]]" : "").append(";\n");
            if (emitPointSize) {
                msl.append("    float _gl_point_size").append(withAttributes ? " [[point_size]]" : "").append(";\n");
            }
            int vloc = 0;
            for (VaryingInfo v : varyings.values()) {
                if (v.arraySize() > 1) {
                    for (int k = 0; k < v.arraySize(); k++) {
                        String attr = withAttributes
                            ? (v.isFlat() ? " [[user(locn" + vloc + "), flat]]" : " [[user(locn" + vloc + ")]]")
                            : "";
                        msl.append("    ").append(toMslType(v.glslType())).append(' ').append(safeIdent(v.name())).append("_").append(k)
                            .append(attr).append(";\n");
                        vloc++;
                    }
                } else {
                    String attr = withAttributes
                        ? (v.isFlat() ? " [[user(locn" + vloc + "), flat]]" : " [[user(locn" + vloc + ")]]")
                        : "";
                    msl.append("    ").append(toMslType(v.glslType())).append(' ').append(safeIdent(v.name())).append(attr).append(";\n");
                    vloc++;
                }
            }
            msl.append("};\n\n");
        }

        private void emitVertexMain(
            StringBuilder msl,
            StageUnit vs,
            List<AttribInfo> attrs,
            Map<String, VaryingInfo> varyings,
            boolean emitPointSize,
            List<VaryingInfo> tfList,
            Map<String, String> helperRename,
            String entryName,
            String outStructName,
            boolean voidReturn
        ) {
            boolean hasTf = !tfList.isEmpty();
            boolean separateTf = hasTf && (tfBufferMode == GL_SEPARATE_ATTRIBS);
            int tfBufCount = !hasTf ? 0 : (separateTf ? Math.min(ProgramLayout.MAX_TF_BUFFERS, tfList.size()) : 1);
            int[] tfSlots = {28, 12, 13, 14};
            msl.append("vertex ").append(voidReturn ? "void " : outStructName + " ").append(entryName).append("(\n");
            if (!attrs.isEmpty()) {
                msl.append("    GlVertIn _gl_in [[stage_in]],\n");
            }
            msl.append("    constant GlUniforms& _gl_u [[buffer(8)]],\n");
            emitTextureAndBufferParams(msl, true);
            if (hasTf) {
                for (int bi = 0; bi < tfBufCount; bi++) {
                    msl.append("    device float* _gl_tf_out_").append(bi)
                        .append(" [[buffer(").append(tfSlots[bi]).append(")]],\n");
                }
                msl.append("    constant GlTfMeta& _gl_tf_meta [[buffer(29)]],\n");
                msl.append("    device const uint* _gl_tf_orig_vids [[buffer(15)]],\n");
            }
            msl.append("    uint _gl_vid [[vertex_id]],\n");
            msl.append("    uint _gl_iid [[instance_id]]\n");
            msl.append(") {\n");
            if (hasTf) {
                msl.append("    uint _gl_logical_vid = (_gl_tf_meta.useOrigVid != 0u) ? _gl_tf_orig_vids[_gl_vid] : _gl_vid;\n");
            } else {
                msl.append("    uint _gl_logical_vid = _gl_vid;\n");
            }
            msl.append("    ").append(outStructName).append(" _gl_out = {};\n");
            msl.append("    _gl_out._gl_pos = float4(0.0f, 0.0f, 0.0f, 1.0f);\n");
            if (emitPointSize) {
                msl.append("    _gl_out._gl_point_size = 1.0f;\n");
            }

            Map<String, String> varMap = buildVarMap(vs, attrs, varyings, null, true);
            emitGlobalsInit(msl, vs, "_vs_", varMap, helperRename);

            String tfEmit = "";
            if (hasTf) {
                StringBuilder tfb = new StringBuilder();
                tfb.append("    {\n");
                tfb.append("        uint _gl_tf_idx = (_gl_vid >= _gl_tf_meta.baseVertex) ? (_gl_vid - _gl_tf_meta.baseVertex) : 0u;\n");
                if (separateTf) {
                    for (int viIdx = 0; viIdx < tfBufCount; viIdx++) {
                        VaryingInfo vi = tfList.get(viIdx);
                        String srcExpr;
                        if (vi.name().equals("gl_Position")) srcExpr = "_gl_out._gl_pos";
                        else if (vi.name().equals("gl_PointSize")) srcExpr = "_gl_out._gl_point_size";
                        else srcExpr = "_gl_out." + safeIdent(vi.name());
                        tfb.append("        if (_gl_tf_idx < _gl_tf_meta.maxVerts[").append(viIdx).append("]) {\n");
                        tfb.append("            uint _gl_tf_p").append(viIdx)
                            .append(" = _gl_tf_meta.outOffsetFloats[").append(viIdx)
                            .append("] + _gl_tf_idx * _gl_tf_meta.strideFloats[").append(viIdx).append("];\n");
                        tfb.append("            gl_tf_w(_gl_tf_out_").append(viIdx)
                            .append(", _gl_tf_p").append(viIdx).append(", ").append(srcExpr).append(");\n");
                        tfb.append("        }\n");
                    }
                } else {
                    tfb.append("        if (_gl_tf_idx < _gl_tf_meta.maxVerts[0]) {\n");
                    tfb.append("            uint _gl_tf_p = _gl_tf_meta.outOffsetFloats[0] + _gl_tf_idx * _gl_tf_meta.strideFloats[0];\n");
                    for (VaryingInfo vi : tfList) {
                        String srcExpr;
                        if (vi.name().equals("gl_Position")) srcExpr = "_gl_out._gl_pos";
                        else if (vi.name().equals("gl_PointSize")) srcExpr = "_gl_out._gl_point_size";
                        else srcExpr = "_gl_out." + safeIdent(vi.name());
                        tfb.append("            gl_tf_w(_gl_tf_out_0, _gl_tf_p, ").append(srcExpr).append(");\n");
                    }
                    tfb.append("        }\n");
                }
                tfb.append("    }\n");
                tfEmit = tfb.toString();
            }

            // Capture TF in OpenGL clip space (z in [-w, w]), then remap gl_Position.z to Metal NDC [0, w] when rasterizing
            String ndcRemap = "    _gl_out._gl_pos.z = _gl_out._gl_pos.z * 0.5f + _gl_out._gl_pos.w * 0.5f;\n";
            String retStmt = voidReturn
                ? (tfEmit + "    return;\n")
                : (tfEmit + ndcRemap + "    return _gl_out;\n");
            FuncDecl mainFn = findMain(vs);
            if (mainFn != null) {
                emitBody(msl, mainFn.bodyTokens, vs, varMap, Map.of(), helperRename, retStmt, false);
            }
            if (!tfEmit.isEmpty()) {
                msl.append(tfEmit);
            }
            if (!voidReturn) {
                msl.append(ndcRemap);
                msl.append("    return _gl_out;\n");
            }
            msl.append("}\n\n");
        }

        private void emitFragmentMain(
            StringBuilder msl,
            StageUnit fs,
            Map<String, VaryingInfo> varyings,
            List<VarDecl> fragOuts,
            Map<String, String> helperRename
        ) {
            msl.append("fragment GlFragOut fs_main(\n");
            msl.append("    GlVaryings _gl_in [[stage_in]],\n");
            msl.append("    constant GlUniforms& _gl_u [[buffer(8)]],\n");
            emitTextureAndBufferParams(msl, true);
            msl.append("    bool _gl_front_facing [[front_facing]]\n");
            msl.append(") {\n");
            msl.append("    GlFragOut _gl_fout = {};\n");

            Map<String, String> varMap = buildVarMap(fs, List.of(), varyings, fragOuts, false);
            emitGlobalsInit(msl, fs, "_fs_", varMap, helperRename);

            FuncDecl mainFn = findMain(fs);
            if (mainFn != null) {
                emitBody(msl, mainFn.bodyTokens, fs, varMap, Map.of(), helperRename, "return _gl_fout;", false);
            }
            msl.append("    return _gl_fout;\n");
            msl.append("}\n\n");
        }

        private Map<String, String> buildVarMap(
            StageUnit stage,
            List<AttribInfo> attrs,
            Map<String, VaryingInfo> varyings,
            List<VarDecl> fragOuts,
            boolean isVertex
        ) {
            Map<String, String> m = new HashMap<>();
            String cPrefix = switch (stage.kind) {
                case VERTEX -> "_vs_";
                case FRAGMENT -> "_fs_";
                case COMPUTE -> "_cs_";
            };
            for (VarDecl c : stage.consts) {
                m.put(c.name, cPrefix + safeIdent(c.name));
            }
            for (VarDecl g : stage.globals) {
                m.put(g.name, "_gl_g." + safeIdent(g.name));
            }
            for (UniformInfo u : uniformsByName.values()) {
                if (!u.isSampler() && !u.isBufferTexture()) {
                    m.put(u.name(), uniformExpr(u.name()));
                }
            }
            if (isVertex) {
                for (AttribInfo a : attrs) m.put(a.name(), "_gl_in." + safeIdent(a.name()));
                for (VaryingInfo v : varyings.values()) m.put(v.name(), "_gl_out." + safeIdent(v.name()));
                m.put("gl_Position", "_gl_out._gl_pos");
                m.put("gl_PointSize", "_gl_out._gl_point_size");
                m.put("gl_VertexID", "int(_gl_logical_vid)");
                m.put("gl_InstanceID", "int(_gl_iid)");
            } else if (stage.kind == StageKind.FRAGMENT) {
                for (VaryingInfo v : varyings.values()) m.put(v.name(), "_gl_in." + safeIdent(v.name()));
                if (fragOuts != null && !fragOuts.isEmpty()) {
                    for (VarDecl fo : fragOuts) {
                        m.put(fo.name, "_gl_fout." + safeIdent(fo.name));
                        m.put("_gl_frag_data_loc_" + fo.location, "_gl_fout." + safeIdent(fo.name));
                    }
                    VarDecl loc0 = fragOuts.stream().filter(o -> o.location == 0).findFirst().orElse(fragOuts.get(0));
                    m.put("gl_FragColor", "_gl_fout." + safeIdent(loc0.name));
                }
                m.put("gl_FragCoord", "_gl_in._gl_pos");
                m.put("gl_FrontFacing", "_gl_front_facing");
                m.put("gl_FragDepth", "_gl_fout._gl_frag_depth");
            } else {
                m.put("gl_GlobalInvocationID", "_gl_gid");
                m.put("gl_LocalInvocationID", "_gl_lid");
                m.put("gl_WorkGroupID", "_gl_wgid");
                m.put("gl_LocalInvocationIndex", "_gl_lidx");
                m.put("gl_NumWorkGroups", "_gl_nwg");
            }
            return m;
        }

        private void emitBody(
            StringBuilder out,
            List<Token> body,
            StageUnit stage,
            Map<String, String> varMap,
            Map<String, String> localTypes,
            Map<String, String> helperRename,
            String returnReplacement,
            boolean isHelper
        ) {
            // Translate token stream statement by statement preserving structure & rewriting builtins/calls
            Set<String> locals = new HashSet<>(localTypes.keySet());
            int i = 0;
            int n = body.size();
            int indent = 1;
            boolean atLineStart = true;

            while (i < n) {
                Token t = body.get(i);

                if (atLineStart && !t.is("}")) {
                    for (int k = 0; k < indent; k++) out.append("    ");
                    atLineStart = false;
                }

                // Handle closing brace
                if (t.is("}")) {
                    indent = Math.max(1, indent - 1);
                    if (atLineStart) {
                        for (int k = 0; k < indent; k++) out.append("    ");
                    }
                    out.append("}\n");
                    atLineStart = true;
                    i++;
                    continue;
                }

                // Handle opening brace
                if (t.is("{")) {
                    out.append("{\n");
                    indent++;
                    atLineStart = true;
                    i++;
                    continue;
                }

                // Handle semicolon
                if (t.is(";")) {
                    out.append(";\n");
                    atLineStart = true;
                    i++;
                    continue;
                }

                // Handle GLSL discard
                if (t.is("discard")) {
                    appendWithSpace(out, "discard_fragment()");
                    i++;
                    continue;
                }

                // Handle return; inside main()
                if (t.is("return") && returnReplacement != null && i + 1 < n && body.get(i + 1).is(";")) {
                    out.append("{\n");
                    for (int k = 0; k < indent + 1; k++) out.append("    ");
                    out.append(returnReplacement.trim()).append('\n');
                    for (int k = 0; k < indent; k++) out.append("    ");
                    out.append("}\n");
                    atLineStart = true;
                    i += 2;
                    continue;
                }

                // Handle precision qualifiers inside body
                if (t.kind == TokKind.IDENT && (t.text.equals("highp") || t.text.equals("mediump") || t.text.equals("lowp"))) {
                    i++;
                    continue;
                }

                // Handle barrier() / memoryBarrier()
                if (t.is("barrier") && i + 2 < n && body.get(i + 1).is("(") && body.get(i + 2).is(")")) {
                    appendWithSpace(out, "threadgroup_barrier(mem_flags::mem_threadgroup)");
                    i += 3;
                    continue;
                }
                if (t.is("memoryBarrier") && i + 2 < n && body.get(i + 1).is("(") && body.get(i + 2).is(")")) {
                    appendWithSpace(out, "threadgroup_barrier(mem_flags::mem_device)");
                    i += 3;
                    continue;
                }

                // Handle gl_FragData[0..7] for MRT
                if (t.is("gl_FragData") && i + 3 < n && body.get(i + 1).is("[") && body.get(i + 3).is("]")) {
                    int mrtIdx = 0;
                    try {
                        mrtIdx = Integer.parseInt(body.get(i + 2).text);
                    } catch (NumberFormatException ignored) {
                        mrtIdx = 0;
                    }
                    String mapped = varMap.get("_gl_frag_data_loc_" + mrtIdx);
                    if (mapped == null) {
                        mapped = varMap.getOrDefault("gl_FragColor", "_gl_fout._gl_frag_color");
                    }
                    appendWithSpace(out, mapped);
                    i += 4;
                    continue;
                }

                // Handle uniform block instance field access: inst.field -> _gl_u.field
                if (t.kind == TokKind.IDENT && i + 2 < n && body.get(i + 1).is(".") && body.get(i + 2).kind == TokKind.IDENT) {
                    String dotted = t.text + "." + body.get(i + 2).text;
                    String ownerField = stage.blockFieldOwner.get(dotted);
                    if (ownerField != null) {
                        appendWithSpace(out, uniformExpr(ownerField));
                        i += 3;
                        continue;
                    }
                }

                // Handle matN(scalar) or mat3(mat4) or built-in function calls
                if (t.kind == TokKind.IDENT && i + 1 < n && body.get(i + 1).is("(")) {
                    int close = findMatching(body, i + 1, "(", ")");
                    if (close >= 0) {
                        List<List<Token>> args = splitCallArgs(body, i + 2, close);
                        String rewritten = rewriteCall(t.text, args, stage, varMap, locals, helperRename);
                        if (rewritten != null) {
                            appendWithSpace(out, rewritten);
                            i = close + 1;
                            continue;
                        }
                    }
                }

                // Handle GLSL array constructors like float[](1.0, 2.0) or vec3[2](...)
                if (t.kind == TokKind.IDENT && isGlslTypeName(t.text) && i + 1 < n && body.get(i + 1).is("[")) {
                    int closeBr = findMatching(body, i + 1, "[", "]");
                    if (closeBr >= 0 && closeBr + 1 < n && body.get(closeBr + 1).is("(")) {
                        int closeP = findMatching(body, closeBr + 1, "(", ")");
                        if (closeP >= 0) {
                            String inside = translateExprTokens(body.subList(closeBr + 2, closeP), stage, varMap, locals, helperRename);
                            appendWithSpace(out, "{" + inside + "}");
                            i = closeP + 1;
                            continue;
                        }
                    }
                }

                // Detect local variable declaration to avoid renaming locals that shadow globals
                if (t.kind == TokKind.IDENT && (isGlslTypeName(t.text) || structs.containsKey(t.text)) && i + 1 < n && body.get(i + 1).kind == TokKind.IDENT) {
                    locals.add(body.get(i + 1).text);
                    // Also record comma-separated declarators on the same statement (e.g. vec3 a, b, c;)
                    int scan = i + 2;
                    int dp = 0, db = 0, dc = 0;
                    while (scan < n) {
                        Token st = body.get(scan);
                        if (st.is("(")) dp++;
                        else if (st.is(")")) dp = Math.max(0, dp - 1);
                        else if (st.is("[")) db++;
                        else if (st.is("]")) db = Math.max(0, db - 1);
                        else if (st.is("{")) dc++;
                        else if (st.is("}")) dc = Math.max(0, dc - 1);
                        else if (dp == 0 && db == 0 && dc == 0) {
                            if (st.is(";")) break;
                            if (st.is(",") && scan + 1 < n && body.get(scan + 1).kind == TokKind.IDENT) {
                                locals.add(body.get(scan + 1).text);
                            }
                        }
                        scan++;
                    }
                    appendWithSpace(out, toMslType(t.text));
                    out.append(' ');
                    i++;
                    continue;
                }

                // Regular type name
                if (t.kind == TokKind.IDENT && isGlslTypeName(t.text)) {
                    appendWithSpace(out, toMslType(t.text));
                    i++;
                    continue;
                }

                // Identifier rewrite (uniform/varying/attrib/builtin/local)
                if (t.kind == TokKind.IDENT) {
                    // Check for field access after '.' — do NOT rename struct member names via varMap!
                    boolean isMemberAccess = (i > 0 && body.get(i - 1).is("."));
                    if (!isMemberAccess && !locals.contains(t.text)) {
                        String mapped = varMap.get(t.text);
                        if (mapped != null) {
                            appendWithSpace(out, mapped);
                            i++;
                            continue;
                        }
                    }
                    appendWithSpace(out, safeIdent(t.text));
                    i++;
                    continue;
                }

                // Number or symbol
                appendWithSpace(out, t.text);
                i++;
            }
        }

        private String rewriteCall(
            String name,
            List<List<Token>> args,
            StageUnit stage,
            Map<String, String> varMap,
            Set<String> locals,
            Map<String, String> helperRename
        ) {
            // Matrix diagonal / conversion constructors
            if ((name.equals("mat4") || name.equals("mat4x4")) && args.size() == 1) {
                String a0 = translateExprTokens(args.get(0), stage, varMap, locals, helperRename);
                return "gl_mat4_c(" + a0 + ")";
            }
            if ((name.equals("mat3") || name.equals("mat3x3")) && args.size() == 1) {
                String a0 = translateExprTokens(args.get(0), stage, varMap, locals, helperRename);
                return "gl_mat3_c(" + a0 + ")";
            }
            if ((name.equals("mat2") || name.equals("mat2x2")) && args.size() == 1) {
                String a0 = translateExprTokens(args.get(0), stage, varMap, locals, helperRename);
                return "gl_mat2_c(" + a0 + ")";
            }

            // Texture lookups
            if (name.equals("texture") || name.equals("texture2D") || name.equals("texture3D") || name.equals("textureCube")) {
                if (args.size() >= 2) {
                    String sName = firstIdent(args.get(0));
                    if (texSlotByName.containsKey(sName)) {
                        String uv = translateExprTokens(args.get(1), stage, varMap, locals, helperRename);
                        if (args.size() >= 3) {
                            String bias = translateExprTokens(args.get(2), stage, varMap, locals, helperRename);
                            return "gl_tex(_t_" + safeIdent(sName) + ", _s_" + safeIdent(sName) + ", " + uv + ", " + bias + ")";
                        }
                        return "gl_tex(_t_" + safeIdent(sName) + ", _s_" + safeIdent(sName) + ", " + uv + ")";
                    }
                }
            }
            if (name.equals("textureLod") && args.size() >= 3) {
                String sName = firstIdent(args.get(0));
                if (texSlotByName.containsKey(sName)) {
                    String uv = translateExprTokens(args.get(1), stage, varMap, locals, helperRename);
                    String lod = translateExprTokens(args.get(2), stage, varMap, locals, helperRename);
                    return "gl_tex_lod(_t_" + safeIdent(sName) + ", _s_" + safeIdent(sName) + ", " + uv + ", " + lod + ")";
                }
            }
            if (name.equals("texelFetch") && args.size() >= 2) {
                String sName = firstIdent(args.get(0));
                if (bufSlotByName.containsKey(sName) && kindByName.get(sName) == BindingKind.TEX_BUFFER) {
                    int slot = bufSlotByName.get(sName);
                    UniformInfo ui = uniformsByName.get(sName);
                    String helper = (ui != null && ui.glslType().startsWith("isampler")) ? "gl_tbo_fetch_i4"
                        : (ui != null && ui.glslType().startsWith("usampler")) ? "gl_tbo_fetch_u4"
                        : "gl_tbo_fetch_f4";
                    String idx = translateExprTokens(args.get(1), stage, varMap, locals, helperRename);
                    return helper + "(_b_" + safeIdent(sName) + ", " + idx + ", _gl_u._gl_tbo_comps[" + slot + "])";
                }
                if (texSlotByName.containsKey(sName)) {
                    String coord = translateExprTokens(args.get(1), stage, varMap, locals, helperRename);
                    String lod = args.size() >= 3 ? translateExprTokens(args.get(2), stage, varMap, locals, helperRename) : "0";
                    return "gl_tex_fetch(_t_" + safeIdent(sName) + ", " + coord + ", " + lod + ")";
                }
            }
            if (name.equals("textureSize") && args.size() >= 1) {
                String sName = firstIdent(args.get(0));
                if (texSlotByName.containsKey(sName)) {
                    String lod = args.size() >= 2 ? translateExprTokens(args.get(1), stage, varMap, locals, helperRename) : "0";
                    return "gl_tex_size(_t_" + safeIdent(sName) + ", " + lod + ")";
                }
            }

            if (name.equals("textureOffset") && args.size() >= 3) {
                String sName = firstIdent(args.get(0));
                if (texSlotByName.containsKey(sName)) {
                    String uv = translateExprTokens(args.get(1), stage, varMap, locals, helperRename);
                    String off = translateExprTokens(args.get(2), stage, varMap, locals, helperRename);
                    if (args.size() >= 4) {
                        String bias = translateExprTokens(args.get(3), stage, varMap, locals, helperRename);
                        return "_t_" + safeIdent(sName) + ".sample(_s_" + safeIdent(sName) + ", " + uv + ", bias(" + bias + "), " + off + ")";
                    }
                    return "_t_" + safeIdent(sName) + ".sample(_s_" + safeIdent(sName) + ", " + uv + ", " + off + ")";
                }
            }
            if (name.equals("texelFetchOffset") && args.size() >= 4) {
                String sName = firstIdent(args.get(0));
                if (texSlotByName.containsKey(sName)) {
                    String coord = translateExprTokens(args.get(1), stage, varMap, locals, helperRename);
                    String lod = translateExprTokens(args.get(2), stage, varMap, locals, helperRename);
                    String off = translateExprTokens(args.get(3), stage, varMap, locals, helperRename);
                    return "gl_tex_fetch(_t_" + safeIdent(sName) + ", (" + coord + ") + (" + off + "), " + lod + ")";
                }
            }

            // Built-in function renames
            String mapped = switch (name) {
                case "mod" -> "gl_mod";
                case "inversesqrt" -> "rsqrt";
                case "inverse" -> "gl_inverse";
                case "dFdx", "dFdxFine", "dFdxCoarse" -> "dfdx";
                case "dFdy", "dFdyFine", "dFdyCoarse" -> "dfdy";
                case "roundEven" -> "rint";
                case "floatBitsToInt" -> "gl_floatBitsToInt";
                case "floatBitsToUint" -> "gl_floatBitsToUint";
                case "intBitsToFloat" -> "gl_intBitsToFloat";
                case "uintBitsToFloat" -> "gl_uintBitsToFloat";
                default -> null;
            };
            if (mapped != null) {
                return mapped + "(" + translateArgList(args, stage, varMap, locals, helperRename) + ")";
            }
            if (name.equals("atan") && args.size() == 2) {
                return "atan2(" + translateArgList(args, stage, varMap, locals, helperRename) + ")";
            }
            if (name.equals("greaterThan") && args.size() == 2) return "(" + translateArg(args, 0, stage, varMap, locals, helperRename) + " > " + translateArg(args, 1, stage, varMap, locals, helperRename) + ")";
            if (name.equals("greaterThanEqual") && args.size() == 2) return "(" + translateArg(args, 0, stage, varMap, locals, helperRename) + " >= " + translateArg(args, 1, stage, varMap, locals, helperRename) + ")";
            if (name.equals("lessThan") && args.size() == 2) return "(" + translateArg(args, 0, stage, varMap, locals, helperRename) + " < " + translateArg(args, 1, stage, varMap, locals, helperRename) + ")";
            if (name.equals("lessThanEqual") && args.size() == 2) return "(" + translateArg(args, 0, stage, varMap, locals, helperRename) + " <= " + translateArg(args, 1, stage, varMap, locals, helperRename) + ")";
            if (name.equals("equal") && args.size() == 2) return "(" + translateArg(args, 0, stage, varMap, locals, helperRename) + " == " + translateArg(args, 1, stage, varMap, locals, helperRename) + ")";
            if (name.equals("notEqual") && args.size() == 2) return "(" + translateArg(args, 0, stage, varMap, locals, helperRename) + " != " + translateArg(args, 1, stage, varMap, locals, helperRename) + ")";

            // User helper function call: pass all directly or transitively referenced stage state
            String renamedFn = helperRename.get(name);
            if (renamedFn != null) {
                StringBuilder call = new StringBuilder();
                call.append(renamedFn).append('(').append(translateArgList(args, stage, varMap, locals, helperRename));
                List<String> extraArgs = buildHelperExtraArgs(stage, name);
                for (int ei = 0; ei < extraArgs.size(); ei++) {
                    if (!args.isEmpty() || ei > 0) call.append(", ");
                    call.append(extraArgs.get(ei));
                }
                call.append(')');
                return call.toString();
            }

            // Type constructor call (vec4(...), float(...), etc.)
            if (isGlslTypeName(name)) {
                return toMslType(name) + "(" + translateArgList(args, stage, varMap, locals, helperRename) + ")";
            }

            return null;
        }

        private String translateArg(List<List<Token>> args, int idx, StageUnit stage, Map<String, String> varMap, Set<String> locals, Map<String, String> helperRename) {
            return translateExprTokens(args.get(idx), stage, varMap, locals, helperRename);
        }

        private String translateArgList(List<List<Token>> args, StageUnit stage, Map<String, String> varMap, Set<String> locals, Map<String, String> helperRename) {
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < args.size(); k++) {
                if (k > 0) sb.append(", ");
                sb.append(translateExprTokens(args.get(k), stage, varMap, locals, helperRename));
            }
            return sb.toString();
        }

        private String translateExprString(String raw, StageUnit stage, Map<String, String> varMap, Map<String, String> localTypes, Map<String, String> helperRename) {
            if (raw == null || raw.isEmpty()) return "";
            return translateExprTokens(tokenize(raw), stage, varMap, new HashSet<>(localTypes.keySet()), helperRename);
        }

        private String translateArrayInit(String raw, StageUnit stage, String prefix) {
            Map<String, String> constMap = new HashMap<>();
            for (VarDecl c : stage.consts) {
                constMap.put(c.name, prefix + safeIdent(c.name));
            }
            List<Token> toks = tokenize(raw);
            if (!toks.isEmpty() && toks.get(0).kind == TokKind.IDENT && isGlslTypeName(toks.get(0).text)) {
                int br = toks.size() > 1 && toks.get(1).is("[") ? findMatching(toks, 1, "[", "]") : -1;
                if (br >= 0 && br + 1 < toks.size() && toks.get(br + 1).is("(")) {
                    int cp = findMatching(toks, br + 1, "(", ")");
                    if (cp >= 0) {
                        return "{" + translateExprTokens(toks.subList(br + 2, cp), stage, constMap, Set.of(), Map.of()) + "}";
                    }
                }
            }
            return translateExprTokens(toks, stage, constMap, Set.of(), Map.of());
        }

        private String translateExprTokens(List<Token> toks, StageUnit stage, Map<String, String> varMap, Set<String> locals, Map<String, String> helperRename) {
            StringBuilder sb = new StringBuilder();
            int i = 0;
            int n = toks.size();
            while (i < n) {
                Token t = toks.get(i);
                if (t.kind == TokKind.IDENT && i + 2 < n && toks.get(i + 1).is(".") && toks.get(i + 2).kind == TokKind.IDENT) {
                    String owner = stage.blockFieldOwner.get(t.text + "." + toks.get(i + 2).text);
                    if (owner != null) {
                        appendWithSpace(sb, uniformExpr(owner));
                        i += 3;
                        continue;
                    }
                }
                if (t.kind == TokKind.IDENT && i + 1 < n && toks.get(i + 1).is("(")) {
                    int close = findMatching(toks, i + 1, "(", ")");
                    if (close >= 0) {
                        List<List<Token>> args = splitCallArgs(toks, i + 2, close);
                        String rw = rewriteCall(t.text, args, stage, varMap, locals, helperRename);
                        if (rw != null) {
                            appendWithSpace(sb, rw);
                            i = close + 1;
                            continue;
                        }
                    }
                }
                if (t.kind == TokKind.IDENT && isGlslTypeName(t.text)) {
                    appendWithSpace(sb, toMslType(t.text));
                } else if (t.kind == TokKind.IDENT) {
                    boolean isMember = (i > 0 && toks.get(i - 1).is("."));
                    if (!isMember && !locals.contains(t.text) && varMap.containsKey(t.text)) {
                        appendWithSpace(sb, varMap.get(t.text));
                    } else {
                        appendWithSpace(sb, safeIdent(t.text));
                    }
                } else {
                    appendWithSpace(sb, t.text);
                }
                i++;
            }
            return sb.toString();
        }
    }

    private static void appendWithSpace(StringBuilder sb, String text) {
        if (text.isEmpty()) return;
        if (!sb.isEmpty()) {
            char prev = sb.charAt(sb.length() - 1);
            char cur = text.charAt(0);
            if (prev != ' ' && prev != '\n' && prev != '\t'
                && needsSpace(String.valueOf(prev), String.valueOf(cur))) {
                sb.append(' ');
            }
        }
        sb.append(text);
    }

    private static List<List<Token>> splitCallArgs(List<Token> toks, int start, int end) {
        List<List<Token>> args = new ArrayList<>();
        if (start >= end) return args;
        int p = 0, br = 0, bc = 0;
        int seg = start;
        for (int i = start; i < end; i++) {
            String s = toks.get(i).text;
            if (s.equals("(")) p++;
            else if (s.equals(")")) p = Math.max(0, p - 1);
            else if (s.equals("[")) br++;
            else if (s.equals("]")) br = Math.max(0, br - 1);
            else if (s.equals("{")) bc++;
            else if (s.equals("}")) bc = Math.max(0, bc - 1);
            else if (s.equals(",") && p == 0 && br == 0 && bc == 0) {
                args.add(toks.subList(seg, i));
                seg = i + 1;
            }
        }
        args.add(toks.subList(seg, end));
        return args;
    }

    private static String firstIdent(List<Token> toks) {
        for (Token t : toks) {
            if (t.kind == TokKind.IDENT) return t.text;
        }
        return "";
    }

    private static FuncDecl findMain(StageUnit stage) {
        for (FuncDecl fn : stage.functions) {
            if (fn.name.equals("main")) return fn;
        }
        return null;
    }

    private static FuncDecl findFunc(StageUnit stage, String name) {
        for (FuncDecl fn : stage.functions) {
            if (fn.name.equals(name)) return fn;
        }
        return null;
    }

    private static boolean tokensContain(List<Token> toks, String name) {
        for (Token t : toks) {
            if (t.kind == TokKind.IDENT && t.text.equals(name)) return true;
        }
        return false;
    }

    private static boolean tokensReferenceAny(List<Token> toks, Set<String> names) {
        if (names.isEmpty()) return false;
        for (Token t : toks) {
            if (t.kind == TokKind.IDENT && names.contains(t.text)) return true;
        }
        return false;
    }

    private static BindingKind bindingKindFor(String glslType) {
        return switch (glslType) {
            case "sampler2DArray", "isampler2DArray", "usampler2DArray" -> BindingKind.TEX_2D_ARRAY;
            case "sampler3D", "isampler3D", "usampler3D" -> BindingKind.TEX_3D;
            case "samplerCube" -> BindingKind.TEX_CUBE;
            case "sampler2DShadow" -> BindingKind.TEX_2D_SHADOW;
            case "samplerBuffer", "isamplerBuffer", "usamplerBuffer" -> BindingKind.TEX_BUFFER;
            default -> BindingKind.TEX_2D;
        };
    }

    private static SamplerKind samplerKindFor(String glslType) {
        if (glslType.startsWith("isampler")) return SamplerKind.INT;
        if (glslType.startsWith("usampler")) return SamplerKind.UINT;
        return SamplerKind.FLOAT;
    }

    private static String toMslTexType(BindingKind kind, SamplerKind sk) {
        String elem = switch (sk) {
            case INT -> "int";
            case UINT -> "uint";
            default -> "float";
        };
        return switch (kind) {
            case TEX_2D_ARRAY -> "texture2d_array<" + elem + ">";
            case TEX_3D -> "texture3d<" + elem + ">";
            case TEX_CUBE -> "texturecube<" + elem + ">";
            case TEX_2D_SHADOW -> "depth2d<float>";
            default -> "texture2d<" + elem + ">";
        };
    }

    private static boolean isGlslTypeName(String t) {
        return switch (t) {
            case "void", "bool", "int", "uint", "float", "double",
                 "vec2", "vec3", "vec4",
                 "ivec2", "ivec3", "ivec4",
                 "uvec2", "uvec3", "uvec4",
                 "bvec2", "bvec3", "bvec4",
                 "dvec2", "dvec3", "dvec4",
                 "mat2", "mat3", "mat4",
                 "mat2x2", "mat3x3", "mat4x4" -> true;
            default -> false;
        };
    }

    private static String toMslType(String glslType) {
        return switch (glslType) {
            case "vec2", "dvec2" -> "float2";
            case "vec3", "dvec3" -> "float3";
            case "vec4", "dvec4" -> "float4";
            case "ivec2" -> "int2";
            case "ivec3" -> "int3";
            case "ivec4" -> "int4";
            case "uvec2" -> "uint2";
            case "uvec3" -> "uint3";
            case "uvec4" -> "uint4";
            case "bvec2" -> "bool2";
            case "bvec3" -> "bool3";
            case "bvec4" -> "bool4";
            case "mat2", "mat2x2" -> "float2x2";
            case "mat3", "mat3x3" -> "float3x3";
            case "mat4", "mat4x4" -> "float4x4";
            case "double" -> "float";
            default -> safeIdent(glslType);
        };
    }

    private static String safeIdent(String name) {
        if (MSL_RESERVED_IDENT.contains(name)) {
            return "_glr_" + name;
        }
        return name;
    }
}
