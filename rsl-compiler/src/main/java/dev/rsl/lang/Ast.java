package dev.rsl.lang;

import java.util.List;
import java.util.Map;

/** Parsed source. Optional expressions and names are null. Collections are never null. */
public final class Ast {
    private Ast() {}

    /** Zero-based, half-open UTF-16 offsets. Lines and columns start at one. */
    public record Span(String file, int start, int end, int line, int column, int endLine, int endColumn)
            implements java.io.Serializable {
        public String text(String source) { return source.substring(start, end); }
        public String location() { return file + ":" + line + ":" + column; }
    }
    public interface Node { Span span(); }
    public record Program(String module, List<Import> imports, List<Decl> declarations, Span span) implements Node {}
    public record Import(String path, String alias, Span span) implements Node {}
    public record Decl(String kind, String name, boolean exported, List<Param> generics, List<Param> params,
                       String returnType, Expr target, Expr environment, List<Stmt> body, Span span) implements Node {}
    public record Param(String name, String type, Expr defaultValue, Span span) implements Node {}

    public sealed interface Stmt extends Node {}
    public record Assign(Expr target, Expr value, Span span) implements Stmt {}
    /** A checked run of literal cell assignments in a physical declaration. Reparse only on demand. */
    public record CellBatch(String text, Span span) implements Stmt {
        public List<Assign> assignments() { return Parser.cellAssignments(text,span); }
    }
    public record Anchor(String name, boolean isDefault, Expr value, Span span) implements Stmt {}
    public record Place(Expr instance, String alias, Expr at, String mode, Map<String,Expr> options, Span span) implements Stmt {}
    public record Port(String direction, String name, String type, Expr at, Expr face, Span span) implements Stmt {}
    public record Expose(Expr target, String alias, Span span) implements Stmt {}
    public record Block(String kind, Expr subject, List<Stmt> body, Span span) implements Stmt {}
    public record Drive(Expr target, Expr value, Span span) implements Stmt {}
    public record Wait(Expr duration, Span span) implements Stmt {}
    public record Expect(String mode, Expr condition, Expr duration, Span span) implements Stmt {}
    public record Return(Expr value, Span span) implements Stmt {}
    public record Binding(String kind, String name, String type, Expr value, Span span) implements Stmt {}
    public record For(String name, Expr iterable, List<Stmt> body, Span span) implements Stmt {}
    public record If(Expr condition, List<Stmt> thenBody, List<Stmt> elseBody, Span span) implements Stmt {}
    public record Cases(List<String> names, Expr rows, List<Stmt> body, Span span) implements Stmt {}
    public record Part(String name, Expr dimension, List<Stmt> body, Span span) implements Stmt {}
    public record Connect(Expr from, Expr to, Expr using, Span span) implements Stmt {}
    public record Command(String kind, String name, List<Expr> args, Span span) implements Stmt {}

    public sealed interface Expr extends Node {}
    public record Name(String name, Span span) implements Expr {}
    /** kind = int, float, bool, string, char or direction. Text is decoded. Missing unit is the empty string. */
    public record Literal(String kind, String text, String unit, Span span) implements Expr {}
    public record Unary(String op, Expr value, Span span) implements Expr {}
    public record Binary(String op, Expr left, Expr right, Span span) implements Expr {}
    public record Conditional(Expr condition, Expr ifTrue, Expr ifFalse, Span span) implements Expr {}
    public record Member(Expr target, String name, Span span) implements Expr {}
    public record Index(Expr target, List<Expr> indices, Span span) implements Expr {}
    public record Call(Expr callee, List<Arg> args, Span span) implements Expr {}
    public record Arg(String name, Expr value, Span span) implements Node {}
    public record Lambda(List<String> names, Expr body, Span span) implements Expr {}
    public record Tuple(List<Expr> items, Span span) implements Expr {}
    public record ArrayLiteral(List<Expr> items, Span span) implements Expr {}
    public record Cast(Expr value, String type, Span span) implements Expr {}
    public record Generic(Expr target, List<String> types, Span span) implements Expr {}
    public record Match(Expr subject, List<Arm> arms, Span span) implements Expr {}
    public record Arm(Expr pattern, Expr value, Span span) implements Node {}
}
