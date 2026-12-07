package su.nsk.iae.reflex.ann;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.cfg.PathEnumerator;
import su.nsk.iae.reflex.term.TermRenderer;
import su.nsk.iae.reflex.vc.VerificationCondition;
import su.nsk.iae.reflex.vc.VcStatement;
import su.nsk.iae.reflex.vc.IsabelleRenderer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class AssertionPlacementTest {
    @TempDir Path temp;

    private List<VerificationCondition> conditions(String statements) throws Exception {
        Path source = temp.resolve("test.rcs");
        Files.writeString(source, "program P { clock 100; int32 x; int32 i; int32 j; "
                + "node N { clock 100; } process Proc :: node N { state s {\n"
                + statements + "\n} } }");
        return new PathEnumerator(ReflexVcg.load(source).getCfg(), null, new AnnTranslator(100)).enumerate();
    }

    private static String wrap(String kind, String body, String index) {
        return switch (kind) {
            case "block" -> "{\n" + body + "\n}";
            case "if" -> "if (x > 0) {\n" + body + "\n} else { x = 505; }";
            case "switch" -> "switch (x) { case 101: " + body + " break; default: x = 505; }";
            case "for" -> "for (" + index + " = 0; " + index + " < 2; " + index + "++) {\n" + body + "\n}";
            default -> throw new AssertionError(kind);
        };
    }

    private static String assignedState(VerificationCondition vc, String value) {
        return vc.getStatements().stream().filter(VcStatement.Assign.class::isInstance)
                .map(VcStatement.Assign.class::cast)
                .filter(a -> new IsabelleRenderer().renderExpression(a.value(), a.source()).equals(value))
                .map(VcStatement.Assign::target).findFirst().orElseThrow();
    }

    private static void check(VerificationCondition vc, String pre) {
        String formula = new TermRenderer().render(vc.getConclusion());
        assertTrue(formula.contains("getVarVal " + pre + " ''#x''"), formula);
        assertTrue(formula.contains("getVarVal " + vc.getFinalState() + " ''#x''"), formula);
        assertNotEquals(pre, vc.getFinalState(), "statement effects must precede its assertion");
        assertFalse(vc.getStatements().stream().filter(VcStatement.Assumption.class::isInstance)
                .map(VcStatement.Assumption.class::cast).anyMatch(a -> a.label().contains("assert")));
    }

    @Test
    void everyCompoundStatementKeepsItsOwnEntryAcrossEveryNestedKind() throws Exception {
        for (String outer : List.of("block", "if", "switch", "for")) {
            for (String inner : List.of("block", "if", "switch", "for")) {
                String nested = "x = 202;\n//[assert: x >= x.scope(pre)]\n"
                        + wrap(inner, "x = 303;", "j") + "\nx = 404;";
                List<VerificationCondition> vcs = conditions("x = 101;\n//[assert: x > x.scope(pre)]\n"
                        + wrap(outer, nested, "i"));
                List<VerificationCondition> assertions = vcs.stream()
                        .filter(v -> v.getKind() == VerificationCondition.Kind.ASSERT).toList();
                assertTrue(assertions.stream().anyMatch(v -> v.getNote().contains("x >=")), outer + "/" + inner);
                assertTrue(assertions.stream().anyMatch(v -> v.getNote().contains("x > ")), outer + "/" + inner);
                for (VerificationCondition vc : assertions) {
                    check(vc, assignedState(vc, vc.getNote().contains("x >=") ? "202" : "101"));
                }
            }
        }
    }

    @Test
    void identicalNestedAssertionsStillReferToDifferentEntries() throws Exception {
        List<VerificationCondition> assertions = conditions("x = 101;\n//[assert: x > x.scope(pre)]\n"
                + "{ x = 202;\n//[assert: x > x.scope(pre)]\n{ x = 303; } x = 404; }").stream()
                .filter(v -> v.getKind() == VerificationCondition.Kind.ASSERT).toList();
        assertEquals(2, assertions.size());
        VerificationCondition inner = assertions.get(0);
        VerificationCondition outer = assertions.get(1);
        check(inner, assignedState(inner, "202"));
        assertEquals(assignedState(inner, "303"), inner.getFinalState());
        check(outer, assignedState(outer, "101"));
        assertEquals(assignedState(outer, "404"), outer.getFinalState());
    }

    @Test
    void conditionEffectsAreAfterPreAndEmptyBranchesKeepTheirIncomingState() throws Exception {
        List<VerificationCondition> vcs = conditions("x = 101;\n//[assume: x == x.scope(pre)]\n"
                + "//[assert: x > x.scope(pre)]\nif (x++ > 0) ; else ;");
        for (VerificationCondition vc : vcs) {
            if (vc.getKind() == VerificationCondition.Kind.ASSERT) check(vc, assignedState(vc, "101"));
            if (vc.getKind() == VerificationCondition.Kind.ASSUME) {
                assertEquals(assignedState(vc, "101"), vc.getFinalState());
            }
        }
        List<VerificationCondition> empty = conditions("//[assert: x == x.scope(pre)]\n;");
        VerificationCondition assertion = empty.stream().filter(v -> v.getKind() == VerificationCondition.Kind.ASSERT)
                .findFirst().orElseThrow();
        assertEquals("st0", assertion.getFinalState());
    }
}
