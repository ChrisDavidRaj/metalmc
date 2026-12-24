package com.metalmc.integration.opengl.glsl;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java GLSL preprocessor supporting comments, line continuations, #version/#extension,
 * object-like & function-like #define/#undef, and nested #if/#ifdef/#ifndef/#elif/#else/#endif
 * with a full integer expression evaluator.
 */
public final class GlslPreprocessor {

    private static final int MAX_MACRO_DEPTH = 16;

    public record Result(String source, int version, boolean isCoreProfile, List<String> diagnostics) {}

    private record Macro(String name, List<String> params, String body, boolean isFunction) {}

    private record CondFrame(boolean parentActive, boolean currentActive, boolean branchTaken) {}

    private GlslPreprocessor() {}

    public static Result preprocess(String rawSource, Map<String, String> predefinedMacros) {
        if (rawSource == null || rawSource.isEmpty()) {
            return new Result("", 150, true, List.of());
        }

        String noComments = stripCommentsAndJoinLines(rawSource);
        Map<String, Macro> macros = new LinkedHashMap<>();
        macros.put("GL_core_profile", new Macro("GL_core_profile", List.of(), "1", false));
        macros.put("METALMC", new Macro("METALMC", List.of(), "1", false));
        if (predefinedMacros != null) {
            for (Map.Entry<String, String> e : predefinedMacros.entrySet()) {
                macros.put(e.getKey(), new Macro(e.getKey(), List.of(), e.getValue() == null ? "" : e.getValue(), false));
            }
        }

        int version = 150;
        boolean coreProfile = true;
        List<String> diagnostics = new ArrayList<>();
        Deque<CondFrame> stack = new ArrayDeque<>();
        StringBuilder out = new StringBuilder(noComments.length() + 64);

        String[] lines = noComments.split("\n", -1);
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("#")) {
                String afterHash = trimmed.substring(1).trim();
                int sp = findWhitespace(afterHash);
                String dir = sp < 0 ? afterHash : afterHash.substring(0, sp);
                String rest = sp < 0 ? "" : afterHash.substring(sp).trim();

                boolean parentActive = stack.isEmpty() || stack.peek().currentActive;
                switch (dir) {
                    case "ifdef" -> {
                        boolean cond = parentActive && macros.containsKey(firstToken(rest));
                        stack.push(new CondFrame(parentActive, cond, cond));
                    }
                    case "ifndef" -> {
                        boolean cond = parentActive && !macros.containsKey(firstToken(rest));
                        stack.push(new CondFrame(parentActive, cond, cond));
                    }
                    case "if" -> {
                        boolean cond = parentActive && evalCondExpr(rest, macros) != 0;
                        stack.push(new CondFrame(parentActive, cond, cond));
                    }
                    case "elif" -> {
                        if (stack.isEmpty()) {
                            diagnostics.add("Unmatched #elif");
                        } else {
                            CondFrame f = stack.pop();
                            boolean cond = f.parentActive && !f.branchTaken && evalCondExpr(rest, macros) != 0;
                            stack.push(new CondFrame(f.parentActive, cond, f.branchTaken || cond));
                        }
                    }
                    case "else" -> {
                        if (stack.isEmpty()) {
                            diagnostics.add("Unmatched #else");
                        } else {
                            CondFrame f = stack.pop();
                            boolean cond = f.parentActive && !f.branchTaken;
                            stack.push(new CondFrame(f.parentActive, cond, true));
                        }
                    }
                    case "endif" -> {
                        if (stack.isEmpty()) {
                            diagnostics.add("Unmatched #endif");
                        } else {
                            stack.pop();
                        }
                    }
                    case "version" -> {
                        if (parentActive) {
                            String[] parts = rest.split("\\s+");
                            if (parts.length > 0 && !parts[0].isEmpty()) {
                                try {
                                    version = Integer.parseInt(parts[0]);
                                    macros.put("__VERSION__", new Macro("__VERSION__", List.of(), String.valueOf(version), false));
                                } catch (NumberFormatException ignored) {
                                }
                            }
                            if (parts.length > 1 && "compatibility".equals(parts[1])) {
                                coreProfile = false;
                            }
                        }
                    }
                    case "define" -> {
                        if (parentActive && !rest.isEmpty()) {
                            parseDefine(rest, macros);
                        }
                    }
                    case "undef" -> {
                        if (parentActive && !rest.isEmpty()) {
                            macros.remove(firstToken(rest));
                        }
                    }
                    case "extension", "pragma", "line", "" -> {
                        // Silently consume
                    }
                    default -> {
                        if (parentActive && dir.equals("error")) {
                            diagnostics.add("#error: " + rest);
                        }
                    }
                }
                out.append('\n');
                continue;
            }

            if (stack.isEmpty() || stack.peek().currentActive) {
                out.append(expandMacros(line, macros, 0));
            }
            out.append('\n');
        }

        return new Result(out.toString(), version, coreProfile, diagnostics);
    }

    private static String stripCommentsAndJoinLines(String src) {
        String normalized = src.replace("\r\n", "\n").replace('\r', '\n');
        // Strip comments first so line continuations work cleanly
        StringBuilder sb = new StringBuilder(normalized.length());
        int n = normalized.length();
        int i = 0;
        while (i < n) {
            char c = normalized.charAt(i);
            if (c == '/' && i + 1 < n) {
                char next = normalized.charAt(i + 1);
                if (next == '/') {
                    i += 2;
                    while (i < n && normalized.charAt(i) != '\n') {
                        i++;
                    }
                    continue;
                }
                if (next == '*') {
                    i += 2;
                    while (i + 1 < n && !(normalized.charAt(i) == '*' && normalized.charAt(i + 1) == '/')) {
                        if (normalized.charAt(i) == '\n') {
                            sb.append('\n');
                        }
                        i++;
                    }
                    i = Math.min(n, i + 2);
                    sb.append(' ');
                    continue;
                }
            }
            if (c == '\\' && i + 1 < n && normalized.charAt(i + 1) == '\n') {
                i += 2;
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static void parseDefine(String rest, Map<String, Macro> macros) {
        int i = 0;
        int n = rest.length();
        while (i < n && isIdentPart(rest.charAt(i))) {
            i++;
        }
        if (i == 0) {
            return;
        }
        String name = rest.substring(0, i);
        if (i < n && rest.charAt(i) == '(') {
            // Function-like macro (must have '(' immediately after name)
            int close = rest.indexOf(')', i + 1);
            if (close < 0) {
                return;
            }
            String paramStr = rest.substring(i + 1, close).trim();
            List<String> params = new ArrayList<>();
            if (!paramStr.isEmpty()) {
                for (String p : paramStr.split(",")) {
                    String pt = p.trim();
                    if (!pt.isEmpty()) {
                        params.add(pt);
                    }
                }
            }
            String body = rest.substring(close + 1).trim();
            macros.put(name, new Macro(name, params, body, true));
        } else {
            String body = rest.substring(i).trim();
            macros.put(name, new Macro(name, List.of(), body, false));
        }
    }

    private static String expandMacros(String input, Map<String, Macro> macros, int depth) {
        if (depth >= MAX_MACRO_DEPTH || macros.isEmpty() || input.isEmpty()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length());
        int n = input.length();
        int i = 0;
        while (i < n) {
            char c = input.charAt(i);
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(input.charAt(i))) {
                    i++;
                }
                String ident = input.substring(start, i);
                Macro m = macros.get(ident);
                if (m == null) {
                    sb.append(ident);
                    continue;
                }
                if (!m.isFunction) {
                    if (m.body.contains(ident)) {
                        sb.append(m.body);
                    } else {
                        sb.append(expandMacros(m.body, macros, depth + 1));
                    }
                    continue;
                }
                // Function-like macro: skip whitespace and look for '('
                int j = i;
                while (j < n && Character.isWhitespace(input.charAt(j))) {
                    j++;
                }
                if (j >= n || input.charAt(j) != '(') {
                    sb.append(ident);
                    continue;
                }
                int close = findMatchingParen(input, j);
                if (close < 0) {
                    sb.append(ident);
                    continue;
                }
                List<String> args = splitMacroArgs(input.substring(j + 1, close));
                String substituted = substituteArgs(m.body, m.params, args);
                sb.append(expandMacros(substituted, macros, depth + 1));
                i = close + 1;
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static String substituteArgs(String body, List<String> params, List<String> args) {
        if (params.isEmpty()) {
            return body;
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (int k = 0; k < params.size(); k++) {
            map.put(params.get(k), k < args.size() ? args.get(k) : "");
        }
        StringBuilder sb = new StringBuilder(body.length());
        int n = body.length();
        int i = 0;
        while (i < n) {
            char c = body.charAt(i);
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(body.charAt(i))) {
                    i++;
                }
                String ident = body.substring(start, i);
                sb.append(map.getOrDefault(ident, ident));
                continue;
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    private static List<String> splitMacroArgs(String inside) {
        List<String> args = new ArrayList<>();
        if (inside.trim().isEmpty()) {
            return args;
        }
        int depth = 0;
        int start = 0;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (c == ',' && depth == 0) {
                args.add(inside.substring(start, i).trim());
                start = i + 1;
            }
        }
        args.add(inside.substring(start).trim());
        return args;
    }

    private static int findMatchingParen(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static long evalCondExpr(String rawExpr, Map<String, Macro> macros) {
        // First replace defined(X) / defined X before macro-expanding remaining identifiers
        StringBuilder prep = new StringBuilder(rawExpr.length());
        int n = rawExpr.length();
        int i = 0;
        while (i < n) {
            char c = rawExpr.charAt(i);
            if (isIdentStart(c)) {
                int start = i;
                i++;
                while (i < n && isIdentPart(rawExpr.charAt(i))) i++;
                String ident = rawExpr.substring(start, i);
                if (ident.equals("defined")) {
                    while (i < n && Character.isWhitespace(rawExpr.charAt(i))) i++;
                    boolean hasParen = (i < n && rawExpr.charAt(i) == '(');
                    if (hasParen) i++;
                    while (i < n && Character.isWhitespace(rawExpr.charAt(i))) i++;
                    int ns = i;
                    while (i < n && isIdentPart(rawExpr.charAt(i))) i++;
                    String sym = rawExpr.substring(ns, i);
                    if (hasParen) {
                        while (i < n && rawExpr.charAt(i) != ')') i++;
                        if (i < n) i++;
                    }
                    prep.append(macros.containsKey(sym) ? "1" : "0");
                    continue;
                }
                prep.append(ident);
                continue;
            }
            prep.append(c);
            i++;
        }
        String expanded = expandMacros(prep.toString(), macros, 0);
        try {
            return new ExprParser(expanded).parse();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static int findWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    private static String firstToken(String s) {
        int i = 0;
        while (i < s.length() && isIdentPart(s.charAt(i))) i++;
        return s.substring(0, i);
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    /** Minimal C/GLSL preprocessor integer expression parser. */
    private static final class ExprParser {
        private final String s;
        private int pos = 0;

        ExprParser(String s) {
            this.s = s;
        }

        long parse() {
            long v = parseTernary();
            return v;
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private boolean match(String op) {
            skipWs();
            if (s.startsWith(op, pos)) {
                if (op.length() == 1 && (op.equals("|") || op.equals("&") || op.equals("=") || op.equals("<") || op.equals(">"))) {
                    char c = op.charAt(0);
                    if (pos + 1 < s.length() && s.charAt(pos + 1) == c) return false;
                    if ((c == '<' || c == '>') && pos + 1 < s.length() && s.charAt(pos + 1) == '=') return false;
                }
                pos += op.length();
                return true;
            }
            return false;
        }

        private long parseTernary() {
            long cond = parseOr();
            if (match("?")) {
                long t = parseTernary();
                if (match(":")) {
                    long f = parseTernary();
                    return cond != 0 ? t : f;
                }
                return t;
            }
            return cond;
        }

        private long parseOr() {
            long v = parseAnd();
            while (match("||")) {
                long r = parseAnd();
                v = (v != 0 || r != 0) ? 1 : 0;
            }
            return v;
        }

        private long parseAnd() {
            long v = parseBitOr();
            while (match("&&")) {
                long r = parseBitOr();
                v = (v != 0 && r != 0) ? 1 : 0;
            }
            return v;
        }

        private long parseBitOr() {
            long v = parseBitXor();
            while (match("|")) v |= parseBitXor();
            return v;
        }

        private long parseBitXor() {
            long v = parseBitAnd();
            while (match("^")) v ^= parseBitAnd();
            return v;
        }

        private long parseBitAnd() {
            long v = parseEq();
            while (match("&")) v &= parseEq();
            return v;
        }

        private long parseEq() {
            long v = parseRel();
            while (true) {
                if (match("==")) v = (v == parseRel()) ? 1 : 0;
                else if (match("!=")) v = (v != parseRel()) ? 1 : 0;
                else break;
            }
            return v;
        }

        private long parseRel() {
            long v = parseShift();
            while (true) {
                if (match("<=")) v = (v <= parseShift()) ? 1 : 0;
                else if (match(">=")) v = (v >= parseShift()) ? 1 : 0;
                else if (match("<")) v = (v < parseShift()) ? 1 : 0;
                else if (match(">")) v = (v > parseShift()) ? 1 : 0;
                else break;
            }
            return v;
        }

        private long parseShift() {
            long v = parseAdd();
            while (true) {
                if (match("<<")) v <<= parseAdd();
                else if (match(">>")) v >>= parseAdd();
                else break;
            }
            return v;
        }

        private long parseAdd() {
            long v = parseMul();
            while (true) {
                if (match("+")) v += parseMul();
                else if (match("-")) v -= parseMul();
                else break;
            }
            return v;
        }

        private long parseMul() {
            long v = parseUnary();
            while (true) {
                if (match("*")) v *= parseUnary();
                else if (match("/")) {
                    long r = parseUnary();
                    v = (r == 0) ? 0 : (v / r);
                } else if (match("%")) {
                    long r = parseUnary();
                    v = (r == 0) ? 0 : (v % r);
                } else break;
            }
            return v;
        }

        private long parseUnary() {
            skipWs();
            if (match("!")) return parseUnary() == 0 ? 1 : 0;
            if (match("~")) return ~parseUnary();
            if (match("+")) return parseUnary();
            if (match("-")) return -parseUnary();
            return parsePrimary();
        }

        private long parsePrimary() {
            skipWs();
            if (pos >= s.length()) return 0;
            if (s.charAt(pos) == '(') {
                pos++;
                long v = parseTernary();
                match(")");
                return v;
            }
            char c = s.charAt(pos);
            if (c >= '0' && c <= '9') {
                int start = pos;
                if (c == '0' && pos + 1 < s.length() && (s.charAt(pos + 1) == 'x' || s.charAt(pos + 1) == 'X')) {
                    pos += 2;
                    while (pos < s.length() && isHexDigit(s.charAt(pos))) pos++;
                    String hex = s.substring(start + 2, pos);
                    skipIntSuffix();
                    return hex.isEmpty() ? 0 : Long.parseUnsignedLong(hex, 16);
                }
                while (pos < s.length() && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                String num = s.substring(start, pos);
                skipIntSuffix();
                return num.isEmpty() ? 0 : Long.parseLong(num, 10);
            }
            if (isIdentStart(c)) {
                while (pos < s.length() && isIdentPart(s.charAt(pos))) pos++;
                return 0; // undefined macro evaluates to 0 per GLSL spec
            }
            pos++;
            return 0;
        }

        private void skipIntSuffix() {
            while (pos < s.length() && (s.charAt(pos) == 'u' || s.charAt(pos) == 'U' || s.charAt(pos) == 'l' || s.charAt(pos) == 'L')) {
                pos++;
            }
        }

        private boolean isHexDigit(char c) {
            return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        }
    }
}
