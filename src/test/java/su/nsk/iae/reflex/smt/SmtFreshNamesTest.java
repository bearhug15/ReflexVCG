package su.nsk.iae.reflex.smt;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SmtFreshNamesTest {
    @Test void reservesGlobalLocalQuotedAndLateSymbolsButNotStringsOrComments() {
        for (String declaration : List.of(
                "(declare-const gen_st1 Val)", "(declare-fun gen_st1 (Val) Val)",
                "(declare-datatype D ((gen_st1)))", "(assert (! true :named gen_st1))",
                "(declare-const |gen_st1| Val)", "(assert (forall ((gen_st1 Val)) (= gen_st1 gen_st1)))",
                "(assert (let ((gen_st1 Nil)) (= gen_st1 Nil)))")) {
            assertEquals(List.of("gen_st1_1"), SmtFreshNames.allocate(declaration, List.of("gen_st1")), declaration);
        }
        assertEquals(List.of("gen_st1"), SmtFreshNames.allocate(
                "; gen_st1\n(assert (= \"gen_st1\" \"a\"\"b\"))", List.of("gen_st1")));
        assertEquals(List.of("gen_st1_2", "gen_st1_3"), SmtFreshNames.allocate(
                "(declare-const gen_st1 Val) (declare-const |gen_st1_1| Val)", List.of("gen_st1", "gen_st1")));
    }

    @Test void structurallyReplacesOnlyTheValueAndRejectsAnEnclosingBinder() {
        String query = "(assert (! (= st1 (setVarVal st0 \"gen_st1\" pnil (let ((x 1)) (ValInt x)))) :named h_st1))";
        String erased = SmtFreshNames.replaceValue(query, "Nil");
        assertEquals("(assert (! (= st1 (setVarVal st0 \"gen_st1\" pnil Nil)) :named h_st1))", erased);
        assertEquals(erased, SmtFreshNames.replaceValue(query.replace("((x 1))", "((gen_st1 99))")
                .replace("(ValInt x)", "(ValInt gen_st1)"), "Nil"));
        assertThrows(IllegalArgumentException.class, () -> SmtFreshNames.replaceValue(
                "(assert (forall ((x Val)) (= st1 (setVarVal st0 \"y\" pnil x))))", "gen_st1"));
        assertThrows(IllegalArgumentException.class, () -> SmtFreshNames.symbols("(assert |bad\\name|)"));
        assertThrows(IllegalArgumentException.class, () -> SmtFreshNames.symbols("(assert \"unclosed)"));
        assertThrows(IllegalArgumentException.class, () -> SmtFreshNames.validate("(declare-const gen_st1 Val)",
                "(declare-const gen_st1 Val)(assert (= gen_st1 Nil))", List.of("gen_st1")));
    }

    @Test void syntheticSemanticCounterexampleDoesNotClaimReachabilityFromReflex() {
        var solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent());
        String prefix = "(set-logic ALL)\n(declare-datatype Val ((Nil) (ValInt (theInt Int))))\n"
                + "(declare-const gen_st1 Val)\n(assert (= gen_st1 (ValInt 0)))\n";
        String original = prefix + "(assert (distinct (ValInt 1) gen_st1))\n(check-sat)\n";
        // Models the old allocator's semantic alias (a duplicate declaration itself is an error).
        String alias = prefix + "(assert (distinct gen_st1 gen_st1))\n(check-sat)\n";
        String fresh = SmtFreshNames.allocate(prefix, List.of("gen_st1")).get(0);
        String fixed = prefix + "(declare-const " + fresh + " Val)\n(assert (distinct " + fresh
                + " gen_st1))\n(check-sat)\n";
        assertEquals(SmtSolver.Verdict.SAT, solver.get().solve(original, 1000, List.of()).verdict());
        assertEquals(SmtSolver.Verdict.UNSAT, solver.get().solve(alias, 1000, List.of()).verdict());
        assertEquals(SmtSolver.Verdict.SAT, solver.get().solve(fixed, 1000, List.of()).verdict());
        assertEquals(SmtSolver.Verdict.ERROR, solver.get().solve(prefix
                + "(declare-const gen_st1 Val)\n(check-sat)\n", 1000, List.of()).verdict());
    }

    @Test void actualCvc5NamespacesAcceptEveryRenamedSyntheticCase() {
        var solver = SmtSolver.locate(null);
        assumeTrue(solver.isPresent());
        List<String> declarations = List.of("(declare-const gen_st1 Val)",
                "(declare-fun gen_st1 (Val) Val)", "(declare-datatype D ((gen_st1)))",
                "(declare-datatype D ((D0 (gen_st1 Val))))", "(assert (! true :named gen_st1))",
                "(declare-const |gen_st1| Val)", "(assert (forall ((gen_st1 Val)) (= gen_st1 gen_st1)))");
        for (String declaration : declarations) {
            String prefix = "(set-logic ALL)\n(declare-datatype Val ((Nil) (ValInt (theInt Int))))\n" + declaration + "\n";
            String name = SmtFreshNames.allocate(prefix, List.of("gen_st1")).get(0);
            String suffix = "(assert (= " + name + " (ValInt 1)))\n(check-sat)\n";
            var after = solver.get().solve(prefix + "(declare-const " + name + " Val)\n" + suffix, 1000, List.of());
            var before = solver.get().solve(prefix + "(declare-const gen_st1 Val)\n(check-sat)\n", 1000, List.of());
            System.out.printf("namespace %s before=%s after=%s%n", declaration, before.verdict(), after.verdict());
            assertEquals(SmtSolver.Verdict.SAT, after.verdict(), after.detail());
        }
    }
}
