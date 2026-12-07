package su.nsk.iae.reflex;

import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.BufferedTokenStream;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import su.nsk.iae.reflex.antlr.NewReflexLexer;
import su.nsk.iae.reflex.antlr.NewReflexParser;
import su.nsk.iae.reflex.analysis.AttributePreparation;
import su.nsk.iae.reflex.ann.AnnTranslator;
import su.nsk.iae.reflex.analysis.StaticAnalysis;
import su.nsk.iae.reflex.cfg.Cfg;
import su.nsk.iae.reflex.cfg.CfgBuilder;
import su.nsk.iae.reflex.cfg.CfgNode;
import su.nsk.iae.reflex.cfg.PathEnumerator;
import su.nsk.iae.reflex.frontend.AnnotationBinder;
import su.nsk.iae.reflex.frontend.AstBuilder;
import su.nsk.iae.reflex.inv.Selection;
import su.nsk.iae.reflex.ir.Annotation;
import su.nsk.iae.reflex.ir.IrProcess;
import su.nsk.iae.reflex.ir.IrProgram;
import su.nsk.iae.reflex.ir.IrState;
import su.nsk.iae.reflex.ir.TimeRef;
import su.nsk.iae.reflex.preprocess.Preprocessor;
import su.nsk.iae.reflex.preprocess.WriteTargetCheck;
import su.nsk.iae.reflex.smt.SmtDischarger;
import su.nsk.iae.reflex.smt.SmtProgram;
import su.nsk.iae.reflex.smt.SmtSolver;
import su.nsk.iae.reflex.vc.ExtraInvariantGenerator;
import su.nsk.iae.reflex.vc.InitialCondition;
import su.nsk.iae.reflex.term.Term;
import su.nsk.iae.reflex.term.TermRenderer;
import su.nsk.iae.reflex.vc.IsabelleRenderer;
import su.nsk.iae.reflex.vc.VcWriter;
import su.nsk.iae.reflex.vc.VerificationCondition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The generation pipeline, end to end.
 *
 * <p>Each stage has one input and one output, and none of them knows about the others:
 * parsing produces a tree, lowering produces IR, preprocessing rewrites that IR into a
 * canonical form, graph building produces a control-flow graph, enumeration produces
 * verification conditions, and only the writer knows Isabelle.
 */
public final class ReflexVcg {

    private final IrProgram program;
    private final AnnotationBinder annotations;
    private Cfg cfg;
    private ExtraInvariantGenerator extraInvariants;
    private Selection extraInvariantSelection = Selection.high();
    private List<String> extraInvariantDiagnostics = List.of();
    private AttributePreparation attributePreparation;
    private boolean staticAnalysis = true;
    private List<WriteTargetCheck.Finding> writeTargetWarnings = List.of();
    private SmtSolver smtSolver;
    private long smtTimeoutMillis = 10_000;
    private int smtThreads = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
    private boolean keepProved;
    private boolean writeSmtQueries = true;
    private long smtConditionBudgetMillis;
    private AnnTranslator.TemporalStyle temporalStyle = AnnTranslator.TemporalStyle.QUANTIFIED;
    private List<SmtDischarger.Outcome> smtOutcomes = List.of();
    private VcWriter.Naming naming = VcWriter.Naming.NUMBERED;
    /** The source text, which a run against a store records a hash of. */
    private String sourceText = "";
    private Path storePath;
    private su.nsk.iae.reflex.incremental.IncrementalRun.Mode storeMode =
            su.nsk.iae.reflex.incremental.IncrementalRun.Mode.INCREMENTAL;
    private boolean retryUnknown;
    private boolean keepCores;
    private boolean slice;
    private java.util.Map<String, String> importedProofs = java.util.Map.of();
    /** How long Isabelle may take over one stale proof replayed; 0 replays nothing. */
    private long replaySeconds;
    private String replayNote;
    /** How long Isabelle may take over one condition file in the final check; 0 checks nothing. */
    private long checkSeconds;
    private su.nsk.iae.reflex.incremental.VerificationGate.Verdict verdict;
    private String incrementalReport;
    private List<VcWriter.Written> written = List.of();
    /** Each condition the last generation wrote, with every proof at sorry, by name. */
    private java.util.Map<String, String> lastExpected = java.util.Map.of();
    private String recheckNote;
    private ProofKeeperSummary proofSummary = new ProofKeeperSummary(List.of(), List.of());

    private ReflexVcg(IrProgram program, AnnotationBinder annotations) {
        this.program = program;
        this.annotations = annotations;
    }

    /** Parses and preprocesses a source file, leaving it ready for generation. */
    public static ReflexVcg load(Path source) throws IOException {
        ErrorCollector errors = new ErrorCollector(source.getFileName().toString());

        NewReflexLexer lexer = new NewReflexLexer(CharStreams.fromPath(source, StandardCharsets.UTF_8));
        lexer.removeErrorListeners();
        lexer.addErrorListener(errors);

        BufferedTokenStream tokens = new CommonTokenStream(lexer);
        NewReflexParser parser = new NewReflexParser(tokens);
        parser.removeErrorListeners();
        parser.addErrorListener(errors);

        NewReflexParser.ProgramContext context = parser.program();
        errors.failIfAny();

        AnnotationBinder annotations = new AnnotationBinder(tokens);
        IrProgram program = new AstBuilder(annotations).build(context);
        Preprocessor.run(program);

        ReflexVcg generator = new ReflexVcg(program, annotations);
        generator.writeTargetWarnings = WriteTargetCheck.run(program);
        generator.sourceText = Files.readString(source, StandardCharsets.UTF_8);
        return generator;
    }

    public IrProgram getProgram() {
        return program;
    }

    /**
     * Writes the program makes to a physical variable bound with no {@code write =}
     * destination. Reported rather than refused: the condition is still generated.
     */
    public List<WriteTargetCheck.Finding> getWriteTargetWarnings() {
        return writeTargetWarnings;
    }

    /** Reflex-AL annotations found in the source, for later stages to consume. */
    public AnnotationBinder getAnnotations() {
        return annotations;
    }

    public Cfg getCfg() {
        if (cfg == null) {
            attributePreparation = new AttributePreparation(program);
            attributePreparation.run();
            cfg = new CfgBuilder(program, attributePreparation).build();
        }
        return cfg;
    }

    /** Whether impossible paths are discarded. On by default. */
    public void setStaticAnalysis(boolean enabled) {
        this.staticAnalysis = enabled;
    }

    /**
     * Generates every condition into {@code destination}.
     *
     * @return the number of conditions written
     */
    public int generate(Path destination) {
        if (storePath == null) {
            return generate(destination, null);
        }
        try (su.nsk.iae.reflex.incremental.IncrementalRun run = su.nsk.iae.reflex.incremental.IncrementalRun.open(
                storePath, program.getName(), sourceText, storeMode)) {
            return generate(destination, run);
        }
    }

    private int generate(Path destination, su.nsk.iae.reflex.incremental.IncrementalRun run) {
        long started = System.currentTimeMillis();
        Cfg graph = getCfg();

        List<CfgNode.Unsupported> unsupported = graph.unsupportedNodes();
        if (!unsupported.isEmpty()) {
            // Reported rather than skipped: a condition that quietly omitted the
            // construct's effect would be unsound.
            throw new IllegalStateException("This program uses features that verification "
                    + "condition generation does not support: "
                    + unsupported.stream().map(CfgNode.Unsupported::getConstruct).distinct().toList());
        }

        ExtraInvariantGenerator extras = extraInvariants != null
                ? extraInvariants
                : new ExtraInvariantGenerator(program, graph, annotations, extraInvariantSelection);
        // The annotation invariants are registered with the rest, so everything a condition
        // may rely on can be found in one place by its tags.
        List<SmtProgram.Requirement> globalTerms = globalInvariants(annotationTranslator(), extras);
        TermRenderer renderer = new TermRenderer();
        List<VcWriter.Requirement> globals = globalTerms.stream()
                .map(r -> new VcWriter.Requirement(r.name(), renderer.render(r.formula()))).toList();
        List<SmtProgram.LoopInvariant> loopTerms = new ArrayList<>();
        List<VcWriter.RenderedLoopInvariant> loops =
                loopInvariants(graph, annotationTranslator(), extras, loopTerms);
        extras.analyse();
        extraInvariantDiagnostics = extras.getDiagnostics();
        SmtDischarger discharger = smtSolver == null ? null
                : new SmtDischarger(smtProgram(globalTerms, loopTerms, extras), smtSolver,
                        smtTimeoutMillis, smtThreads, writeSmtQueries ? destination.resolve("smt") : null);
        if (discharger != null) {
            discharger.setConditionBudgetMillis(smtConditionBudgetMillis);
            discharger.setKeepProvedQueries(keepProved && writeSmtQueries);
            // Without a store the cores are only reported; with one they are kept for reuse too.
            discharger.setKeepCores(keepCores);
            if (run != null) {
                discharger.setCache(run.cache());
                discharger.setRetryUnknown(retryUnknown);
                discharger.setSlice(slice);
                discharger.setVerifyCache(run.getMode() == su.nsk.iae.reflex.incremental.IncrementalRun.Mode.VERIFY);
            }
        }
        VcWriter writer = run != null
                ? new VcWriter(destination, program.getName(), "run" + run.getRun())
                : new VcWriter(destination, program.getName());
        writer.setNaming(naming);
        writer.setImportedProofs(importedProofs);
        if (run != null) {
            writer.setListener(run.listener());
        }
        // Every condition is written, and with a solver also tried: one it proves is taken
        // back out once all have been tried, so the numbering is the same either way.
        java.util.function.Consumer<VerificationCondition> issue = condition -> {
            String name = writer.write(condition);
            if (name != null && discharger != null) {
                VcWriter.Written last = writer.getLog().get(writer.getLog().size() - 1);
                discharger.submit(name, condition, run == null ? 0 : run.priority(last.key(), last.fingerprint()));
            }
        };

        writer.writeSupportingTheories(program, extras.extraDefinitions(), globals, loops, extras.theory());
        // The base case first: the inductive step below assumes the invariant holds,
        // so something has to establish that it holds to begin with.
        VerificationCondition base = InitialCondition.build(program);
        VerificationCondition initial = extras.process(base);
        if (initial != null) {
            issue.accept(initial);
        }
        extras.obligations(base).forEach(issue);

        AnnTranslator translator = annotationTranslator();
        StaticAnalysis analysis = staticAnalysis ? new StaticAnalysis(program) : null;
        new PathEnumerator(graph, analysis, translator, scaleInvariants()).forEach(condition -> {
            VerificationCondition processed = extras.process(condition);
            if (processed != null) {
                issue.accept(processed);
            }
            extras.obligations(condition).forEach(issue);
        });
        writer.finish();
        if (replaySeconds > 0) {
            replay(destination, writer);
        }
        written = List.copyOf(writer.getLog());
        lastExpected = new java.util.LinkedHashMap<>(writer.getExpected());
        proofSummary = new ProofKeeperSummary(writer.getProofs().getArchived(), writer.getProofs().getRemoved());
        long generated = System.currentTimeMillis();
        if (discharger != null) {
            discharge(discharger, destination, writer);
        }
        java.util.Map<String, SmtDischarger.Outcome> byName = new java.util.LinkedHashMap<>();
        smtOutcomes.forEach(o -> byName.put(o.name(), o));
        if (checkSeconds > 0) {
            // The check takes nothing from earlier runs as given.
            verdict = su.nsk.iae.reflex.incremental.VerificationGate.check(destination, program.getName(), written,
                    lastExpected, byName, java.util.Map.of(), su.nsk.iae.reflex.incremental.IsabelleRunner.locate(),
                    run == null ? null : run.getStore(), run == null ? 0 : run.getRun(), checkSeconds);
            su.nsk.iae.reflex.incremental.ProofKeeper.writeIfChanged(destination.resolve("VerificationReport.txt"),
                    verdict.report());
            su.nsk.iae.reflex.incremental.Statuses.write(destination, program.getName(), written, verdict.standing(),
                    optionsDescription());
        } else {
            // Without it, each file's status says what the solver proved, now or for the same
            // condition before, and keeps what an earlier check found of a file still the same.
            java.util.Map<String, java.util.Map<String, su.nsk.iae.reflex.incremental.ConditionStatus.Part>> kept =
                    su.nsk.iae.reflex.incremental.Statuses.trusted(destination, program.getName(), written);
            su.nsk.iae.reflex.incremental.Statuses.write(destination, program.getName(), written,
                    su.nsk.iae.reflex.incremental.VerificationGate.check(destination, program.getName(), written,
                            lastExpected, byName, kept, java.util.Optional.empty(), null, 0, 0).standing(),
                    optionsDescription());
        }
        if (run != null) {
            java.util.Map<String, SmtDischarger.Outcome> outcomes = new java.util.LinkedHashMap<>();
            smtOutcomes.forEach(o -> outcomes.put(o.name(), o));
            incrementalReport = run.finish(new su.nsk.iae.reflex.incremental.IncrementalRun.Facts(
                    written, outcomes, discharger == null ? 0 : discharger.getSolverCalls(),
                    discharger == null ? 0 : discharger.getSlicedProofs(),
                    discharger == null ? List.of() : discharger.getDiscrepancies(),
                    generated - started, System.currentTimeMillis() - generated,
                    proofSummary.archived().size(), proofSummary.removed().size()), destination);
        }
        return writer.getWritten();
    }

    /**
     * Generates against a store: answers the solver gave before are not asked for again,
     * and each run is remembered, so the next can say what changed. Null, the default,
     * generates as if for the first time and remembers nothing.
     *
     * @param path where the store is, without the {@code .mv.db} the database adds
     */
    public void setStore(Path path, su.nsk.iae.reflex.incremental.IncrementalRun.Mode mode) {
        this.storePath = path;
        this.storeMode = mode;
    }

    /**
     * Whether, with a store, each proof's unsat core is found and kept, so that a proof using
     * none of what a later edit changed is reused. Off by default: it costs two more solver
     * calls per proof.
     */
    public void setKeepCores(boolean keep) {
        this.keepCores = keep;
    }

    /**
     * Whether each part is first asked with every assignment outside its cone of influence
     * generalised, so its answer survives edits to what those assignments write. Off by
     * default: a part the sliced form cannot prove is asked twice.
     */
    public void setSlice(boolean slice) {
        this.slice = slice;
    }

    /** Whether a query the solver could not settle before is asked again with no more time. */
    public void setRetryUnknown(boolean retry) {
        this.retryUnknown = retry;
    }

    /** The report of the last generation against a store, also written as IncrementalReport.txt. */
    public String getIncrementalReport() {
        return incrementalReport;
    }

    /** What happened to the files of an earlier run: those copied to the archive, and those removed. */
    public record ProofKeeperSummary(List<Path> archived, List<Path> removed) {
    }

    /** Every condition the last generation wrote, with its key, fingerprint and proof. */
    public List<VcWriter.Written> getWritten() {
        return written;
    }

    public ProofKeeperSummary getProofSummary() {
        return proofSummary;
    }

    /**
     * Tries every stale proof - one written for an earlier version of its condition - on the
     * condition as it is now, in Isabelle, and puts back those Isabelle accepts. Isabelle
     * alone decides; without one, they stay beside sorry.
     */
    private void replay(Path destination, VcWriter writer) {
        List<su.nsk.iae.reflex.incremental.ProofReplay.Stale> stale = new ArrayList<>();
        for (VcWriter.Written w : writer.getLog()) {
            for (su.nsk.iae.reflex.incremental.ProofKeeper.PartDecision part : w.parts()) {
                if (part.status() == su.nsk.iae.reflex.incremental.ProofKeeper.Status.STALE && part.quoted() != null) {
                    stale.add(new su.nsk.iae.reflex.incremental.ProofReplay.Stale(
                            destination.resolve(w.name() + ".thy"), part.part(), part.quoted(), part.source()));
                }
            }
        }
        if (stale.isEmpty()) {
            return;
        }
        java.util.Optional<su.nsk.iae.reflex.incremental.IsabelleRunner> isabelle =
                su.nsk.iae.reflex.incremental.IsabelleRunner.locate();
        if (isabelle.isEmpty()) {
            replayNote = stale.size() + " stale proof(s) not replayed: no Isabelle found "
                    + "(set ISABELLE_HOME, or -Disabelle=<its home>); they stay beside sorry";
            return;
        }
        List<su.nsk.iae.reflex.incremental.ProofReplay.Replayed> replayed = su.nsk.iae.reflex.incremental.ProofReplay.run(
                isabelle.get(), destination, program.getName(), stale, writer.unfoldableDefinitions(), replaySeconds);
        java.util.Map<String, Integer> byRung = new java.util.LinkedHashMap<>();
        for (su.nsk.iae.reflex.incremental.ProofReplay.Replayed part : replayed) {
            try {
                String text = Files.readString(part.file(), StandardCharsets.UTF_8).replace("\r\n", "\n");
                String proof = "  (* replayed: " + part.rung() + ", from a proof of an earlier version *)\n"
                        + part.proof().replaceAll("^\\n+|\\n+$", "");
                su.nsk.iae.reflex.incremental.ProofKeeper.writeIfChanged(part.file(),
                        su.nsk.iae.reflex.incremental.ProofReplay.replaceBlock(text, part.part(), proof));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            String name = part.file().getFileName().toString().replaceFirst("\\.thy$", "");
            writer.setPartStatus(name, part.part(), su.nsk.iae.reflex.incremental.ProofKeeper.Status.REPLAYED);
            byRung.merge(part.rung(), 1, Integer::sum);
        }
        replayNote = "Replayed stale proofs: Isabelle accepted " + replayed.size() + " of " + stale.size()
                + " parts for the conditions as they are now " + byRung
                + "; the rest stay beside sorry (log: isabelle-work/replay/build.out)";
    }

    /**
     * Whether the generation ends by deciding whether every condition is proved - by the
     * solver in this run, or by Isabelle from the proof in its file - each file built with at
     * most this much time; 0, the default, decides nothing.
     */
    public void setCheckSeconds(long seconds) {
        this.checkSeconds = seconds;
    }

    /**
     * The options that decide what the conditions are, as {@code VerificationStatus.txt}
     * records them: {@code x=<kinds> t=<style> a=<static analysis> names=<naming>}.
     */
    public String optionsDescription() {
        return "x=" + extraInvariantSelection + " t=" + temporalStyle.name().toLowerCase()
                + " a=" + staticAnalysis + " names=" + naming.name().toLowerCase();
    }

    /** Takes the options {@link #optionsDescription} wrote. */
    private void adoptOptions(String description) {
        for (String option : description.trim().split("\\s+")) {
            int equals = option.indexOf('=');
            if (equals < 0) {
                continue;
            }
            String value = option.substring(equals + 1);
            switch (option.substring(0, equals)) {
                case "x" -> setExtraInvariantSelection(Selection.parse(value));
                case "t" -> setTemporalStyle(AnnTranslator.TemporalStyle.valueOf(value.toUpperCase()));
                case "a" -> setStaticAnalysis(Boolean.parseBoolean(value));
                case "names" -> setNaming(VcWriter.Naming.valueOf(value.toUpperCase()));
                default -> {
                }
            }
        }
    }

    /**
     * Checks the conditions printed in {@code destination} without generating anything there:
     * which proofs written into them since are proved now. Generates them again into a folder
     * of its own - with the options the folder records it was generated with - to know what
     * they must say, refuses a folder that is not what the program generates, then keeps every
     * part a status line still vouches for, builds the other parts that hold a proof in
     * Isabelle, and brings every status line up to date. Without Isabelle, nothing is built and
     * a proof is {@code unchecked}.
     *
     * @param seconds the most Isabelle may take over one file
     */
    public su.nsk.iae.reflex.incremental.VerificationGate.Verdict recheck(Path destination, long seconds)
            throws IOException {
        return recheck(destination, seconds, su.nsk.iae.reflex.incremental.IsabelleRunner.locate());
    }

    /** {@link #recheck(Path, long)} with the given prover, or none. */
    public su.nsk.iae.reflex.incremental.VerificationGate.Verdict recheck(Path destination, long seconds,
            java.util.Optional<? extends su.nsk.iae.reflex.incremental.Kernel> kernel) throws IOException {
        java.util.Optional<String> recorded = su.nsk.iae.reflex.incremental.Statuses.options(destination);
        recorded.ifPresent(this::adoptOptions);
        recheckNote = recorded.isPresent()
                ? "Rechecking with the options the conditions were generated with: " + recorded.get()
                : "No " + su.nsk.iae.reflex.incremental.Statuses.FILE + " in the folder: rechecking with the options given ("
                        + optionsDescription() + ")";
        Path regenerated = Files.createTempDirectory("reflexvcg-recheck");
        SmtSolver solver = smtSolver;
        Path store = storePath;
        long check = checkSeconds;
        long replay = replaySeconds;
        java.util.Map<String, String> imported = importedProofs;
        boolean cores = keepCores;
        try {
            smtSolver = null;
            storePath = null;
            checkSeconds = 0;
            replaySeconds = 0;
            importedProofs = java.util.Map.of();
            keepCores = false;
            generate(regenerated, null);
            verdict = su.nsk.iae.reflex.incremental.Recheck.run(destination, regenerated, program.getName(), written,
                    lastExpected, optionsDescription(), kernel, seconds);
            return verdict;
        } finally {
            smtSolver = solver;
            storePath = store;
            checkSeconds = check;
            replaySeconds = replay;
            importedProofs = imported;
            keepCores = cores;
            try (var walk = Files.walk(regenerated)) {
                for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    /** What options {@link #recheck} used, and where it took them from. */
    public String getRecheckNote() {
        return recheckNote;
    }

    /** The verdict of the last generation's check, or null when none was asked for. */
    public su.nsk.iae.reflex.incremental.VerificationGate.Verdict getVerdict() {
        return verdict;
    }

    /**
     * Whether a proof written for an earlier version of a condition is tried in Isabelle on
     * the new one, each with at most this much time; 0, the default, tries none.
     */
    public void setReplaySeconds(long seconds) {
        this.replaySeconds = seconds;
    }

    /** What replaying stale proofs came to, or null when none were tried. */
    public String getReplayNote() {
        return replayNote;
    }

    /**
     * Proofs from a proofs file, by condition name - {@code VC7} - written into the files of
     * conditions that hold none, so they are kept with the conditions from then on.
     */
    public void setImportedProofs(java.util.Map<String, String> proofs) {
        this.importedProofs = proofs;
    }

    /** How condition files are named: by number, the default, or by a hash of their key. */
    public void setNaming(VcWriter.Naming naming) {
        this.naming = naming;
    }

    /**
     * Tries every condition with the solver. One it proves is not issued for Isabelle - its
     * theory file is removed, unless proved conditions are to be kept - and the report says
     * what became of each.
     */
    private void discharge(SmtDischarger discharger, Path destination, VcWriter writer) {
        smtOutcomes = discharger.run();
        for (SmtDischarger.Outcome outcome : smtOutcomes) {
            if (outcome.status() != SmtDischarger.Status.PROVED) {
                continue;
            }
            Path theory = destination.resolve(outcome.name() + ".thy");
            try {
                if (writer.getProofs().carriesProof(theory)) {
                    // Somebody proved it by hand as well: their file stays as it is.
                    continue;
                }
                if (!keepProved) {
                    Files.deleteIfExists(theory);
                } else if (Files.exists(theory)) {
                    // Written all the same, saying who proved it, ahead of the lemma.
                    String text = Files.readString(theory, StandardCharsets.UTF_8);
                    int at = text.indexOf("\nlemma");
                    int comment = text.indexOf("\n(* ");
                    int before = comment >= 0 && comment < at ? comment : at;
                    if (before >= 0) {
                        text = text.substring(0, before + 1) + discharger.provedComment(outcome)
                                + text.substring(before + 1);
                        su.nsk.iae.reflex.incremental.ProofKeeper.writeIfChanged(theory, text);
                    }
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        try {
            Files.writeString(destination.resolve("SmtReport.txt"), SmtDischarger.report(
                    smtOutcomes, discharger.getSolver(), discharger.getTimeoutMillis(),
                    discharger.getConditionBudgetMillis(), discharger.getProgram()), StandardCharsets.UTF_8);
            System.out.println(discharger.runMetrics(smtOutcomes));
            if (discharger.isKeepingCores()) {
                Files.writeString(destination.resolve("SmtCores.txt"), SmtDischarger.coreReport(smtOutcomes),
                        StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The program's theories in SMT-LIB, from the same terms the Isabelle ones are printed from. */
    private SmtProgram smtProgram(List<SmtProgram.Requirement> globals, List<SmtProgram.LoopInvariant> loops,
                                  ExtraInvariantGenerator extras) {
        List<SmtProgram.ExtraInvariant> high = extras.invariantsInInv().stream()
                .map(e -> new SmtProgram.ExtraInvariant(e.name(), e.formula())).toList();
        List<SmtProgram.ExtraInvariant> selected = extras.selectedInvariants().stream()
                .map(e -> new SmtProgram.ExtraInvariant(e.name(), e.formula())).toList();
        return new SmtProgram(program, clockTicks(), globals, loops, high, selected,
                ExtraInvariantGenerator.COMBINED, temporalStyle == AnnTranslator.TemporalStyle.EXPLICIT);
    }

    /**
     * Tries every condition with this SMT solver before issuing it, and issues only those it
     * does not prove. Null, the default, issues every condition untried.
     */
    public void setSmtSolver(SmtSolver solver) {
        this.smtSolver = solver;
    }

    /** How long the solver may spend on one stage of one condition. */
    public void setSmtTimeoutMillis(long millis) {
        this.smtTimeoutMillis = millis;
    }

    /**
     * The most the solver may spend on one condition, all its parts and stages together;
     * 0, the default, for no limit beyond the time per call.
     */
    public void setSmtConditionBudgetMillis(long millis) {
        this.smtConditionBudgetMillis = millis;
    }

    /**
     * Whether annotations are written with their temporal operators expanded into
     * quantifiers over states, the default, or applied as the operators ReflexTemporal.thy
     * defines.
     */
    public void setTemporalStyle(AnnTranslator.TemporalStyle style) {
        this.temporalStyle = style;
    }

    /** How many conditions the solver works on at once. */
    public void setSmtThreads(int threads) {
        this.smtThreads = threads;
    }

    /** Whether a condition the solver proved is still issued for Isabelle. */
    public void setWriteSmtQueries(boolean write) {
        this.writeSmtQueries = write;
    }

    public void setKeepProved(boolean keep) {
        this.keepProved = keep;
    }

    /** What the solver made of each condition in the last generation; empty without one. */
    public List<SmtDischarger.Outcome> getSmtOutcomes() {
        return smtOutcomes;
    }

    /**
     * Replaces the extra-invariant stage. The default derives the structural invariants the
     * selection {@link #setExtraInvariantSelection} sets asks for; supplying a subclass is
     * how further analyses and condition post-processing get added without changing the
     * pipeline. A replacement brings its own selection, and the one set here is ignored.
     */
    public void setExtraInvariantGenerator(ExtraInvariantGenerator extraInvariants) {
        this.extraInvariants = extraInvariants;
    }

    /**
     * Which derived invariants the conditions get - the {@code -x} key. The high priority by
     * default: every condition then knows which states each process can be in.
     */
    public void setExtraInvariantSelection(Selection selection) {
        this.extraInvariantSelection = selection;
    }

    /** What the extra-invariant analysis of the last generation found worth reporting. */
    public List<String> getExtraInvariantDiagnostics() {
        return extraInvariantDiagnostics;
    }

    /**
     * A translator holding every {@code define} the program introduces, so a definition is
     * usable wherever it is in scope.
     */
    private AnnTranslator annotationTranslator() {
        AnnTranslator translator = new AnnTranslator(clockTicks(), temporalStyle);
        forEachAnnotation((owner, annotation) -> translator.register(annotation));
        return translator;
    }

    /**
     * Invariants written on the program, a process or a state, translated and conjoined
     * into the global invariant.
     *
     * <p>Which one an invariant is decides how far it reaches: a program invariant holds at
     * every state, a process invariant only while that process runs, and a state invariant
     * only while it is in that state.
     *
     * <p>Each is named after where it is written and its place among the invariants written
     * there - {@code req_0} on the program, {@code req_Pump_1} on a process,
     * {@code req_Pump_idle_0} on a state - so adding one renames none written elsewhere.
     */
    private List<SmtProgram.Requirement> globalInvariants(AnnTranslator translator, ExtraInvariantGenerator extras) {
        Term state = new Term.Var("s");
        List<SmtProgram.Requirement> invariants = new ArrayList<>();
        java.util.Map<String, Integer> perOwner = new java.util.HashMap<>();
        java.util.Set<String> taken = new java.util.HashSet<>();

        forEachAnnotation((owner, annotation) -> {
            if (annotation.getKind() != Annotation.Kind.INVARIANT) {
                return;
            }
            if (owner instanceof LoopOwner) {
                // A loop invariant is not global; it belongs to that loop's conditions.
                return;
            }
            Term formula = translator.translateInvariant(
                    annotation, state, owner.scale(), owner.process(), owner.state());
            extras.registerAnnotationInvariant(annotation, formula, owner.process(), owner.state());
            String where = "req" + (owner.process() == null ? "" : "_" + identifier(owner.process()))
                    + (owner.state() == null ? "" : "_" + identifier(owner.state()));
            String name = where + "_" + (perOwner.merge(where, 1, Integer::sum) - 1);
            while (!taken.add(name)) {
                name = name + "'";
            }
            invariants.add(new SmtProgram.Requirement(name, formula));
        });
        return invariants;
    }

    /** A name made fit to be part of an Isabelle identifier. */
    private static String identifier(String name) {
        return name.replaceAll("[^A-Za-z0-9_]", "_");
    }

    /**
     * The invariants written on processes and their states. Their scales can end - a
     * process leaves a state, or stops - and a {@code within} in one is owed where that
     * happens, so the enumerator is told about them.
     */
    private List<PathEnumerator.ScaleInvariant> scaleInvariants() {
        List<PathEnumerator.ScaleInvariant> invariants = new ArrayList<>();
        forEachAnnotation((owner, annotation) -> {
            if (annotation.getKind() == Annotation.Kind.INVARIANT
                    && (owner.scale() == AnnTranslator.Scale.PROCESS
                    || owner.scale() == AnnTranslator.Scale.PSTATE)) {
                invariants.add(new PathEnumerator.ScaleInvariant(
                        annotation, owner.scale(), owner.process(), owner.state()));
            }
        });
        return invariants;
    }

    /**
     * One entry per loop, for the theory that holds them.
     *
     * <p>A condition states a loop's invariant by name, so what the name means is settled
     * here rather than repeated in every condition mentioning it. A loop written with an
     * {@code [invariant: ...]} gets a definition; a loop written without one gets no
     * formula, and the writer leaves it uninterpreted.
     */
    private List<VcWriter.RenderedLoopInvariant> loopInvariants(Cfg graph, AnnTranslator translator,
                                                               ExtraInvariantGenerator extras,
                                                               List<SmtProgram.LoopInvariant> terms) {
        TermRenderer renderer = new TermRenderer();
        Term entry = new Term.Var("t0");
        Term state = new Term.Var("s");
        List<VcWriter.RenderedLoopInvariant> rendered = new ArrayList<>();

        for (Cfg.LoopInvariant invariant : graph.getLoopInvariants()) {
            String formula = null;
            Term translated = null;
            if (invariant.isDefined()) {
                translated = translator.translateLoopInvariant(invariant.annotation(), entry, state, invariant.name());
                extras.registerLoopInvariant(invariant.name(), invariant.annotation(), translated);
                formula = renderer.render(translated);
            }
            terms.add(new SmtProgram.LoopInvariant(invariant.name(), translated));
            rendered.add(new VcWriter.RenderedLoopInvariant(
                    invariant.name(), invariant.line(), formula));
        }
        return rendered;
    }

    /** Where an annotation sits, which decides the shape of an invariant built from it. */
    private interface Owner {
        AnnTranslator.Scale scale();

        default String process() {
            return null;
        }

        default String state() {
            return null;
        }
    }

    /** Marks a loop's own annotations, which are handled by the loop's conditions. */
    private interface LoopOwner extends Owner {
    }

    private void forEachAnnotation(java.util.function.BiConsumer<Owner, Annotation> visitor) {
        Owner programScope = () -> AnnTranslator.Scale.PROGRAM;
        program.getAnnotations().forEach(a -> visitor.accept(programScope, a));

        for (IrProcess process : program.getProcesses()) {
            Owner processScope = new Owner() {
                @Override
                public AnnTranslator.Scale scale() {
                    return AnnTranslator.Scale.PROCESS;
                }

                @Override
                public String process() {
                    return process.getName();
                }
            };
            process.getAnnotations().forEach(a -> visitor.accept(processScope, a));

            for (IrState state : process.getStates()) {
                Owner stateScope = new Owner() {
                    @Override
                    public AnnTranslator.Scale scale() {
                        return AnnTranslator.Scale.PSTATE;
                    }

                    @Override
                    public String process() {
                        return process.getName();
                    }

                    @Override
                    public String state() {
                        return state.getName();
                    }
                };
                state.getAnnotations().forEach(a -> visitor.accept(stateScope, a));
                state.getStatements().forEach(s -> statementAnnotations(s, stateScope, visitor));
            }
        }
    }

    /**
     * Annotations on statements. Those on a loop are reported against a loop owner so the
     * global invariant leaves them to the loop's own conditions.
     */
    private void statementAnnotations(su.nsk.iae.reflex.ir.IrStmt statement, Owner scope,
                                      java.util.function.BiConsumer<Owner, Annotation> visitor) {
        if (statement == null) {
            return;
        }
        Owner owner = statement instanceof su.nsk.iae.reflex.ir.IrStmt.For
                ? (LoopOwner) () -> AnnTranslator.Scale.FOR
                : scope;
        statement.getAnnotations().forEach(a -> visitor.accept(owner, a));

        if (statement instanceof su.nsk.iae.reflex.ir.IrStmt.Block block) {
            block.getStatements().forEach(s -> statementAnnotations(s, scope, visitor));
        } else if (statement instanceof su.nsk.iae.reflex.ir.IrStmt.If ifStmt) {
            statementAnnotations(ifStmt.getThenBranch(), scope, visitor);
            statementAnnotations(ifStmt.getElseBranch(), scope, visitor);
        } else if (statement instanceof su.nsk.iae.reflex.ir.IrStmt.Switch switchStmt) {
            switchStmt.getCases().forEach(
                    c -> c.getStatements().forEach(s -> statementAnnotations(s, scope, visitor)));
        } else if (statement instanceof su.nsk.iae.reflex.ir.IrStmt.For forStmt) {
            statementAnnotations(forStmt.getBody(), scope, visitor);
        }
    }

    private long clockTicks() {
        TimeRef clock = program.getClock();
        return clock.getKind() == TimeRef.Kind.TIME_LITERAL
                ? IsabelleRenderer.parseTimeMillis(clock.getText())
                : IsabelleRenderer.parseInteger(clock.getText());
    }

    /** Writes the control-flow graph in Graphviz format. */
    public void exportGraph(Path destination) throws IOException {
        Files.writeString(destination.resolve(program.getName() + "_program_graph.gv"),
                getCfg().toDot(), StandardCharsets.UTF_8);
    }

    /** Collects syntax errors so a bad source fails loudly rather than half-parsing. */
    private static final class ErrorCollector extends BaseErrorListener {
        private final String source;
        private final List<String> errors = new ArrayList<>();

        ErrorCollector(String source) {
            this.source = source;
        }

        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line,
                                int charPositionInLine, String msg, RecognitionException e) {
            errors.add(source + ":" + line + ":" + charPositionInLine + " " + msg);
        }

        void failIfAny() {
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException(
                        "Cannot parse " + source + ":\n  " + String.join("\n  ", errors));
            }
        }
    }
}
