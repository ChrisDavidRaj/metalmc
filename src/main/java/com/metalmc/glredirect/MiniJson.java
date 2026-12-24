package com.metalmc.glredirect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class MiniJson {
    private final String text;
    private int index;

    private MiniJson(String text) {
        this.text = text;
    }

    public static Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON text must not be null");
        }
        MiniJson parser = new MiniJson(text);
        parser.skipWhitespace();
        Object value = parser.parseValue();
        parser.skipWhitespace();
        if (parser.index != parser.text.length()) {
            throw parser.error("Unexpected trailing content");
        }
        return value;
    }

    private Object parseValue() {
        skipWhitespace();
        if (index >= text.length()) {
            throw error("Unexpected end of input");
        }
        char c = text.charAt(index);
        return switch (c) {
            case '{' -> parseObject();
            case '[' -> parseArray();
            case '"' -> parseString();
            case 't' -> parseLiteral("true", Boolean.TRUE);
            case 'f' -> parseLiteral("false", Boolean.FALSE);
            case 'n' -> parseLiteral("null", null);
            default -> {
                if (c == '-' || (c >= '0' && c <= '9')) {
                    yield parseNumber();
                }
                throw error("Unexpected character '" + c + "'");
            }
        };
    }

    private Map<String, Object> parseObject() {
        expect('{');
        Map<String, Object> map = new LinkedHashMap<>();
        skipWhitespace();
        if (peek('}')) {
            index++;
            return map;
        }
        while (true) {
            skipWhitespace();
            if (!peek('"')) {
                throw error("Expected string object key");
            }
            String key = parseString();
            skipWhitespace();
            expect(':');
            Object value = parseValue();
            if (map.containsKey(key)) {
                throw error("Duplicate key '" + key + "'");
            }
            map.put(key, value);
            skipWhitespace();
            if (peek(',')) {
                index++;
                continue;
            }
            if (peek('}')) {
                index++;
                return map;
            }
            throw error("Expected ',' or '}' in object");
        }
    }

    private List<Object> parseArray() {
        expect('[');
        List<Object> list = new ArrayList<>();
        skipWhitespace();
        if (peek(']')) {
            index++;
            return list;
        }
        while (true) {
            list.add(parseValue());
            skipWhitespace();
            if (peek(',')) {
                index++;
                continue;
            }
            if (peek(']')) {
                index++;
                return list;
            }
            throw error("Expected ',' or ']' in array");
        }
    }

    private String parseString() {
        expect('"');
        StringBuilder sb = new StringBuilder();
        while (index < text.length()) {
            char c = text.charAt(index++);
            if (c == '"') {
                return sb.toString();
            }
            if (c < 32) {
                throw error("Unescaped control character in string");
            }
            if (c == '\\') {
                if (index >= text.length()) {
                    throw error("Unterminated escape sequence");
                }
                char esc = text.charAt(index++);
                switch (esc) {
                    case '"', '\\', '/' -> sb.append(esc);
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (index + 4 > text.length()) {
                            throw error("Truncated unicode escape");
                        }
                        String hex = text.substring(index, index + 4);
                        try {
                            sb.append((char) Integer.parseInt(hex, 16));
                        } catch (NumberFormatException e) {
                            throw error("Invalid unicode escape '\\u" + hex + "'");
                        }
                        index += 4;
                    }
                    default -> throw error("Invalid escape sequence '\\" + esc + "'");
                }
            } else {
                sb.append(c);
            }
        }
        throw error("Unterminated string");
    }

    private Number parseNumber() {
        int start = index;
        if (peek('-')) {
            index++;
        }
        if (index >= text.length()) {
            throw error("Invalid number");
        }
        char first = text.charAt(index);
        if (first == '0') {
            index++;
        } else if (first >= '1' && first <= '9') {
            index++;
            while (index < text.length() && isDigit(text.charAt(index))) {
                index++;
            }
        } else {
            throw error("Invalid number");
        }

        boolean floating = false;
        if (index < text.length() && text.charAt(index) == '.') {
            floating = true;
            index++;
            int fracStart = index;
            while (index < text.length() && isDigit(text.charAt(index))) {
                index++;
            }
            if (index == fracStart) {
                throw error("Invalid fractional number");
            }
        }
        if (index < text.length() && (text.charAt(index) == 'e' || text.charAt(index) == 'E')) {
            floating = true;
            index++;
            if (index < text.length() && (text.charAt(index) == '+' || text.charAt(index) == '-')) {
                index++;
            }
            int expStart = index;
            while (index < text.length() && isDigit(text.charAt(index))) {
                index++;
            }
            if (index == expStart) {
                throw error("Invalid exponent in number");
            }
        }

        String slice = text.substring(start, index);
        if (slice.equals("-")) {
            throw error("Invalid number '-'");
        }
        try {
            return floating ? Double.valueOf(slice) : Long.valueOf(slice);
        } catch (NumberFormatException e) {
            throw error("Number out of range: " + slice);
        }
    }

    private Object parseLiteral(String literal, Object value) {
        if (text.startsWith(literal, index)) {
            index += literal.length();
            return value;
        }
        throw error("Expected '" + literal + "'");
    }

    private void skipWhitespace() {
        while (index < text.length()) {
            char c = text.charAt(index);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                index++;
            } else {
                break;
            }
        }
    }

    private boolean peek(char expected) {
        return index < text.length() && text.charAt(index) == expected;
    }

    private void expect(char expected) {
        if (!peek(expected)) {
            throw error("Expected '" + expected + "'");
        }
        index++;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private IllegalArgumentException error(String message) {
        return new IllegalArgumentException(message + " at index " + index);
    }
}
