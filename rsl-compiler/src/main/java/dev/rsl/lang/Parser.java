package dev.rsl.lang;

import dev.rsl.lang.Ast.*;
import dev.rsl.lang.Lexer.Kind;
import dev.rsl.lang.Lexer.Token;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Recursive-descent declarations and statements, with precedence climbing for expressions. */
public final class Parser {
    private static final Set<String> RESERVED = Set.of("true", "false", "let", "var", "const", "if",
            "else", "for", "return", "match", "fn", "type", "record", "enum", "module", "import", "pub");
    private static final Pattern NUMBER = Pattern.compile("([0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)(.*)");
    private final Tokens tokens;
    private final String source;
    private final boolean compact;
    private int cursor, angleDepth;

    public static Program parse(String file, String source) {
        return new Parser(file, source).program();
    }

    /** Internal build representation. Sources checks module and local shadowing before using batches. */
    public static Program parseForBuild(String file, String source) {
        var parser=new Parser(file,source,null,true);
        try { return parser.program(); }
        catch (SyntaxError e) {
            // The public parser lexes to EOF first. Preserve the same diagnostic priority on invalid source.
            parser.tokens.finishLexing();
            throw e;
        }
    }

    static List<Assign> cellAssignments(String text, Span span) {
        var parser = new Parser(span.file(),text,span,false);
        return parser.statements(false).stream().map(Assign.class::cast).toList();
    }

    public static List<Stmt> parseStatements(String file, String source) {
        return new Parser(file, source).statements(false);
    }

    public static Expr parseExpression(String file, String source) {
        Parser parser = new Parser(file, source);
        Expr value = parser.expr();
        parser.lines();
        if (!parser.eof()) throw parser.trailing("表达式末尾有多余内容");
        return value;
    }

    private Parser(String file, String source) {
        this(file,source,null,false);
    }

    private Parser(String file,String source,Span origin,boolean compact) {
        this.source=source;
        this.compact=compact;
        tokens = new Tokens(Lexer.tokens(file,source,origin));
        if (!compact) while (tokens.input.hasNext()) tokens.read();
    }

    /** Parser lookahead uses absolute token positions. Drop consumed prefixes only between statements. */
    private static final class Tokens {
        final Iterator<Token> input;
        private final ArrayList<Token> window=new ArrayList<>();
        private int base,depth;
        private SyntaxError lexicalError;
        Tokens(Iterator<Token> input) { this.input=input; }
        Token get(int index) {
            while (index>=base+window.size()) read();
            return window.get(index-base);
        }
        void discardBefore(int index) {
            if(index-base<4096)return;
            // last() can walk back over physical newlines.
            while(index>base && get(index).kind()==Kind.NEWLINE)index--;
            window.subList(0,index-base).clear();
            base=index;
        }
        void finishLexing() {
            if(lexicalError!=null)throw lexicalError;
            while(input.hasNext())input.next();
        }
        void read() {
            // Speculative syntax lookahead may catch SyntaxError and retry at an earlier token.
            if(lexicalError!=null)throw lexicalError;
            Token t;
            try { t=input.next(); }
            catch (SyntaxError e) { lexicalError=e; throw e; }
            if (t.kind() == Kind.SPACE) return;
            Span s = t.span();
            if (t.kind() == Kind.COMMENT) {
                if (s.line() == s.endLine()) return;
                t = new Token(Kind.NEWLINE, "\n", s);
            }
            if (t.kind() == Kind.NEWLINE && depth > 0) return;
            if (t.text().equals("(") || t.text().equals("[")) depth++;
            if (t.text().equals(")") || t.text().equals("]")) depth--;
            // Keep each potential type closer addressable. Expressions rejoin adjacent shift/comparison
            // tokens, so trying a generic call never mutates the stream on a failed lookahead.
            if (t.text().equals(">>") || t.text().equals(">=")) {
                window.add(new Token(Kind.SYMBOL, ">", new Span(s.file(), s.start(), s.start()+1,
                        s.line(), s.column(), s.line(), s.column()+1)));
                t = new Token(Kind.SYMBOL, t.text().substring(1), new Span(s.file(), s.start()+1, s.end(),
                        s.line(), s.column()+1, s.endLine(), s.endColumn()));
            }
            window.add(t);
        }
    }

    private Token token() { return tokens.get(cursor); }
    private Token last() {
        int pos = cursor-1;
        while (pos > 0 && tokens.get(pos).kind() == Kind.NEWLINE) pos--;
        return tokens.get(pos);
    }
    private String text() { return token().text(); }
    private boolean at(String s) { return text().equals(s); }
    private boolean nextIs(String s) { return !eof() && tokens.get(cursor+1).text().equals(s); }
    private static boolean adjacent(Token a, Token b) { return a.span().end() == b.span().start(); }
    private boolean eof() { return token().kind() == Kind.EOF; }
    private boolean newline() { return token().kind() == Kind.NEWLINE; }
    private Token advance() {
        if (eof()) throw error("文件意外结束");
        Token value = tokens.get(cursor++);
        if (angleDepth > 0) lines();
        return value;
    }
    private boolean accept(String s) {
        if (!at(s)) return false;
        advance();
        return true;
    }
    // Skip a physical line only where the current construct is incomplete.
    private void need(String s) {
        lines();
        if (!accept(s)) throw error("需要 '" + s + "'");
    }
    private void lines() { while (newline()) cursor++; }
    private boolean follows(String s) {
        int pos = cursor;
        lines();
        if (at(s)) return true;
        cursor = pos;
        return false;
    }
    private void endStatement() {
        if (!newline() && !at("}") && !eof()) throw trailing("语句之间需要换行");
        lines();
    }
    private String id() {
        lines();
        if (token().kind() != Kind.ID) throw error("需要英文标识符");
        if (RESERVED.contains(text())) throw error("保留字不能作为标识符");
        return advance().text();
    }
    private Name name() {
        lines();
        Token t = token();
        return new Name(id(), t.span());
    }
    private String path() {
        var name = new StringBuilder(id());
        while (accept(".")) name.append('.').append(id());
        return name.toString();
    }
    private Expr pathExpr() {
        Expr e = name();
        while (accept(".")) e = new Member(e, id(), join(e.span(), last().span()));
        return e;
    }
    private Span since(Token start) { return join(start.span(), last().span()); }
    private static Span join(Span a, Span b) {
        return new Span(a.file(), a.start(), b.end(), a.line(), a.column(), b.endLine(), b.endColumn());
    }
    private SyntaxError error(String message) {
        String found = eof() ? "文件末尾" : newline() ? "换行" : "'" + text() + "'";
        return new SyntaxError(token().span(), message + "，遇到" + found);
    }
    private SyntaxError trailing(String message) {
        if (at("as")) return error("数值转换须写在圆括号内，例如 (x as Int)");
        if (at("..")) return error("表达式中的范围须写 ..= 或 ..<，并指明终点");
        if (at("step")) return error("step 只能跟在范围之后");
        return error(message);
    }

    private Program program() {
        Token start = token();
        List<Import> imports = new ArrayList<>();
        List<Decl> decls = new ArrayList<>();
        need("module");
        String module = path();
        endStatement();
        while (at("import")) {
            Token t = advance();
            String path = path();
            String alias = accept("as") ? id() : null;
            imports.add(new Import(path, alias, since(t)));
            endStatement();
        }
        while (!eof()) {
            Decl decl = declaration();
            decls.add(decl);
            if (decl.kind().equals("type") || decl.kind().equals("implementation")) endStatement();
            else lines();
        }
        return new Program(module, List.copyOf(imports), List.copyOf(decls), join(start.span(), token().span()));
    }

    private Decl declaration() {
        Token start = token();
        boolean exported = accept("pub");
        lines();
        switch (text()) {
            case "structure", "redstone", "component", "machine", "environment", "testbench",
                 "fn", "type", "record", "enum", "impl" -> {}
            default -> throw error("需要体、函数或类型声明");
        }
        String kind = advance().text();
        String name = kind.equals("impl") ? path() : id();
        lines();
        List<Param> generics = List.of(), params = List.of();
        if (!kind.equals("impl") && !kind.equals("testbench") && !kind.equals("enum") && at("<")) {
            generics = generics();
            lines();
        }
        String result = null;
        Expr target = null, environment = null;
        List<Stmt> body = List.of();
        switch (kind) {
            case "type" -> {
                need("=");
                result = type();
            }
            case "record", "enum" -> params = fields(kind.equals("record"));
            case "impl" -> {
                need("for");
                result = path();
                // Earlier projects define a physical implementation inline; a registration has no body.
                if (follows("{")) body = body(compact);
                else kind = "implementation";
            }
            default -> {
                if (kind.equals("fn") || at("(")) params = params();
                if (kind.equals("fn")) {
                    need("->");
                    result = type();
                }
                if (kind.equals("testbench")) {
                    need("for");
                    target = postfix();
                    lines();
                    if (accept("in")) environment = postfix();
                    body = testBlock();
                } else body = body(compact && Set.of("machine","structure","redstone","component").contains(kind));
            }
        }
        return new Decl(kind, name, exported, generics, params, result, target, environment, body, since(start));
    }

    private List<Param> fields(boolean record) {
        need("{");
        lines();
        List<Param> params = new ArrayList<>();
        if (record) {
            while (!at("}")) {
                Token t = token();
                String name = id();
                need(":");
                params.add(new Param(name, type(), null, since(t)));
                endStatement();
            }
        } else {
            do {
                Name label = name();
                params.add(new Param(label.name(), null, null, label.span()));
                lines();
            } while (accept(","));
        }
        need("}");
        return List.copyOf(params);
    }

    private List<Param> generics() {
        angleDepth++;
        need("<");
        List<Param> params = new ArrayList<>();
        do {
            Token t = token();
            String name = id();
            String type = accept(":") ? type() : null;
            params.add(new Param(name, type, null, since(t)));
        } while (accept(","));
        angleDepth--;
        need(">");
        return List.copyOf(params);
    }

    private List<Param> params() {
        need("(");
        List<Param> params = new ArrayList<>();
        if (!at(")")) do {
            Token t = token();
            String name = id();
            need(":");
            String type = type();
            Expr value = accept("=") ? expr() : null;
            params.add(new Param(name, type, value, since(t)));
        } while (accept(","));
        need(")");
        return List.copyOf(params);
    }

    private String type() {
        lines();
        int start = cursor;
        if (at("readonly")) {
            advance();
            lines();
            if (token().kind() != Kind.ID && !at("(")) cursor = start;
        }
        if (accept("(")) {
            type();
            need(",");
            do type(); while (accept(","));
            need(")");
        } else {
            path();
            if (at("<")) typeArgs();
        }
        if (accept("[")) {
            bound();
            if (!accept("..")) {
                if (!accept("..=") && !accept("..<")) throw error("类型范围需要 ..、..= 或 ..<");
                bound();
            }
            need("]");
        }
        return compact(start);
    }

    private void bound() {
        if (accept("(")) {
            expr();
            need(")");
        } else {
            accept("-");
            if (token().kind() == Kind.NUMBER) advance();
            else path();
        }
    }

    private String compact(int start) {
        StringBuilder out = new StringBuilder();
        Token previous = null;
        for (int i=start; i<cursor; i++) {
            Token t = tokens.get(i);
            if (t.kind() == Kind.NEWLINE) continue;
            if (previous != null && needsSeparator(previous, t)) out.append(' ');
            out.append(t.text());
            previous = t;
        }
        return out.toString();
    }

    private static boolean needsSeparator(Token a, Token b) {
        if (a.text().equals("readonly") && b.text().equals("(")) return true;
        if (adjacent(a, b)) return false;
        if (a.text().equals("-") || a.text().equals("+")) return axis(b.text());
        return (a.kind() == Kind.ID || a.kind() == Kind.NUMBER) && (b.kind() == Kind.ID || b.kind() == Kind.NUMBER);
    }

    private List<String> typeArgs() {
        angleDepth++;
        need("<");
        List<String> args = new ArrayList<>();
        do {
            int start = cursor;
            if (token().kind() == Kind.NUMBER) {
                Literal number = number();
                if (number.unit().isEmpty() && number.kind().equals("float"))
                    throw new SyntaxError(number.span(), "泛型常量实参需要整数、量值或括起的表达式");
            } else if (at("(")) parenthesizedTypeArg();
            else type();
            args.add(compact(start));
        } while (accept(","));
        angleDepth--;
        need(">");
        return List.copyOf(args);
    }

    private void parenthesizedTypeArg() {
        // A tuple type and a constant expression may both contain nested generic lists and commas.
        int start = cursor, depth = angleDepth;
        try {
            type();
            return;
        } catch (SyntaxError ignore) {
            cursor = start;
            angleDepth = depth;
        }
        need("(");
        expr();
        need(")");
    }

    private List<Stmt> body() {
        return body(false);
    }

    private List<Stmt> body(boolean cells) {
        need("{");
        List<Stmt> result = statements(true,false,cells);
        need("}");
        return result;
    }

    private List<Stmt> statements(boolean braced) {
        return statements(braced,false);
    }

    private List<Stmt> statements(boolean braced,boolean blockProperties) {
        return statements(braced,blockProperties,false);
    }

    private List<Stmt> statements(boolean braced,boolean blockProperties,boolean cells) {
        List<Stmt> result = new ArrayList<>();
        CellRuns runs = cells ? new CellRuns(source,result) : null;
        lines();
        while (!eof() && !(braced && at("}"))) {
            Stmt stmt;
            if(blockProperties && at("type") && nextIs("=")) {
                Token key=advance();
                need("=");
                stmt=new Assign(new Name(key.text(),key.span()),expr(),since(key));
            } else stmt = statement(!braced);
            if (runs==null) result.add(stmt);
            else runs.add(stmt);
            if (stmt instanceof If || stmt instanceof For || stmt instanceof Cases || stmt instanceof Part ||
                    stmt instanceof Place p && p.mode().equals("parts") ||
                    stmt instanceof Block b && !Set.of("player", "readonly", "policy", "weighted", "pareto").contains(b.kind())) lines();
            else endStatement();
            if (compact) tokens.discardBefore(cursor-1);
        }
        if (runs!=null) runs.finish();
        return List.copyOf(result);
    }

    private Stmt statement(boolean fragment) {
        Token t = token();
        if (t.kind() == Kind.ID && !RESERVED.contains(text()) && (nextIs("=") || nextIs(".") || nextIs("["))) {
            Expr target = writeTarget();
            if (target != null) return policy(new Assign(target, expr(), since(t)));
            if (nextIs(".")) return effect();
        }
        switch (text()) {
            case "default", "anchor" -> {
                boolean isDefault = accept("default");
                need("anchor");
                String name = id();
                need("=");
                return new Anchor(name, isDefault, expr(), since(t));
            }
            case "place" -> { return place(); }
            case "readonly", "input", "output", "inout" -> {
                boolean readonly = accept("readonly");
                lines();
                Token direction = token();
                if (!accept("input") && !accept("output") && !accept("inout"))
                    throw error("需要 input、output 或 inout 端口声明");
                String name = id();
                need(":");
                String type = type();
                Expr at = accept("at") ? expr() : null;
                if (at==null && at("face")) throw error("端口指定 face 前需要 at 位置");
                Expr face = accept("face") ? expr() : null;
                Port port = new Port(direction.text(), name, type, at, face, since(direction));
                return readonly ? new Block("readonly", null, List.of(port), since(t)) : port;
            }
            case "expose" -> {
                advance();
                Expr target = target();
                need("as");
                return new Expose(target, id(), since(t));
            }
            case "generate", "logic" -> {
                String kind = advance().text();
                return new Block(kind, null, body(), since(t));
            }
            case "inventory", "patch" -> {
                String kind = advance().text();
                Expr holder=target();
                need("{");
                var fields=statements(true,kind.equals("patch"));
                need("}");
                return new Block(kind, holder, fields, since(t));
            }
            case "on", "timing" -> {
                if (accept("timing")) need("on");
                else advance();
                need("rising");
                Token rising = last();
                need("(");
                Expr clock = target();
                need(")");
                Call edge = new Call(new Name("rising", rising.span()),
                        List.of(new Arg(null, clock, clock.span())), since(rising));
                return new Block(t.text(), edge, body(), since(t));
            }
            case "requires" -> {
                advance();
                need("environment");
                need("{");
                lines();
                List<Stmt> requirements = new ArrayList<>();
                while (!at("}")) {
                    Token start = token();
                    requirements.add(new Command("expr", null, List.of(expr()), since(start)));
                    endStatement();
                }
                need("}");
                return new Block("requires", null, List.copyOf(requirements), since(t));
            }
            case "part" -> {
                advance();
                String name = id();
                need("in");
                return new Part(name, expr(), body(), since(t));
            }
            case "drive" -> {
                advance();
                Expr target = target();
                need("=");
                return new Drive(target, expr(), since(t));
            }
            case "wait" -> {
                advance();
                return new Wait(expr(), since(t));
            }
            case "expect" -> {
                advance();
                lines();
                if (at("all") && blockAhead()) {
                    advance();
                    need("{");
                    lines();
                    List<Stmt> checks = new ArrayList<>();
                    do {
                        checks.add(check(token()));
                        endStatement();
                    } while (!at("}"));
                    need("}");
                    return new Block("expectAll", null, List.copyOf(checks), since(t));
                }
                return check(t);
            }
            case "return" -> {
                advance();
                return new Return(expr(), since(t));
            }
            case "let", "const", "var", "state", "entity" -> {
                String kind = advance().text();
                String name = id();
                lines();
                String type = null;
                if (kind.equals("state") || !kind.equals("entity") && at(":")) {
                    need(":");
                    type = type();
                }
                need("=");
                return new Binding(kind, name, type, expr(), since(t));
            }
            case "bind" -> {
                advance();
                need("signal");
                String name = id();
                need(":");
                String type = type();
                need("to");
                return new Binding("bind", name, type, target(), since(t));
            }
            case "for" -> {
                advance();
                String name = id();
                need("in");
                return new For(name, expr(), body(), since(t));
            }
            case "if" -> {
                advance();
                Expr test = expr();
                List<Stmt> yes = body(), no = List.of();
                if (follows("else")) {
                    advance();
                    no = body();
                }
                return new If(test, yes, no, since(t));
            }
            case "connect" -> {
                advance();
                Expr from = target();
                need("->");
                Expr to = target();
                lines();
                Expr using = null;
                if (!accept("auto")) {
                    need("using");
                    Token connector = token();
                    using = pathExpr();
                    if(accept("("))using = new Call(using,args(),since(connector));
                }
                return new Connect(from, to, using, since(t));
            }
            case "set", "override" -> {
                String op = advance().text();
                if (op.equals("set") && accept("(")) {
                    Expr target = target();
                    need(",");
                    Expr value = expr();
                    need(")");
                    return policy(new Assign(target, value, since(t)));
                }
                Expr target = target();
                need("=");
                Expr value = expr();
                return policy(op.equals("set") ? new Assign(target, value, since(t)) : command(t, null, target, value));
            }
            case "fill", "replace" -> {
                String kind = advance().text();
                Expr first = expr();
                need("with");
                Expr second = expr();
                if (kind.equals("fill")) return policy(command(t, null, first, second));
                need("in");
                return policy(command(t, null, first, second, expr()));
            }
            case "wire" -> {
                advance();
                String name = id();
                need("on");
                Expr base = target();
                need("via");
                Expr path = expr();
                if (at("fixed")) return command(t, name, base, path, name());
                return command(t, name, base, path);
            }
            case "player" -> {
                advance();
                Name player = name();
                var fields=new ArrayList<Arg>();
                if(at("at")) {
                    advance();
                    var pos=expr();
                    fields.add(new Arg("at",pos,pos.span()));
                }
                if(at("mode")) {
                    advance();
                    var mode=name();
                    fields.add(new Arg("mode",mode,mode.span()));
                }
                if(fields.isEmpty() && !at("{"))need("at");
                Call spec=new Call(player,List.copyOf(fields),since(t));
                if(!at("{"))return fields.size()==2?command(t,player.name(),fields.getFirst().value(),fields.getLast().value())
                        :command(t,player.name(),spec);
                return new Block("player", spec, body(), since(t));
            }
            case "inject" -> {
                advance();
                Expr value = expr();
                need("into");
                Expr destination = target();
                need("as");
                return command(t, id(), value, destination);
            }
            case "observe" -> {
                advance();
                Expr value = expr();
                need("as");
                return command(t, id(), value);
            }
            case "prefer" -> { return goal(); }
            case "require", "report" -> {
                advance();
                return command(t, null, expr());
            }
            case "clear", "reserve" -> {
                advance();
                return policy(command(t, null, expr()));
            }
            case "use" -> {
                advance();
                return command(t, null, postfix());
            }
            case "setup", "timeline", "teardown" -> {
                if (fragment && blockAhead()) return phase(text());
                return effect();
            }
            case "cases" -> {
                if (fragment) return cases();
                return effect();
            }
            default -> { return effect(); }
        }
    }

    private boolean blockAhead() {
        int i = cursor+1;
        while (tokens.get(i).kind() == Kind.NEWLINE) i++;
        return tokens.get(i).text().equals("{");
    }

    private Stmt effect() {
        Token start = token();
        Expr invocation = postfix();
        if (!(invocation instanceof Call)) throw error("语句需要可写的赋值目标或以调用结束");
        return new Command("expr", null, List.of(invocation), since(start));
    }

    private Expr writeTarget() {
        int start = cursor, depth = angleDepth;
        try {
            Expr candidate = target();
            if (accept("=")) return candidate;
        } catch (SyntaxError ignore) {
            // A contextual command can instead be followed by an expression, e.g. report [].
        }
        cursor = start;
        angleDepth = depth;
        return null;
    }

    private Expr target() {
        Expr value = name();
        while (true) {
            if (accept(".")) {
                String member = id();
                if (member.equals("at") && accept("(")) {
                    Expr coordinate = expr();
                    need(")");
                    value = new Index(value, List.of(coordinate), join(value.span(), last().span()));
                } else value = new Member(value, member, join(value.span(), last().span()));
            } else if (accept("[")) {
                value = new Index(value, elements("]"), join(value.span(), last().span()));
            } else return value;
        }
    }

    private Stmt policy(Stmt write) {
        if (!accept("policy")) return write;
        lines();
        if (!at("strict") && !at("sameOnly") && !at("replace")) throw error("需要 strict、sameOnly 或 replace 写入策略");
        Name policy = name();
        return new Block("policy", policy, List.of(write), join(write.span(), policy.span()));
    }

    private Command command(Token t, String name, Expr... args) {
        return new Command(t.text(), name, List.of(args), since(t));
    }

    private Stmt goal() {
        Token start = advance();
        lines();
        if (!at("weighted") && !at("pareto")) return objective(start, false);
        String mode = advance().text();
        need("{");
        lines();
        List<Stmt> goals = new ArrayList<>();
        do {
            goals.add(objective(token(), mode.equals("weighted")));
            endStatement();
        } while (!at("}"));
        need("}");
        return new Block(mode, null, List.copyOf(goals), since(start));
    }

    private Command objective(Token t, boolean weighted) {
        if (!at("minimize") && !at("maximize")) throw error("需要 minimize 或 maximize");
        String direction = advance().text();
        String name = t.text().equals("prefer") ? direction : null;
        Expr goal = expr();
        if (!weighted) return command(t, name, goal);
        need("weight");
        Expr weight = expr();
        need("scale");
        return command(t, name, goal, weight, expr());
    }

    private List<Stmt> testBlock() {
        need("{");
        lines();
        List<Stmt> items = at("cases") ? List.of(cases()) : phases();
        need("}");
        return items;
    }

    private Cases cases() {
        Token t = advance();
        need("(");
        List<String> names = names();
        need(")");
        need("in");
        Expr rows = expr();
        need("{");
        List<Stmt> body = phases();
        need("}");
        return new Cases(names, rows, body, since(t));
    }

    private List<Stmt> phases() {
        List<Stmt> phases = new ArrayList<>();
        lines();
        if (at("setup")) phases.add(phase("setup"));
        phases.add(phase("timeline"));
        if (at("teardown")) phases.add(phase("teardown"));
        return List.copyOf(phases);
    }

    private Block phase(String kind) {
        Token t = token();
        need(kind);
        Block result = new Block(kind, null, body(), since(t));
        lines();
        return result;
    }

    private Expect check(Token start) {
        String mode = at("always") || at("eventually") ? advance().text() : "instant";
        Expr condition = expr();
        Expr duration = null;
        if (!mode.equals("instant")) {
            need(mode.equals("always") ? "for" : "within");
            duration = expr();
        }
        return new Expect(mode, condition, duration, since(start));
    }

    private Place place() {
        Token t = advance();
        Expr instance = postfix();
        lines();
        String alias = accept("as") ? id() : null;
        lines();
        var options = new LinkedHashMap<String, Expr>();
        if (accept("using")) options.put("using", pathExpr());
        lines();
        if (at("parts")) {
            Token start = advance();
            need("{");
            lines();
            List<Expr> mappings = new ArrayList<>();
            do {
                mappings.add(mapping());
                endStatement();
            } while (!at("}"));
            need("}");
            options.put("parts", new ArrayLiteral(List.copyOf(mappings), since(start)));
            return new Place(instance, alias, null, "parts", Collections.unmodifiableMap(options), since(t));
        }
        if (accept("anchor")) options.put("anchor", name());
        lines();
        Expr at = null;
        String mode = "fixed";
        if (at("at") || at("relative")) {
            if (accept("relative")) {
                need("to");
                options.put("relative", target());
            }
            need("at");
            at = expr();
            pose(options);
            if (accept("flexible")) {
                mode = "flexible";
                need("within");
                options.put("within", expr());
                if (accept("allow")) {
                    need("rotations");
                    options.put("rotations", expr());
                }
            } else accept("fixed");
        } else {
            if (accept("dock")) {
                Name local = name();
                need("to");
                Expr remote = target();
                options.put("dock", new Tuple(List.of(remote, local), join(local.span(), remote.span())));
            } else {
                mode = "auto";
                if (accept("in")) options.put("in", expr());
                else if (!accept("auto")) throw error("需要放置位置 at、relative to、dock、in、auto 或 parts");
            }
            pose(options);
        }
        return new Place(instance, alias, at, mode, Collections.unmodifiableMap(options), since(t));
    }

    // Keep mappings ordered, including duplicate source names, for diagnostics during assembly.
    private Expr mapping() {
        Token start = token();
        Name source = name();
        lines();
        if (!at("as") && !at("into")) throw error("分区映射需要 as 或 into");
        Name kind = name();
        Name destination = name();
        List<Arg> args = new ArrayList<>();
        args.add(new Arg(null, source, source.span()));
        args.add(new Arg(null, destination, destination.span()));
        if (kind.name().equals("into")) {
            var options = new LinkedHashMap<String, Expr>();
            lines();
            if (accept("anchor")) options.put("anchor", name());
            need("at");
            options.put("at", expr());
            pose(options);
            options.forEach((key, value) -> args.add(new Arg(key, value, value.span())));
        }
        return new Call(kind, List.copyOf(args), since(start));
    }

    private void pose(Map<String, Expr> options) {
        if (accept("up")) options.put("up", direction());
        if (accept("forward")) options.put("forward", direction());
        if (accept("mirror")) {
            lines();
            if (!axis(text())) throw error("镜像轴需要 X、Y 或 Z");
            options.put("mirror", name());
        }
    }

    private static boolean axis(String text) { return text.equals("X") || text.equals("Y") || text.equals("Z"); }

    private boolean isDirection() {
        if (!at("+") && !at("-")) return false;
        Token next = tokens.get(cursor+1);
        return adjacent(token(), next) && axis(next.text());
    }

    private Literal direction() {
        lines();
        if (!isDirection()) throw error("需要方向 +X、-X、+Y、-Y、+Z 或 -Z");
        Token sign = advance();
        return new Literal("direction", sign.text() + advance().text(), "", since(sign));
    }

    private Expr expr() { return expression(1); }

    private static int precedence(String op) {
        return switch (op) {
            case "?" -> 1;
            case "||" -> 2;
            case "&&" -> 3;
            case "==", "!=", "<", "<=", ">", ">=" -> 4;
            case "..<", "..=" -> 5;
            case "|" -> 6;
            case "^" -> 7;
            case "&" -> 8;
            case "<<", ">>" -> 9;
            case "+", "-" -> 10;
            case "*", "/", "div", "%" -> 11;
            case "**" -> 12;
            default -> -1;
        };
    }

    private Expr expression(int minimum) {
        lines();
        Token start = token();
        Expr left;
        if (!isDirection() && (at("+") || at("-") || at("~") || at("!"))) {
            String op = advance().text();
            left = new Unary(op, expression(12), since(start));
        } else left = postfix();
        boolean compared = false, ranged = false;
        for (;;) {
            String op = text();
            boolean paired = at(">") && (nextIs(">") || nextIs("=")) && adjacent(token(), tokens.get(cursor+1));
            if (paired) op += tokens.get(cursor+1).text();
            int level = precedence(op);
            if (level < minimum) return left;
            if (level == 4) {
                if (compared) throw error("连续比较需要拆开");
                compared = true;
            }
            if (level == 5) {
                if (ranged) throw error("范围不能连续书写");
                ranged = true;
            }
            advance();
            if (paired) advance();
            if (op.equals("?")) {
                Expr yes = expr();
                need(":");
                left = new Conditional(left, yes, expr(), since(start));
            } else {
                Expr right = expression(op.equals("**") ? level : level+1);
                left = new Binary(op, left, right, since(start));
                if (level == 5 && accept("step"))
                    left = new Binary("step", left, expression(level+1), since(start));
            }
        }
    }

    private Expr postfix() {
        lines();
        Token start = token();
        Expr value = primary();
        for (;;) {
            if (accept(".")) {
                value = new Member(value, id(), since(start));
            } else if (accept("[")) {
                value = new Index(value, elements("]"), since(start));
            } else if (accept("(")) {
                List<Arg> args = args(value instanceof Name field &&
                        Set.of("block","blockState","blockEntity","fluid").contains(field.name()));
                if (value instanceof Member m && m.name().equals("at") && args.size() == 1
                        && args.getFirst().name() == null && !(args.getFirst().value() instanceof Lambda))
                    value = new Index(m.target(), List.of(args.getFirst().value()), since(start));
                else value = new Call(value, args, since(start));
            } else if (at("<") && last().kind() == Kind.ID && adjacent(last(), token())
                    && (value instanceof Name || value instanceof Member)) {
                List<String> types = callTypeArgs();
                if (types == null) return value;
                value = new Generic(value, types, since(start));
            } else return value;
        }
    }

    private List<String> callTypeArgs() {
        int start = cursor, depth = angleDepth;
        try {
            List<String> args = typeArgs();
            if (at("(") && adjacent(last(), token())) return args;
        } catch (SyntaxError ignore) {
            // A name next to '<' may start a comparison. Only a complete, adjacent call disambiguates.
        }
        cursor = start;
        angleDepth = depth;
        return null;
    }

    private List<Arg> args() { return args(false); }

    private List<Arg> args(boolean blockProperties) {
        List<Arg> args = new ArrayList<>();
        Set<String> named = new HashSet<>();
        if (!at(")")) do {
            Token start = token();
            String name = null;
            if (token().kind() == Kind.ID && nextIs("=")) {
                name = blockProperties && at("type") ? advance().text() : id();
                if (!named.add(name)) throw new SyntaxError(start.span(), "重复的具名实参 " + name);
                need("=");
            } else if (!named.isEmpty()) throw error("位置参数须在具名参数之前");
            args.add(new Arg(name, argument(), since(start)));
        } while (accept(","));
        need(")");
        return List.copyOf(args);
    }

    private Expr argument() {
        Token start = token();
        if (token().kind() == Kind.ID && nextIs("=>")) {
            String name = id();
            need("=>");
            return new Lambda(List.of(name), expr(), since(start));
        }
        if (at("(") && lambdaAhead()) {
            advance();
            List<String> names = names();
            need(")");
            need("=>");
            return new Lambda(names, expr(), since(start));
        }
        return expr();
    }

    private boolean lambdaAhead() {
        int pos = cursor+1;
        while (tokens.get(pos).kind() == Kind.ID || tokens.get(pos).text().equals(",")) pos++;
        return tokens.get(pos).text().equals(")") && tokens.get(pos+1).text().equals("=>");
    }

    private List<String> names() {
        List<String> names = new ArrayList<>();
        do names.add(id()); while (accept(","));
        return List.copyOf(names);
    }

    private List<Expr> elements(String end) {
        List<Expr> values = new ArrayList<>();
        do values.add(expr()); while (accept(","));
        need(end);
        return List.copyOf(values);
    }

    private Expr primary() {
        Token t = token();
        if (isDirection()) return direction();
        if (accept("(")) {
            Expr first = expr();
            if (accept("as")) {
                String type = type();
                need(")");
                return new Cast(first, type, since(t));
            }
            if (accept(")")) return first;
            need(",");
            List<Expr> values = new ArrayList<>();
            values.add(first);
            values.addAll(elements(")"));
            return new Tuple(List.copyOf(values), since(t));
        }
        if (accept("[")) return new ArrayLiteral(accept("]") ? List.of() : elements("]"), since(t));
        if (accept("match")) return match(t);
        switch (t.kind()) {
            case ID -> {
                if (accept("true") || accept("false")) return new Literal("bool", t.text(), "", t.span());
                return name();
            }
            case NUMBER -> { return number(); }
            case STRING, CHAR -> {
                String value = Lexer.decode(advance().text(), t.span());
                return new Literal(t.kind() == Kind.CHAR ? "char" : "string", value, "", t.span());
            }
            default -> throw error("需要表达式");
        }
    }

    private Match match(Token t) {
        Expr subject = expr();
        need("{");
        lines();
        List<Arm> arms = new ArrayList<>();
        do {
            lines();
            Token start = token();
            Expr key = pathExpr();
            lines();
            if (accept("(")) {
                List<Arg> params = new ArrayList<>();
                do {
                    Name parameter = name();
                    params.add(new Arg(null, parameter, parameter.span()));
                } while (accept(","));
                need(")");
                key = new Call(key, List.copyOf(params), since(start));
            }
            need("=>");
            arms.add(new Arm(key, expr(), since(start)));
            lines();
        } while (accept(","));
        need("}");
        return new Match(subject, List.copyOf(arms), since(t));
    }

    private Literal number() {
        Token t = advance();
        var matcher = NUMBER.matcher(t.text());
        if (!matcher.matches()) throw new SyntaxError(t.span(), "数字格式错误");
        String text = matcher.group(1);
        boolean decimal = text.contains(".") || text.contains("e") || text.contains("E");
        return new Literal(decimal ? "float" : "int", text, matcher.group(2), t.span());
    }
}
