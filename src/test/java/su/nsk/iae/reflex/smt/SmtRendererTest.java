package su.nsk.iae.reflex.smt;

import org.junit.jupiter.api.Test;
import su.nsk.iae.reflex.term.Term;
import su.nsk.iae.reflex.term.Terms;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The translation of terms into SMT-LIB. What matters is that a formula means in SMT what it
 * means in Isabelle: the operators HOL overloads are chosen by the sort of their operands, and
 * every bound variable is declared with the sort it has there.
 */
class SmtRendererTest {

    private static final Term S = new Term.Var("s");

    private static SmtRenderer renderer() {
        SmtRenderer renderer = new SmtRenderer(Map.of("loopInv0", 2), 0);
        renderer.declareFree("s", SmtRenderer.Sort.STATE);
        return renderer;
    }

    private static Term read(String variable, String projection) {
        return new Term.App(projection, List.of(new Term.App("getVarVal",
                List.of(S, new Term.Quoted(variable), new Term.ListTerm(List.of())))));
    }

    @Test
    void readsAVariableThroughGetVarVal() {
        assertEquals("(theBool (getVarVal s \"#x\" pnil))", renderer().formula(read("#x", "theBool")));
    }

    /** Subtraction on nat stops at zero, as it does in HOL; on int it does not. */
    @Test
    void subtractionFollowsTheSortOfItsOperands() {
        Term natural = new Term.Infix("<", new Term.Var("0"),
                new Term.Infix("-", Terms.localTime(S, "P"), new Term.Var("100")));
        assertEquals("(< 0 (natMinus (ltime s \"P\") 100))", renderer().formula(natural));

        Term integer = new Term.Infix("<", new Term.Var("0"),
                new Term.Infix("-", read("#i", "theInt"), new Term.Var("100")));
        assertEquals("(< 0 (- (theInt (getVarVal s \"#i\" pnil)) 100))", renderer().formula(integer));
    }

    /** HOL's div rounds down and divides by zero to zero; SMT-LIB's does neither. */
    @Test
    void divisionIsHolDivision() {
        Term quotient = new Term.Infix("=", new Term.Infix("div", read("#i", "theInt"), new Term.Var("2")),
                new Term.Var("1"));
        assertTrue(renderer().formula(quotient).contains("(isaDiv (theInt"), renderer().formula(quotient));
    }

    /** A bound variable takes the sort of where it is used: a state, here. */
    @Test
    void aVariableUsedAsAStateIsDeclaredAsOne() {
        Term wrapped = Terms.forall(new Term.Var("s1"), Terms.implication(
                Terms.conjunction(List.of(Terms.toEnvP(new Term.Var("s1")), Terms.substate(new Term.Var("s1"), S))),
                Terms.TRUE));
        assertTrue(renderer().formula(wrapped).startsWith("(forall ((s1 State))"), renderer().formula(wrapped));
    }

    /**
     * A nat ranges over the non-negative integers, and says so: without the range, a
     * hypothesis quantified over nats would also claim something of the negative integers.
     */
    @Test
    void aNatVariableIsRangedOverTheNaturals() {
        Term index = new Term.Forall(List.of("k"), new Term.Infix("=",
                new Term.App("getVarVal", List.of(S, new Term.Quoted("#a"),
                        new Term.ListTerm(List.of(Terms.accessIndex(new Term.Var("k")))))),
                new Term.App("ValInt", List.of(new Term.Var("0")))));
        String rendered = renderer().formula(index);
        assertTrue(rendered.startsWith("(forall ((k Int)) (=> (>= k 0)"), rendered);
        assertTrue(rendered.contains("(pcons (AccessIndex k) pnil)"), rendered);
    }

    /** SOME becomes a Skolem function, with the axiom that it picks a witness if there is one. */
    @Test
    void aChoiceIsASkolemFunctionWithItsAxiom() {
        SmtRenderer renderer = renderer();
        Term earlier = Terms.choice(new Term.Var("sa1"), Terms.conjunction(List.of(
                Terms.toEnvP(new Term.Var("sa1")), Terms.substate(new Term.Var("sa1"), S))));
        String rendered = renderer.formula(Terms.toEnvP(earlier));
        assertEquals("(toEnvP choice0)", rendered);
        assertEquals(List.of("(declare-fun choice0 () State)"), renderer.declarations());
        assertTrue(renderer.axioms().get(0).contains("(=> (exists ((sa1 State))"), renderer.axioms().get(0));
    }

    /** Inside a definition the state is a parameter, and a choice there depends on it. */
    @Test
    void aChoiceInsideADefinitionTakesItsParameters() {
        SmtRenderer renderer = new SmtRenderer(Map.of(), 0);
        Term earlier = Terms.choice(new Term.Var("sa1"), Terms.substate(new Term.Var("sa1"), S));
        renderer.formulaOver(Terms.toEnvP(earlier), "s");
        assertEquals(List.of("(declare-fun choice0 (State) State)"), renderer.declarations());
    }

    /**
     * A condition handed to an operator becomes a value of Pred1, made by a function of what
     * it captures, and holds1 of it is the condition - the first-order reading of a lambda.
     */
    @Test
    void aLambdaIsAPredicateValueWithItsDefinition() {
        SmtRenderer renderer = renderer();
        Term atBound = new Term.App("theBool", List.of(new Term.App("getVarVal", List.of(
                new Term.Var("sa1"), new Term.Quoted("#a"), new Term.ListTerm(List.of())))));
        Term previously = new Term.App("Previously", List.of(new Term.Var("Env"),
                new Term.Lambda(List.of("sa1"), atBound), S));
        assertEquals("(Previously Env lambda0 s)", renderer.formula(previously));
        assertEquals(List.of("(declare-fun lambda0 () Pred1)"), renderer.declarations());
        assertEquals("(assert (forall ((sa1 State)) (! (= (holds1 lambda0 sa1) "
                + "(theBool (getVarVal sa1 \"#a\" pnil))) :pattern ((holds1 lambda0 sa1)))))",
                renderer.axioms().get(0));
    }

    /** A lambda reading a bound state of the formula around it is a function of that state. */
    @Test
    void aLambdaCapturingABoundStateTakesIt() {
        SmtRenderer renderer = renderer();
        Term inner = new Term.Lambda(List.of("r"), Terms.substate(new Term.Var("w"), new Term.Var("r")));
        Term outer = Terms.forall(new Term.Var("w"), Terms.implication(Terms.toEnvP(new Term.Var("w")),
                new Term.App("Once", List.of(new Term.Var("Env"), inner, new Term.Var("w")))));
        assertTrue(renderer.formula(outer).contains("(Once Env (lambda0 w) w)"), renderer.formula(outer));
        assertEquals(List.of("(declare-fun lambda0 (State) Pred1)"), renderer.declarations());
    }

    /** A loop invariant is the program's own two-state predicate. */
    @Test
    void aLoopInvariantIsAppliedByName() {
        Term applied = new Term.App("loopInv0", List.of(new Term.Var("t0"), S));
        SmtRenderer renderer = renderer();
        renderer.declareFree("t0", SmtRenderer.Sort.STATE);
        assertEquals("(loopInv0 t0 s)", renderer.formula(applied));
    }

    /** Text in another language has no SMT reading; the condition is left untried. */
    @Test
    void foreignTextIsUntranslatable() {
        assertThrows(SmtRenderer.Untranslatable.class, () -> renderer().formula(new Term.Raw("x > 0")));
        assertThrows(SmtRenderer.Untranslatable.class,
                () -> renderer().formula(new Term.App("somethingUnknown", List.of(S))));
    }

    /** Numerals take the sort of what they meet: SMT-LIB does not mix Int and Real. */
    @Test
    void aNumeralComparedWithARealIsAReal() {
        Term comparison = new Term.Infix("<", read("#r", "theReal"), new Term.Var("2"));
        assertEquals("(< (theReal (getVarVal s \"#r\" pnil)) 2.0)", renderer().formula(comparison));
    }
}
