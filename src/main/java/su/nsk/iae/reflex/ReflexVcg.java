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
    private long smtConditionBudgetMillis;
    private AnnTranslator.TemporalStyle temporalStyle = AnnTranslator.TemporalStyle.QUANTIFIED;
    private List<SmtDischarger.Outcome> smtOutcomes = List.of();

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
        List<Term> globalTerms = globalInvariants(annotationTranslator(), extras);
        TermRenderer renderer = new TermRenderer();
        List<String> globals = globalTerms.stream().map(renderer::render).toList();
        List<SmtProgram.LoopInvariant> loopTerms = new ArrayList<>();
        List<VcWriter.RenderedLoopInvariant> loops =
                loopInvariants(graph, annotationTranslator(), extras, loopTerms);
        extras.analyse();
        extraInvariantDiagnostics = extras.getDiagnostics();
        SmtDischarger discharger = smtSolver == null ? null
                : new SmtDischarger(smtProgram(globalTerms, loopTerms, extras), smtSolver,
                        smtTimeoutMillis, smtThreads, destination.resolve("smt"));
        if (discharger != null) {
            discharger.setConditionBudgetMillis(smtConditionBudgetMillis);
            discharger.setKeepProvedQueries(keepProved);
        }
        VcWriter writer = new VcWriter(destination, program.getName());
        // Every condition is written, and with a solver also tried: one it proves is taken
        // back out once all have been tried, so the numbering is the same either way.
        java.util.function.Consumer<VerificationCondition> issue = condition -> {
            String name = writer.write(condition);
            if (name != null && discharger != null) {
                discharger.submit(name, condition);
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
        if (discharger != null) {
            discharge(discharger, destination);
        }
        return writer.getWritten();
    }

    /**
     * Tries every condition with the solver. One it proves is not issued for Isabelle - its
     * theory file is removed, unless proved conditions are to be kept - and the report says
     * what became of each.
     */
    private void discharge(SmtDischarger discharger, Path destination) {
        smtOutcomes = discharger.run();
        for (SmtDischarger.Outcome outcome : smtOutcomes) {
            if (outcome.status() != SmtDischarger.Status.PROVED) {
                continue;
            }
            Path theory = destination.resolve(outcome.name() + ".thy");
            try {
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
                        Files.writeString(theory, text, StandardCharsets.UTF_8);
                    }
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        try {
            Files.writeString(destination.resolve("SmtReport.txt"), SmtDischarger.report(
                    smtOutcomes, discharger.getSolver(), discharger.getTimeoutMillis(),
                    discharger.getConditionBudgetMillis()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The program's theories in SMT-LIB, from the same terms the Isabelle ones are printed from. */
    private SmtProgram smtProgram(List<Term> globals, List<SmtProgram.LoopInvariant> loops,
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
     */
    private List<Term> globalInvariants(AnnTranslator translator, ExtraInvariantGenerator extras) {
        Term state = new Term.Var("s");
        List<Term> invariants = new ArrayList<>();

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
            invariants.add(formula);
        });
        return invariants;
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
                translated = translator.translateLoopInvariant(invariant.annotation(), entry, state);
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
