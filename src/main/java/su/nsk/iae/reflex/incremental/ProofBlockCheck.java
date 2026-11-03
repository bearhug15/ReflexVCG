package su.nsk.iae.reflex.incremental;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Refuses a proof block that runs ML.
 *
 * <p>The check that a part is proved runs in a theory importing the condition's, and inherits
 * its ML environment: a block that redefined {@code Thm_Deps} or {@code aconv} there could
 * make the check say anything. Everything else a block can do is caught by the check itself -
 * a statement read differently, an axiom added, a {@code sorry} - so this is the one thing
 * refused by looking at the text. A block is scanned whole, comments aside: an ML command, an
 * ML antiquotation ({@code @{ML ...}}, {@code \<^ML>}), a method or attribute that takes ML,
 * or {@code code_reflect}, which compiles to ML. A proof that needs any of these is not one
 * the generator can vouch for.
 */
public final class ProofBlockCheck {

    private static final Set<String> RUNS_ML = Set.of(
            "setup", "local_setup", "declaration", "syntax_declaration", "attribute_setup", "method_setup",
            "simproc_setup", "oracle", "tactic", "raw_tactic", "code_reflect", "parse_translation",
            "parse_ast_translation", "print_translation", "print_ast_translation", "typed_print_translation");
    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9_']+");

    private ProofBlockCheck() {
    }

    /** The first word in a proof that runs ML, if there is one. */
    public static Optional<String> runsMl(String proof) {
        if (proof == null) {
            return Optional.empty();
        }
        Matcher word = WORD.matcher(Canonical.withoutComments(proof));
        while (word.find()) {
            String w = word.group();
            if (w.startsWith("ML") || w.startsWith("SML") || RUNS_ML.contains(w)) {
                return Optional.of(w);
            }
        }
        return Optional.empty();
    }
}
