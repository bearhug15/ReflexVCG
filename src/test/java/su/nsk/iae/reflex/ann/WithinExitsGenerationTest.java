package su.nsk.iae.reflex.ann;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import su.nsk.iae.reflex.ReflexVcg;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Generation of {@code withinExits.rcs}: where a scale whose invariant holds a
 * {@code within} ends, an extra condition says nothing of it is left pending
 * (TranslationModification.tex).
 */
class WithinExitsGenerationTest {

    private static final Path SOURCE = Path.of("src/test/resources/programs-new/withinExits.rcs");
    private static final Path OUTPUT = Path.of("target/generated-vcs/withinExits");

    private static final String PROCESS_INVARIANT = "invariant at line 35";
    private static final String RINGING_INVARIANT = "invariant at line 45";

    private static Map<String, String> files;

    @BeforeAll
    static void generate() throws IOException {
        Files.createDirectories(OUTPUT);
        try (Stream<Path> existing = Files.list(OUTPUT)) {
            for (Path file : existing.toList()) {
                Files.deleteIfExists(file);
            }
        }
        ReflexVcg.load(SOURCE).generate(OUTPUT);

        files = new LinkedHashMap<>();
        try (Stream<Path> written = Files.list(OUTPUT)) {
            for (Path file : written.sorted().toList()) {
                files.put(file.getFileName().toString(), read(file));
            }
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> ofKind(String prefix) {
        return files.entrySet().stream()
                .filter(e -> e.getKey().matches("WithinExits_" + prefix + "\\d+\\.thy"))
                .map(Map.Entry::getValue)
                .toList();
    }

    private static List<String> exitsNoting(String... texts) {
        return ofKind("EXIT").stream()
                .filter(content -> List.of(texts).stream().allMatch(content::contains))
                .toList();
    }

    private static String shows(String condition) {
        return condition.substring(condition.indexOf("lemma condition:"));
    }

    /**
     * The process invariant ends where Alarm stops: once when Guard stops it before its own
     * turn, once when it stops itself.
     */
    @Test
    void aProcessInvariantIsOwedWhereverTheProcessStops() {
        assertEquals(2, exitsNoting(PROCESS_INVARIANT, "moves to stop").size());
        assertEquals(2, exitsNoting(PROCESS_INVARIANT).size(), "a process invariant ends only on a stop");
    }

    /**
     * The ringing state's invariant ends on the two stops and on the move to quiet - not on
     * the move from ringing to ringing, which stays in the scale.
     */
    @Test
    void aStateInvariantIsOwedWhereverTheStateIsLeft() {
        assertEquals(1, exitsNoting(RINGING_INVARIANT, "moves to quiet").size());
        assertEquals(2, exitsNoting(RINGING_INVARIANT, "moves to stop").size());
        assertEquals(0, exitsNoting("moves to ringing").size());
    }

    /** quiet's invariant holds no within, so leaving quiet owes nothing. */
    @Test
    void anInvariantWithoutWithinOwesNothing() {
        assertEquals(0, exitsNoting("leaving quiet").size());
        assertEquals(5, ofKind("EXIT").size());
    }

    /**
     * Guard stops Alarm before Alarm's turn, so the path cannot say which state Alarm is in;
     * the obligation is owed only if Alarm was ringing, and only where armed held - the
     * conditions that enable the check at all.
     */
    @Test
    void anExitTheProcessDidNotMakeIsConditionalOnTheScope() {
        String fromGuard = exitsNoting(RINGING_INVARIANT, "moves to stop").stream()
                .filter(c -> !c.contains("''Alarm''=''ringing''"))
                .findFirst().orElseThrow();
        String owed = shows(fromGuard);
        assertTrue(owed.startsWith("lemma condition: \"(((getPstate st4 ''Alarm'') = ''ringing'') \\<longrightarrow> "
                + "((theBool (getVarVal st4 ''inp_3'' [])) \\<longrightarrow>"), owed);
        // The window on's trigger opened, measured from there in cycles.
        assertTrue(owed.contains("((toEnvNum sa"), owed);
        assertTrue(owed.contains(" * 100) < 500)"), owed);
        // The exit point itself is where the lamp may already have been seen.
        assertTrue(owed.contains(" = st4)"), owed);
    }

    /**
     * A loop's run ends where the loop does: stated past the cut, knowing the invariant and
     * the negated condition, measured in iterations from the entry.
     */
    @Test
    void aLoopInvariantIsOwedWhereTheLoopEnds() {
        List<String> exits = ofKind("LOOPEXIT");
        assertFalse(exits.isEmpty());
        for (String exit : exits) {
            assertTrue(exit.contains("_invariant:"), exit);
            assertTrue(exit.contains("(\\<not> ((theInt (getVarVal"), exit);
            String owed = shows(exit);
            assertTrue(owed.contains(") < 3)"), owed);
            assertFalse(owed.contains("* 100"), owed);
        }
    }

    /** The ordinary conditions are unchanged by any of this. */
    @Test
    void theOtherConditionsStillCome() {
        assertFalse(ofKind("VC").isEmpty());
        assertFalse(ofKind("LOOPENTRY").isEmpty());
        assertFalse(ofKind("LOOPSTEP").isEmpty());
    }
}
