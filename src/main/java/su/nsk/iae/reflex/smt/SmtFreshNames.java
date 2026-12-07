package su.nsk.iae.reflex.smt;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Structural, fail-closed handling of the SMT-LIB subset emitted by the renderer. */
final class SmtFreshNames {
    private SmtFreshNames() { }

    private record Node(int start, int end, String symbol, List<Node> children) { }

    private static final class Parser {
        final String text;
        int at;
        Parser(String text) { this.text = text; }
        void space() {
            while (at < text.length()) {
                if (Character.isWhitespace(text.charAt(at))) at++;
                else if (text.charAt(at) == ';') {
                    while (at < text.length() && text.charAt(at) != '\n') at++;
                } else break;
            }
        }
        List<Node> all() {
            List<Node> nodes = new ArrayList<>();
            space();
            while (at < text.length()) { nodes.add(node(0)); space(); }
            return nodes;
        }
        Node node(int depth) {
            if (depth > 512) throw new IllegalArgumentException("SMT nesting exceeds freshness parser limit");
            space();
            if (at == text.length()) throw new IllegalArgumentException("missing SMT term");
            int start = at;
            char c = text.charAt(at++);
            if (c == '(') {
                List<Node> children = new ArrayList<>();
                space();
                while (at < text.length() && text.charAt(at) != ')') {
                    children.add(node(depth + 1)); space();
                }
                if (at == text.length()) throw new IllegalArgumentException("unclosed SMT list");
                at++;
                return new Node(start, at, null, children);
            }
            if (c == ')') throw new IllegalArgumentException("unexpected SMT close parenthesis");
            if (c == '"' || c == '|') {
                StringBuilder value = new StringBuilder();
                while (at < text.length()) {
                    char next = text.charAt(at++);
                    if (next == c) {
                        if (c == '"' && at < text.length() && text.charAt(at) == '"') {
                            value.append('"'); at++; continue;
                        }
                        return new Node(start, at, c == '|' ? value.toString() : null, null);
                    }
                    // Backslashes cannot occur in an SMT-LIB quoted symbol (not C escapes).
                    if (c == '|' && next == '\\') throw new IllegalArgumentException("backslash in quoted SMT symbol");
                    value.append(next);
                }
                throw new IllegalArgumentException("unclosed SMT quoted token");
            }
            while (at < text.length() && !Character.isWhitespace(text.charAt(at))
                    && "();".indexOf(text.charAt(at)) < 0) at++;
            String token = text.substring(start, at);
            if (token.indexOf('|') >= 0 || token.indexOf('"') >= 0 || token.indexOf('\\') >= 0)
                throw new IllegalArgumentException("unsupported SMT token");
            return new Node(start, at, token, null);
        }
    }

    private static void collect(Node node, List<String> symbols) {
        if (node.symbol != null) symbols.add(node.symbol);
        if (node.children != null) for (Node child : node.children) collect(child, symbols);
    }

    static List<String> symbols(String script) {
        List<String> result = new ArrayList<>();
        for (Node node : new Parser(script).all()) collect(node, result);
        return result;
    }

    private static List<Node> list(Node node, String head, int size) {
        if (node.children == null || node.children.size() != size
                || !head.equals(node.children.get(0).symbol))
            throw new IllegalArgumentException("unexpected assignment assertion structure");
        return node.children;
    }

    /** Only a top-level equality's setVarVal value; no surrounding quantifier/let can capture it. */
    static String replaceValue(String command, String value) {
        List<Node> roots = new Parser(command).all();
        if (roots.size() != 1) throw new IllegalArgumentException("expected one assignment assertion");
        var assertion = list(roots.get(0), "assert", 2);
        var annotated = list(assertion.get(1), "!", 4);
        if (!":named".equals(annotated.get(2).symbol)) throw new IllegalArgumentException("unnamed assignment");
        var equality = list(annotated.get(1), "=", 3);
        var write = list(equality.get(2), "setVarVal", 5);
        Node rhs = write.get(4);
        return command.substring(0, rhs.start) + value + command.substring(rhs.end);
    }

    /** Reserve even local/sort/attribute symbols: conservative across SMT namespaces. */
    static List<String> allocate(String finalSkeleton, List<String> preferred) {
        Set<String> used = new HashSet<>(symbols(finalSkeleton));
        List<String> result = new ArrayList<>();
        for (String base : preferred) {
            if (!base.matches("[a-zA-Z_][a-zA-Z_0-9]*"))
                throw new IllegalArgumentException("unsupported preferred fresh symbol");
            String name = base;
            for (int suffix = 1; !used.add(name); suffix++) {
                if (suffix == Integer.MAX_VALUE) throw new IllegalArgumentException("fresh symbol space exhausted");
                name = base + "_" + suffix;
            }
            result.add(name);
        }
        return List.copyOf(result);
    }

    static void validate(String skeleton, String script, List<String> names) {
        Set<String> occupied = new HashSet<>(symbols(skeleton));
        List<String> finalSymbols = symbols(script);
        Set<String> unique = new HashSet<>();
        for (String name : names) {
            if (!unique.add(name) || occupied.contains(name)
                    || finalSymbols.stream().filter(name::equals).count() != 2)
                throw new IllegalArgumentException("final fresh symbol validation failed");
        }
    }
}
