package dev.rsl.lang;

import dev.rsl.core.Blueprint.Source;

public final class SyntaxError extends IllegalArgumentException {
    @java.io.Serial private static final long serialVersionUID = 1L;
    private final Ast.Span span;
    private final String code;
    private String stage="frontend";
    private Source argumentSource;
    private String effectiveValue,instance;
    public SyntaxError(Ast.Span span, String message) {
        super(span.location() + ": " + message);
        this.span = span;
        String token=message==null?"":message.split("[:\\s]",2)[0];
        code=token.matches("[A-Z][A-Z_0-9]+")?token:"SOURCE_ERROR";
    }
    public Ast.Span span() { return span; }
    public String code() { return code; }
    public String stage() { return stage; }
    public Source argumentSource() { return argumentSource; }
    public String effectiveValue() { return effectiveValue; }
    public String instance() { return instance; }
    public SyntaxError withArgument(Source source,String value,String instance) {
        this.argumentSource=source;
        this.effectiveValue=value;
        this.instance=instance;
        return this;
    }
    public SyntaxError atStage(String stage) {
        if(this.stage.equals("frontend"))this.stage=stage;
        return this;
    }
}
