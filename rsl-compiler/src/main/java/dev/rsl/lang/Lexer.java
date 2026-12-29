package dev.rsl.lang;

import java.util.ArrayList;
import java.util.List;
import dev.rsl.lang.Ast.Span;

/** Lossless token stream for source tools, including comments, whitespace and physical lines. */
public final class Lexer {
    public enum Kind { ID, NUMBER, STRING, CHAR, SYMBOL, COMMENT, SPACE, NEWLINE, EOF }
    public record Token(Kind kind, String text, Span span) implements Ast.Node {}

    private final String file, source;
    private int cursor, first, firstLine, firstColumn;
    private int line = 1, column = 1;
    private final ArrayList<Token> result = new ArrayList<>();

    private Lexer(String file, String source) {
        this.file = file;
        this.source = source;
    }

    public static List<Token> lex(String file, String source) {
        return new Lexer(file, source).scan();
    }

    private List<Token> scan() {
        while (!end()) {
            start();
            char c = peek();
            if (lineBreak(c)) {
                advance();
                emit(Kind.NEWLINE);
            } else if (c == ' ' || c == '\t' || cursor == 0 && c == '\ufeff') {
                advance();
                while (peek() == ' ' || peek() == '\t') advance();
                emit(Kind.SPACE);
            } else if (head(c)) {
                word();
                emit(Kind.ID);
            } else if (digit(c)) {
                number();
                emit(Kind.NUMBER);
            } else if (c == '"' || c == '\'') {
                quoted(c);
                emit(c == '"' ? Kind.STRING : Kind.CHAR);
            } else if (take("//")) {
                while (!end() && !lineBreak(peek())) advance();
                emit(Kind.COMMENT);
            } else if (take("/*")) {
                while (!end() && !source.startsWith("*/", cursor)) advance();
                if (!take("*/")) throw error("块注释缺少 */");
                emit(Kind.COMMENT);
            } else {
                symbol();
                emit(Kind.SYMBOL);
            }
        }
        start();
        emit(Kind.EOF);
        return List.copyOf(result);
    }

    private void start() {
        first = cursor;
        firstLine = line;
        firstColumn = column;
    }

    private Span span() {
        return new Span(file, first, cursor, firstLine, firstColumn, line, column);
    }

    private SyntaxError error(String message) { return new SyntaxError(span(), message); }
    private void emit(Kind kind) { result.add(new Token(kind, source.substring(first, cursor), span())); }
    private boolean end() { return cursor >= source.length(); }
    private char peek() { return end() ? '\0' : source.charAt(cursor); }
    private char ahead(int n) { return cursor+n >= source.length() ? '\0' : source.charAt(cursor+n); }
    private static boolean digit(char c) { return c >= '0' && c <= '9'; }
    private static boolean head(char c) { return c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'; }
    private static boolean lineBreak(char c) { return c == '\n' || c == '\r'; }

    private void advance() {
        char c = source.charAt(cursor++);
        if (lineBreak(c)) {
            if (c == '\r' && peek() == '\n') cursor++;
            line++;
            column = 1;
        } else {
            column++;
        }
    }

    private boolean take(String s) {
        if (!source.startsWith(s, cursor)) return false;
        cursor += s.length();
        column += s.length();
        return true;
    }

    private void word() {
        while (head(peek()) || digit(peek())) advance();
    }

    private void number() {
        while (digit(peek())) advance();
        if (peek() == '.' && digit(ahead(1))) {
            advance();
            while (digit(peek())) advance();
        }
        if (peek() == 'e' || peek() == 'E') {
            int exponent = cursor;
            advance();
            if (peek() == '+' || peek() == '-') advance();
            if (!digit(peek())) throw atOffset(span(), exponent-first, cursor-first, "指数缺少数字");
            while (digit(peek())) advance();
        }
        if (head(peek())) {
            int suffix = cursor;
            word();
            String unit = source.substring(suffix, cursor);
            switch (unit) {
                case "gt", "rt", "s", "min", "h" -> {}
                default -> throw atOffset(span(), suffix-first, cursor-first,
                        "未知数字后缀 '" + unit + "'，仅可直接使用 gt、rt、s、min、h");
            }
        }
    }

    private void quoted(char quote) {
        advance();
        while (!end() && !lineBreak(peek())) {
            if (peek() == quote) {
                advance();
                decode(source.substring(first, cursor), span());
                return;
            }
            if (peek() == '\\') {
                advance();
                if (end() || lineBreak(peek())) break;
            }
            advance();
        }
        throw error("文字缺少结束引号 " + quote);
    }

    // Literals and numbers cannot cross a line. Keep diagnostics in the original UTF-16 coordinates.
    private static SyntaxError atOffset(Span s, int from, int to, String message) {
        return new SyntaxError(new Span(s.file(), s.start()+from, s.start()+to,
                s.line(), s.column()+from, s.line(), s.column()+to), message);
    }

    static String decode(String raw, Span span) {
        StringBuilder value = new StringBuilder();
        int limit = raw.length()-1;
        for (int i=1; i<limit;) {
            int start = i;
            int scalar = raw.codePointAt(i);
            i += Character.charCount(scalar);
            if (scalar == '\\') {
                char code = raw.charAt(i++);
                switch (code) {
                    case 'n' -> scalar = '\n';
                    case 'r' -> scalar = '\r';
                    case 't' -> scalar = '\t';
                    case '\\', '"', '\'' -> scalar = code;
                    case 'u' -> {
                        if (raw.charAt(i) != '{')
                            throw atOffset(span, start, i, "Unicode 转义需要花括号和一至六位十六进制数");
                        int digits = ++i;
                        scalar = 0;
                        while (i < limit && raw.charAt(i) != '}') {
                            char c = raw.charAt(i);
                            int d = Character.digit(c, 16);
                            if (i-digits == 6 || c > 127 || d < 0)
                                throw atOffset(span, i, i+1, "Unicode 转义需要一至六位十六进制数");
                            scalar = scalar*16 + d;
                            i++;
                        }
                        if (i == limit || i == digits)
                            throw atOffset(span, start, i, "Unicode 转义缺少数值或右花括号");
                        i++;
                    }
                    default -> throw atOffset(span, start, i, "未知转义字符 \\" + code);
                }
            }
            if (scalar > Character.MAX_CODE_POINT || scalar >= 0xd800 && scalar <= 0xdfff)
                throw atOffset(span, start, i, "不是有效的 Unicode 标量值");
            if (raw.charAt(0) == '\'' && !value.isEmpty())
                throw atOffset(span, start, i, "字符常量只允许一个 Unicode 标量");
            value.appendCodePoint(scalar);
        }
        if (raw.charAt(0) == '\'' && value.isEmpty())
            throw new SyntaxError(span, "字符常量不能为空");
        return value.toString();
    }

    private void symbol() {
        if (take("..<") || take("..=") || take("..") || take("->") || take("=>") ||
                take("**") || take("&&") || take("||") || take("==") || take("!=") ||
                take("<<") || take(">>") || take("<=") || take(">=")) return;
        char c = peek();
        advance();
        if (c == ';') throw error("语句之间需要换行，不能使用分号");
        if ("{}()[],:.?+-*/%&|^~!=<>".indexOf(c) < 0) {
            if (Character.isHighSurrogate(c) && Character.isLowSurrogate(peek())) advance();
            throw error("无法识别的字符 " + source.substring(first, cursor));
        }
    }
}
