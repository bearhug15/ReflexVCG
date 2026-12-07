package su.nsk.iae.reflex.smt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import su.nsk.iae.reflex.ReflexVcg;
import su.nsk.iae.reflex.cfg.PathEnumerator;
import su.nsk.iae.reflex.term.Term;
import su.nsk.iae.reflex.vc.VcStatement;
import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class SmtGeneralizationTest {
    @TempDir Path directory;
    private record Fixture(SmtProgram program, SmtProgram.Prepared prepared) { }

    private Fixture fixture(boolean collision, boolean duplicate) throws Exception {
        Path source = directory.resolve("source.rcs");
        Files.writeString(source, "program P { clock 100; node N { clock 100; } int32 y; "
                + "process Proc :: node N { state s { y = 9; } } }");
        ReflexVcg generator = ReflexVcg.load(source);
        var vc = new PathEnumerator(generator.getCfg()).enumerate().stream()
                .filter(c -> c.getStatements().stream().anyMatch(VcStatement.Assign.class::isInstance)).findFirst().orElseThrow();
        vc.setConclusion(new Term.App("inv", List.of(new Term.Var("st_final"))));
        if (duplicate) vc.add(vc.getStatements().stream().filter(VcStatement.Assign.class::isInstance).findFirst().orElseThrow());
        // Explicit symbolic API: ordinary Reflex annotations prefix requirement names with req_.
        SmtProgram program = new SmtProgram(generator.getProgram(), 100,
                List.of(new SmtProgram.Requirement(collision ? "gen_st1" : "req_ok", new Term.Var("True"))),
                List.of(), List.of(), List.of(), "extraInv");
        return new Fixture(program, program.prepare(vc));
    }

    private static Object field(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(object);
    }

    /** Synthetic fault injection at the SMT boundary, not a Reflex-language input. */
    @SuppressWarnings("unchecked")
    private static SmtProgram.Prepared inject(Fixture f, String declaration, boolean malformed) throws Exception {
        var original = f.prepared();
        List<String> commands = new ArrayList<>((List<String>) field(original, "commands"));
        if (malformed) {
            for (int i = 0; i < commands.size(); i++) if (commands.get(i).contains("(setVarVal")) {
                commands.set(i, "(assert (forall ((x Val)) (= x x)))"); break;
            }
        }
        Constructor<?> constructor = original.getClass().getDeclaredConstructors()[0]; constructor.setAccessible(true);
        var result = (SmtProgram.Prepared) constructor.newInstance(f.program(), field(original, "preamble") + declaration,
                commands, field(original, "goals"), field(original, "labels"));
        Field writes = original.getClass().getDeclaredField("writes"); writes.setAccessible(true);
        writes.set(result, writes.get(original));
        return result;
    }

    @Test void finalPipelineReservesDefinitionsDeclarationsAndDuplicateOccurrences() throws Exception {
        var defined = fixture(true, false).prepared();
        for (var layer : SmtProgram.Layer.values()) {
            String sliced = defined.slicedScript(layer, 0);
            assertTrue(sliced.contains("(declare-const gen_st1_1 Val)"));
            assertNull(defined.slicingRefusal(layer, 0));
        }
        var duplicate = fixture(false, true).prepared().slicedScript(SmtProgram.Layer.BASE, 0);
        assertTrue(duplicate.contains("(declare-const gen_st1 Val)"));
        assertTrue(duplicate.contains("(declare-const gen_st1_1 Val)"));
        var quoted = inject(fixture(false, false), "(declare-const |gen_st1| Val)\n", false);
        assertTrue(quoted.slicedScript(SmtProgram.Layer.BASE, 0).contains("(declare-const gen_st1_1 Val)"));
    }

    @Test void lateStageLemmaIsReservedAndRefusalIsDistinctFromNoSlice() throws Exception {
        Fixture f = fixture(false, false);
        Field lemmas = SmtProgram.class.getDeclaredField("programLemmas"); lemmas.setAccessible(true);
        lemmas.set(f.program(), lemmas.get(f.program()) + "\n(assert (forall ((gen_st1 Val)) (= gen_st1 gen_st1)))\n");
        assertTrue(f.prepared().slicedScript(SmtProgram.Layer.DEFINITIONS, 0).contains("(declare-const gen_st1 Val)"));
        assertTrue(f.prepared().slicedScript(SmtProgram.Layer.BASE, 0).contains("(declare-const gen_st1_1 Val)"));
        var malformed = inject(f, "", true);
        assertNull(malformed.slicedScript(SmtProgram.Layer.BASE, 0));
        assertTrue(malformed.slicingRefusal(SmtProgram.Layer.BASE, 0).contains("generalisation refused"));
        assertNotNull(malformed.script(SmtProgram.Layer.BASE, 0));
    }

    @Test void parallelAndReorderedCallsAreByteIdentical() throws Exception {
        var prepared = fixture(true, false).prepared();
        Map<SmtProgram.Layer, String> expected = new EnumMap<>(SmtProgram.Layer.class);
        for (var layer : SmtProgram.Layer.values()) expected.put(layer, prepared.slicedScript(layer, 0));
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Void>> work = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                var layer = SmtProgram.Layer.values()[i % SmtProgram.Layer.values().length];
                work.add(() -> { assertEquals(expected.get(layer), prepared.slicedScript(layer, 0)); return null; });
            }
            for (Future<Void> result : pool.invokeAll(work)) result.get();
        } finally { pool.shutdownNow(); }
        var again = fixture(true, false).prepared();
        for (var layer : SmtProgram.Layer.values()) assertEquals(expected.get(layer), again.slicedScript(layer, 0));
    }

    @Test void aDefinitionReachedOnlyByErasedRhsDoesNotReserveItsName() throws Exception {
        Fixture f = fixture(false, false);
        Field definitions = SmtProgram.class.getDeclaredField("definitions"); definitions.setAccessible(true);
        definitions.set(f.program(), definitions.get(f.program()) + "\n(define-fun gen_st1 ((s State)) Val (ValInt 9))\n");
        var prepared = inject(f, "", false);
        Field commandsField = prepared.getClass().getDeclaredField("commands"); commandsField.setAccessible(true);
        @SuppressWarnings("unchecked") List<String> commands = (List<String>) commandsField.get(prepared);
        for (int i = 0; i < commands.size(); i++) if (commands.get(i).contains("(setVarVal"))
            commands.set(i, SmtFreshNames.replaceValue(commands.get(i), "(gen_st1 st0)"));
        String sliced = prepared.slicedScript(SmtProgram.Layer.BASE, 0);
        assertTrue(sliced.contains("(declare-const gen_st1 Val)"));
        assertFalse(sliced.contains("(define-fun gen_st1"));
        String core = prepared.slicedQuery(SmtProgram.Layer.BASE, 0).coreScript(List.of("h_st1"));
        assertTrue(core.contains("(declare-const gen_st1 Val)"));
        assertFalse(core.contains("(define-fun gen_st1"));
        assertEquals(f.prepared().slicedScript(SmtProgram.Layer.BASE, 0), sliced);
    }

    @Test void branchLoopAndMultipartShapesUseTheSameFinalValidation() throws Exception {
        int slicedCount = 0, parts = 0;
        for (String name : List.of("annotatedTank", "palletStation")) {
            ReflexVcg g = ReflexVcg.load(Path.of("src/test/resources/programs-new/" + name + ".rcs"));
            SmtProgram p = new SmtProgram(g.getProgram(), 100,
                    List.of(new SmtProgram.Requirement("req_a", new Term.Var("True")),
                            new SmtProgram.Requirement("req_b", new Term.Var("True"))),
                    g.getCfg().getLoopInvariants().stream().map(l -> new SmtProgram.LoopInvariant(l.name(), null)).toList(),
                    List.of(new SmtProgram.ExtraInvariant("extra_a", new Term.Var("True"))),
                    List.of(new SmtProgram.ExtraInvariant("extra_b", new Term.Var("True"))), "extraInv");
            for (var vc : new PathEnumerator(g.getCfg()).enumerate()) {
                var prepared = p.prepare(vc);
                for (int part = 0; part < prepared.goalCount(); part++) for (var layer : SmtProgram.Layer.values()) {
                    parts++;
                    if (prepared.slicedScript(layer, part) != null) slicedCount++;
                    assertNull(prepared.slicingRefusal(layer, part));
                }
            }
        }
        assertTrue(parts > 100);
        assertTrue(slicedCount > 0);
        System.out.printf("generalisation shapes: %d parts/stages, %d slices%n", parts, slicedCount);
    }
}
