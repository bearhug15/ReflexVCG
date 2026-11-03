package su.nsk.iae.reflex.incremental;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Isabelle text reduced to what it means: comments gone, and the states the annotation
 * translator binds renumbered from one.
 *
 * <p>Those bound names come from a counter that runs across the whole program, so one more
 * annotation anywhere renumbers every formula translated after it without changing what any
 * of them says. Comments carry notes - the line an annotation was written on - that move
 * with every edit above them. Neither belongs in a fingerprint; nothing else is touched,
 * since a normalisation that made two different statements look alike would let a proof of
 * one pass for the other.
 */
public final class Canonical {

    /** The names {@code AnnTranslator} gives the states it binds. */
    private static final Pattern BOUND_STATE = Pattern.compile("\\bsa\\d+\\b");

    private Canonical() {
    }

    public static String of(String text) {
        return withCanonicalBoundNames(withoutComments(text));
    }

    /** The text with its bound state names renumbered, in the order they first appear. */
    public static String withCanonicalBoundNames(String text) {
        Map<String, String> renamed = new LinkedHashMap<>();
        Matcher matcher = BOUND_STATE.matcher(text);
        StringBuilder canonical = new StringBuilder();
        while (matcher.find()) {
            String name = renamed.computeIfAbsent(matcher.group(), n -> "sa" + (renamed.size() + 1));
            matcher.appendReplacement(canonical, name);
        }
        matcher.appendTail(canonical);
        return canonical.toString();
    }

    /**
     * The text without its {@code (* ... *)} comments, which nest in Isabelle, and without
     * the blank lines they leave. Comments inside strings do not occur in what the generator
     * writes.
     */
    public static String withoutComments(String text) {
        StringBuilder kept = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.startsWith("(*", i)) {
                depth++;
                i++;
            } else if (depth > 0 && text.startsWith("*)", i)) {
                depth--;
                i++;
            } else if (depth == 0) {
                kept.append(text.charAt(i));
            }
        }
        StringBuilder lines = new StringBuilder();
        for (String line : kept.toString().split("\n", -1)) {
            if (!line.isBlank()) {
                lines.append(line.stripTrailing()).append('\n');
            }
        }
        return lines.toString();
    }
}
