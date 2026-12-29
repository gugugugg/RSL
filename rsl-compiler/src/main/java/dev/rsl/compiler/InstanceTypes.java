package dev.rsl.compiler;

import dev.rsl.lang.Ast.Decl;
import dev.rsl.lang.PublicParameters;
import java.util.List;

final class InstanceTypes {
    private InstanceTypes() {}

    static List<String> publicParameters(Sources sources,Decl body) {
        return PublicParameters.of(body,sources::visible);
    }
}
