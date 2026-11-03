package su.nsk.iae.reflex.incremental;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which of the generator's definitions a proof can see the inside of.
 *
 * <p>The requirements, the invariant, the constants and the loop and extra invariants are
 * Isabelle {@code definition}s, and a definition's equation is no simplification rule: a
 * proof can use what a requirement says only through {@code req_3_def}, or a collection
 * holding it, named in the proof's text. A proof naming none of them treats the
 * requirement as an uninterpreted predicate, and stays a proof whatever the requirement
 * is changed to. So whether a proof written for a part still fits once a definition
 * changes is decided by the definitions it names, not by every definition its statement
 * mentions.
 *
 * <p>The exceptions are counted as using everything: functions defined by {@code fun},
 * whose equations are simplification rules and so always in use, and methods that
 * evaluate through code equations ({@code eval}, {@code code_simp}, {@code normalization},
 * {@code nbe}), which unfold any definition without naming it. This decides only where a
 * proof is put; whether it is a proof is decided by Isabelle.
 */
public final class ProofDependencies {

    /** Every definition, which a proof is taken to depend on when it cannot be told. */
    public static final Set<String> ALL = Set.of("*");

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z_][A-Za-z0-9_'.]*");
    private static final Set<String> EVALUATING = Set.of("eval", "code_simp", "normalization", "nbe", "value");

    private ProofDependencies() {
    }

    /**
     * The definitions a proof unfolds, by name, or {@link #ALL}.
     *
     * @param definitions every definition name the generator writes
     * @param collections what each fact collection it writes holds, {@code inv_defs} for one
     */
    public static Set<String> of(String proof, Set<String> definitions, Map<String, Set<String>> collections) {
        Set<String> used = new TreeSet<>();
        Matcher matcher = TOKEN.matcher(Canonical.withoutComments(proof));
        while (matcher.find()) {
            String token = matcher.group();
            // A qualified name, Requirements.req_0_def, is the same fact.
            String name = token.substring(token.lastIndexOf('.') + 1);
            if (EVALUATING.contains(name)) {
                return ALL;
            }
            if (collections.containsKey(name)) {
                used.addAll(collections.get(name));
            } else if (name.endsWith("_def") && definitions.contains(name.substring(0, name.length() - 4))) {
                used.add(name.substring(0, name.length() - 4));
            }
            // Any other fact - setVarVal_def, substate_refl - comes from the theories copied
            // unchanged or from Isabelle's own, which every proof depends on through the
            // fixed entry. Nothing a person writes can define more: the theories beside the
            // conditions are the generator's, and are written again on every run.
        }
        return used;
    }

    /**
     * Whether every definition a proof depends on is as it was.
     *
     * @param before      the definition hashes the proof's file recorded
     * @param now         the definition hashes now
     * @param transparent definitions every proof depends on: those whose equations are in use
     *                    without being named, and the fixed theories
     */
    public static boolean unchanged(Set<String> used, Map<String, String> before, Map<String, String> now,
                                    Set<String> transparent) {
        if (used == ALL) {
            return before.equals(now);
        }
        Set<String> checked = new TreeSet<>(used);
        checked.addAll(transparent);
        for (String name : checked) {
            // Absent from both is unchanged: a name the condition did not reach then and does
            // not reach now. Absent from one is a change.
            if (!java.util.Objects.equals(before.get(name), now.get(name))) {
                return false;
            }
        }
        return true;
    }
}
