package su.nsk.iae.reflex.vc;

import su.nsk.iae.reflex.term.Term;

import java.util.ArrayList;
import java.util.List;

/**
 * One verification condition: a chain of assumptions describing a single path through the
 * program, and the state the conclusion is stated about.
 *
 * <p>Held symbolically. Rendering to Isabelle happens in {@link IsabelleRenderer}, and
 * the same condition could be rendered for another prover without regenerating it - which
 * is also what lets annotations and extra invariants be folded in after generation.
 */
public final class VerificationCondition {

    /** What a condition is for, which decides how it is named and what it shows. */
    public enum Kind {
        /** One cycle preserves the invariant, or the program starts satisfying it. */
        MAIN,
        /** An `assume` has to be discharged before it may be relied on. */
        ASSUME,
        /** An `assert` states something that must hold where it is written. */
        ASSERT,
        /** A loop invariant holds on entry. */
        LOOP_ENTRY,
        /** A loop invariant survives one iteration. */
        LOOP_PRESERVED,
        /** A loop's measure never goes below zero. */
        LOOP_VARIANT_BOUND,
        /** A loop's measure drops with every iteration. */
        LOOP_VARIANT_DECREASE,
        /** Leaving a loop leaves no {@code within} of its invariant pending. */
        LOOP_EXIT,
        /** A process leaving a state, or stopping, leaves no {@code within} of its invariants pending. */
        SCALE_EXIT,
        /** The extra invariants hold at the start, or are kept by a cycle. */
        EXTRA_INVARIANT
    }

    private final List<VcStatement> statements = new ArrayList<>();
    /** Where each statement came from, in step with {@link #statements}; null where nothing says. */
    private final List<String> origins = new ArrayList<>();
    private String key;
    private String finalState;
    private Kind kind = Kind.MAIN;
    private Term conclusion;
    private String note;

    public List<VcStatement> getStatements() {
        return java.util.Collections.unmodifiableList(statements);
    }

    /** Puts a statement at a position, as {@link List#add(int, Object)} does. */
    public void insert(int index, VcStatement statement) {
        statements.add(index, statement);
        origins.add(index, null);
    }

    public void add(VcStatement statement) {
        add(statement, null);
    }

    /**
     * @param origin the program construct the statement comes from - the id of its graph
     *               node and the source line - for saying what changed between two versions
     */
    public void add(VcStatement statement, String origin) {
        statements.add(statement);
        origins.add(origin);
    }

    /** Where each statement came from, in step with {@link #getStatements()}. */
    public List<String> getOrigins() {
        return origins;
    }

    /**
     * What the condition is, independently of how it reads: its kind, the annotation, loop
     * or move it belongs to, and the decisions of the path that reaches it -
     * {@code VC|S:idle/IF:3fa2b1=T/TO=F/S:stop}. It stays the same while the program around
     * it changes, which is what lets a proof follow the condition from one version of the
     * program to the next. Correctness never rests on it: whether a proof still fits is
     * decided by the condition's content.
     */
    public String getKey() {
        return key;
    }

    public void setKey(String key) {
        this.key = key;
    }

    /** The state variable the conclusion is about, bound by the closing Final statement. */
    public String getFinalState() {
        return finalState;
    }

    public void setFinalState(String finalState) {
        this.finalState = finalState;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    /**
     * What the condition shows. Null means the invariant at the final state, which is
     * what a main condition concludes.
     */
    public Term getConclusion() {
        return conclusion;
    }

    public void setConclusion(Term conclusion) {
        this.conclusion = conclusion;
    }

    /** Where the condition came from, for the comment above the generated lemma. */
    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    /** A copy holding the same statements, for deriving an obligation from a prefix. */
    public VerificationCondition copy() {
        VerificationCondition copy = new VerificationCondition();
        copy.statements.addAll(statements);
        copy.origins.addAll(origins);
        copy.key = key;
        copy.finalState = finalState;
        copy.kind = kind;
        copy.conclusion = conclusion;
        copy.note = note;
        return copy;
    }

    public int size() {
        return statements.size();
    }

    @Override
    public String toString() {
        return "VC(" + statements.size() + " assumptions, concludes about " + finalState + ")";
    }
}
