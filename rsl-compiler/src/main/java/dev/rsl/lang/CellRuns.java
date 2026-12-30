package dev.rsl.lang;

import dev.rsl.lang.Ast.*;
import java.util.List;

/** Compact already parsed statements, never text that might be part of another construct. */
final class CellRuns {
    private static final int MIN_ROWS=128, MAX_ROWS=512;
    private final String source;
    private final List<Stmt> body;
    private int first;

    CellRuns(String source,List<Stmt> body) {
        this.source=source;
        this.body=body;
    }

    void add(Stmt statement) {
        Span here=statement.span();
        boolean literal=statement instanceof Assign a && literal(a) && here.line()==here.endLine()
                && source.indexOf("/*",here.start(),here.end())<0;
        if(first<body.size()) {
            Span previous=body.getLast().span();
            if(!literal || here.line()!=previous.endLine()+1 || source.indexOf('/',previous.end(),here.start())>=0)
                finish();
        }
        body.add(statement);
        if(!literal)first=body.size();
        else if(body.size()-first==MAX_ROWS)finish();
    }

    void finish() {
        if(body.size()-first>=MIN_ROWS) {
            var from=body.get(first).span();
            var to=body.getLast().span();
            var span=new Span(from.file(),from.start(),to.end(),from.line(),from.column(),to.endLine(),to.endColumn());
            body.subList(first,body.size()).clear();
            body.add(new CellBatch(span.text(source),span));
        }
        first=body.size();
    }

    private static boolean integer(Expr e) {
        if(e instanceof Unary u && (u.op().equals("-") || u.op().equals("+")))e=u.value();
        return e instanceof Literal l && l.kind().equals("int") && l.unit().isEmpty();
    }
    private static boolean resource(Expr e) {
        return e instanceof Member m && m.target() instanceof Name n && n.name().equals("mc");
    }
    private static boolean literal(Assign a) {
        if(a.span().start()!=a.target().span().start()
                || !(a.target() instanceof Index i && i.target() instanceof Name n && n.name().equals("self"))
                || i.indices().size()!=3)return false;
        for(Expr x:i.indices())
            if(!integer(x) && !(x instanceof Binary b && b.op().equals("..=") && integer(b.left()) && integer(b.right())))
                return false;
        if(resource(a.value()))return true;
        if(!(a.value() instanceof Call c && c.callee() instanceof Name fn && fn.name().equals("block"))
                || c.args().isEmpty())return false;
        for(int k=0;k<c.args().size();k++) {
            Arg arg=c.args().get(k);
            if((k==0)!=(arg.name()==null))return false;
            if(k==0 && resource(arg.value()))continue;
            if(!(arg.value() instanceof Literal l && l.kind().equals("string")))return false;
        }
        return true;
    }
}
