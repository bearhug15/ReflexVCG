package su.nsk.iae.reflex.term;

import su.nsk.iae.reflex.ir.IrExpr;

import java.util.List;

/**
 * An Isabelle/HOL term, built rather than printed.
 *
 * <p>Annotations translate into formulas that quantify over states and speak about
 * reachability, which cannot be assembled by concatenating strings without losing track of
 * where a state variable is bound and where it is free. The translation therefore builds a
 * term and {@link TermRenderer} prints it, which is also what makes
 * {@link #substitute} - the {@code substState} of the specification - straightforward:
 * a template is built once with a hole and instantiated at several states.
 */
public sealed interface Term {

    /** A name used as it stands: a state variable, a bound variable, a number. */
    record Var(String name) implements Term {
    }

    /** An Isabelle string literal, {@code ''name''}. */
    record Quoted(String text) implements Term {
    }

    /** Function application, {@code f a b}. */
    record App(String function, List<Term> arguments) implements Term {
        public App {
            arguments = List.copyOf(arguments);
        }
    }

    /** An infix operator, {@code a + b}. */
    record Infix(String operator, Term left, Term right) implements Term {
    }

    /** A prefix operator, {@code \<not> a}. */
    record Prefix(String operator, Term operand) implements Term {
    }

    /** {@code \<forall> v1 v2. body}. */
    record Forall(List<String> variables, Term body) implements Term {
        public Forall {
            variables = List.copyOf(variables);
        }
    }

    /** {@code \<exists> v1 v2. body}. */
    record Exists(List<String> variables, Term body) implements Term {
        public Exists {
            variables = List.copyOf(variables);
        }
    }

    /**
     * {@code SOME v. body}: the state some condition picks out.
     *
     * <p>A scope operator reads an expression at another state, so it needs that state as a
     * term rather than as a quantifier: {@code prev} and {@code past} say which state they
     * mean by a condition on it, and Hilbert choice turns that condition back into a term.
     * Where nothing satisfies the condition it denotes an arbitrary state, which is the
     * right reading at the start of a scale - the value is unconstrained rather than the
     * surrounding formula being vacuously true.
     */
    record Choice(String variable, Term body) implements Term {
    }

    /**
     * {@code \<lambda> v1 v2. body}: a condition handed to a temporal operator as a function of
     * the states it is read at - see ReflexTemporal.thy.
     */
    record Lambda(List<String> variables, Term body) implements Term {
        public Lambda {
            variables = List.copyOf(variables);
        }
    }

    /**
     * {@code let v = value in body}: names a term once so the body can refer to it several
     * times - the state a transition was taken from, in an extra invariant.
     */
    record Let(String variable, Term value, Term body) implements Term {
    }

    /**
     * A program expression read in the state a name stands for, carried with its rendering.
     *
     * <p>An extra invariant quotes the program's own guards and assignments, and rendering an
     * IR expression is the renderer's business, so the text arrives already rendered. The
     * expression itself travels along so something other than a prover - a test evaluating
     * the invariant on a concrete run - can read what it says. {@code state} is the name the
     * text reads in; it is bound by an enclosing {@link Let}, and substitution does not reach
     * into the text.
     */
    record Expr(IrExpr expression, String state, String text) implements Term {
    }

    /** A list, as the access path argument of getVarVal and setVarVal. */
    record ListTerm(List<Term> elements) implements Term {
        public ListTerm {
            elements = List.copyOf(elements);
        }
    }

    /**
     * Text carried through untouched: the body of an annotation written in another
     * language, which is not parsed and goes into the condition as it stands.
     */
    record Raw(String text) implements Term {
    }

    // ------------------------------------------------------------------ substitution

    /**
     * Replaces every occurrence of {@code hole} with {@code replacement} - the
     * {@code substState} of the specification.
     *
     * <p>A template is built once against a placeholder state and then instantiated at
     * each state it has to hold in, which is how an invariant is stated at several points
     * without being translated more than once.
     */
    static Term substitute(Term term, Term hole, Term replacement) {
        if (term.equals(hole)) {
            return replacement;
        }
        if (term instanceof App app) {
            return new App(app.function(),
                    app.arguments().stream().map(a -> substitute(a, hole, replacement)).toList());
        }
        if (term instanceof Infix infix) {
            return new Infix(infix.operator(),
                    substitute(infix.left(), hole, replacement),
                    substitute(infix.right(), hole, replacement));
        }
        if (term instanceof Prefix prefix) {
            return new Prefix(prefix.operator(), substitute(prefix.operand(), hole, replacement));
        }
        if (term instanceof Forall forall) {
            return new Forall(forall.variables(), substitute(forall.body(), hole, replacement));
        }
        if (term instanceof Exists exists) {
            return new Exists(exists.variables(), substitute(exists.body(), hole, replacement));
        }
        if (term instanceof Choice choice) {
            return new Choice(choice.variable(), substitute(choice.body(), hole, replacement));
        }
        if (term instanceof Lambda lambda) {
            return new Lambda(lambda.variables(), substitute(lambda.body(), hole, replacement));
        }
        if (term instanceof Let let) {
            return new Let(let.variable(), substitute(let.value(), hole, replacement),
                    substitute(let.body(), hole, replacement));
        }
        if (term instanceof ListTerm list) {
            return new ListTerm(
                    list.elements().stream().map(e -> substitute(e, hole, replacement)).toList());
        }
        // Var, Quoted, Raw and Expr have no interior to rewrite.
        return term;
    }
}
