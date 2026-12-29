package dev.rsl.core;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** Type spellings are retained in the AST. Parenthesized constants can contain shifts and calls. */
public final class TypeText {
    private TypeText() {}

    public static String writable(String type) {
        return type.startsWith("readonly ") ? type.substring(9) : type;
    }

    public static String base(String type) {
        type = writable(type);
        if (type.startsWith("(")) return "Tuple";
        int generic = type.indexOf('<'), range = type.indexOf('[');
        int end = generic < 0 ? type.length() : generic;
        return type.substring(0, range < 0 ? end : Math.min(range, end));
    }

    public static List<String> args(String type) {
        type = writable(type);
        boolean tuple = type.startsWith("(");
        int open = tuple ? 0 : type.indexOf('<');
        if (open < 0 || !tuple && open!=base(type).length()) return List.of();
        char close = tuple ? ')' : '>';
        var parts = new ArrayList<String>();
        int start = open+1, angles = 0, parens = 0, brackets = 0;
        char quote = 0;
        for (int i=start;i<type.length();i++) {
            char c = type.charAt(i);
            if (quote!=0) {
                if (c=='\\') i++;
                else if (c==quote) quote=0;
                continue;
            }
            if (c=='"' || c=='\'') { quote=c; continue; }
            if (parens==0 && brackets==0 && angles==0 && (c==',' || c==close)) {
                parts.add(type.substring(start,i).strip());
                if (c==close) return List.copyOf(parts);
                start=i+1;
            } else if (c=='(') parens++;
            else if (c==')') parens--;
            else if (c=='[') brackets++;
            else if (c==']') brackets--;
            else if (parens==0 && brackets==0) {
                if (c=='<') angles++;
                if (c=='>') angles--;
            }
        }
        throw new IllegalArgumentException("未闭合的类型实参 " + type);
    }

    public static String compose(String base, List<String> args) {
        if (args.isEmpty()) return base;
        String body = String.join(",",args);
        return base.equals("Tuple") ? "("+body+")" : base+"<"+body+">";
    }

    /** Do not replace a field name, a string literal or part of a locked declaration identity. */
    public static String substitute(String text, Function<String,String> lookup) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i<text.length()) {
            int start=i;
            char c=text.charAt(i++);
            if (c=='"' || c=='\'') {
                while (i<text.length()) {
                    char ch=text.charAt(i++);
                    if (ch=='\\' && i<text.length()) i++;
                    else if (ch==c) break;
                }
            } else if (c=='$') {
                int end=text.indexOf('$',i);
                if (end>=0) i=end+1;
                while (i<text.length() && (part(text.charAt(i)) || text.charAt(i)=='.')) i++;
            } else if (part(c) && !Character.isDigit(c)) {
                while (i<text.length() && part(text.charAt(i))) i++;
                boolean member = start>0 && text.charAt(start-1)=='.' && (start<2 || text.charAt(start-2)!='.');
                if (!member && (start==0 || !part(text.charAt(start-1)))) {
                    String replacement = lookup.apply(text.substring(start,i));
                    if (replacement!=null) {
                        out.append(replacement);
                        continue;
                    }
                }
            }
            out.append(text,start,i);
        }
        return out.toString();
    }

    private static boolean part(char c) {
        return c=='_' || Character.isLetterOrDigit(c);
    }
}
