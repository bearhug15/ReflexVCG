package su.nsk.iae.reflex.incremental;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * What earlier runs found out, kept between them: which conditions each run produced, what
 * each condition said, and what the solver made of each query it was given.
 *
 * <p>Two kinds of record, kept apart on purpose:
 *
 * <ul>
 *   <li><em>content</em>, addressed by hash - a condition's canonical text by its
 *       fingerprint, a solver's answer by the hash of the exact query it answered. A record
 *       here is true of whatever has that hash, in any version of any program;</li>
 *   <li><em>identity</em>, by run - which keys a run produced and the fingerprint each had
 *       then. That is what says a condition changed, and what {@code --explain} compares;
 *       it never decides that anything is proved.</li>
 * </ul>
 *
 * <p>An embedded H2 database, one file. Writes are serialised; the solver's threads share
 * one store.
 */
public final class Store implements AutoCloseable {

    /** Bumped when the tables change shape. A store of another version is refused. */
    private static final String SCHEMA = "1";

    /** One answer of the solver to one query. */
    public record SmtAnswer(String verdict, String stage, long timeoutMillis, long millis, String core, long run) {
        public SmtAnswer(String verdict, String stage, long timeoutMillis, long millis, String core) {
            this(verdict, stage, timeoutMillis, millis, core, 0);
        }
        public boolean proves() {
            return verdict.equals("UNSAT");
        }
    }

    /** A condition as one run produced it. */
    public record VcRecord(long run, String keyHash, String key, String kind, String name,
                           String fingerprint, String status) {
    }

    private final Connection connection;

    private Store(Connection connection) {
        this.connection = connection;
    }

    /** Opens the store at {@code path} - without the {@code .mv.db} H2 adds - creating it if absent. */
    public static Store open(Path path) {
        try {
            Connection connection = DriverManager.getConnection(
                    "jdbc:h2:file:" + path.toAbsolutePath() + ";AUTO_SERVER=FALSE", "sa", "");
            Store store = new Store(connection);
            store.createTables();
            return store;
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot open the store at " + path + ": " + e.getMessage(), e);
        }
    }

    private void createTables() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS meta (k VARCHAR PRIMARY KEY, v VARCHAR)");
            statement.execute("CREATE TABLE IF NOT EXISTS run (id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                    + "started TIMESTAMP, program VARCHAR, program_hash VARCHAR(64), generator VARCHAR, note VARCHAR)");
            statement.execute("CREATE TABLE IF NOT EXISTS task (fp VARCHAR(64) PRIMARY KEY, canon BLOB)");
            statement.execute("CREATE TABLE IF NOT EXISTS vc (run_id BIGINT, key_hash VARCHAR(16), key_text VARCHAR, "
                    + "kind VARCHAR(32), name VARCHAR, fp VARCHAR(64), status VARCHAR(32), "
                    + "PRIMARY KEY (run_id, key_hash))");
            // A store made before these were widened: LOOP_VARIANT_DECREASE is 21 characters.
            statement.execute("ALTER TABLE vc ALTER COLUMN kind SET DATA TYPE VARCHAR(32)");
            statement.execute("ALTER TABLE vc ALTER COLUMN status SET DATA TYPE VARCHAR(32)");
            statement.execute("CREATE TABLE IF NOT EXISTS smt_result (query VARCHAR(64), prover VARCHAR(64), "
                    + "verdict VARCHAR(16), stage VARCHAR, timeout_ms BIGINT, elapsed_ms BIGINT, core VARCHAR, "
                    + "run_id BIGINT, PRIMARY KEY (query, prover))");
            statement.execute("CREATE TABLE IF NOT EXISTS smt_core (goal VARCHAR(64), core_query VARCHAR(64), "
                    + "prover VARCHAR(64), hyps VARCHAR, run_id BIGINT, PRIMARY KEY (goal, prover, core_query))");
            statement.execute("CREATE TABLE IF NOT EXISTS kernel_result (file VARCHAR(64), isabelle VARCHAR(64), "
                    + "proved VARCHAR, run_id BIGINT, PRIMARY KEY (file, isabelle))");
        }
        String schema = meta("schema");
        if (schema == null) {
            setMeta("schema", SCHEMA);
        } else if (!schema.equals(SCHEMA)) {
            throw new IllegalStateException("The store was written by another version of the generator "
                    + "(schema " + schema + ", this one reads " + SCHEMA + "); remove it to start afresh");
        }
        widenCoreKey();
    }

    /** Keep a checked script under each search index from which it was obtained. */
    private void widenCoreKey() throws SQLException {
        boolean oldKey = false;
        try (ResultSet columns = connection.getMetaData().getPrimaryKeys(null, "PUBLIC", "SMT_CORE")) {
            while (columns.next()) {
                if ("GOAL".equals(columns.getString("COLUMN_NAME"))) {
                    return;
                }
                oldKey = true;
            }
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE smt_core ALTER COLUMN goal SET NOT NULL");
            if (oldKey) {
                statement.execute("ALTER TABLE smt_core DROP PRIMARY KEY");
            }
            statement.execute("ALTER TABLE smt_core ADD PRIMARY KEY (goal, prover, core_query)");
        }
    }

    public synchronized String meta(String key) {
        try (PreparedStatement query = connection.prepareStatement("SELECT v FROM meta WHERE k = ?")) {
            query.setString(1, key);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public synchronized void setMeta(String key, String value) {
        try (PreparedStatement update = connection.prepareStatement("MERGE INTO meta KEY (k) VALUES (?, ?)")) {
            update.setString(1, key);
            update.setString(2, value);
            update.executeUpdate();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // ------------------------------------------------------------------ runs

    /** Starts a run, returning its number. */
    public synchronized long newRun(String program, String programHash, String generator) {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO run (started, program, program_hash, generator) VALUES (?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            insert.setTimestamp(1, Timestamp.from(Instant.now()));
            insert.setString(2, program);
            insert.setString(3, programHash);
            insert.setString(4, generator);
            insert.executeUpdate();
            try (ResultSet keys = insert.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /** The run before {@code run} of the same program, if there is one. */
    public synchronized Optional<Long> previousRun(long run, String program) {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT MAX(id) FROM run WHERE id < ? AND program = ?")) {
            query.setLong(1, run);
            query.setString(2, program);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                long id = rows.getLong(1);
                return rows.wasNull() ? Optional.empty() : Optional.of(id);
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /** The latest run, of any program. */
    public synchronized Optional<Long> latestRun() {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT MAX(id) FROM run")) {
            rows.next();
            long id = rows.getLong(1);
            return rows.wasNull() ? Optional.empty() : Optional.of(id);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public synchronized String programOf(long run) {
        try (PreparedStatement query = connection.prepareStatement("SELECT program FROM run WHERE id = ?")) {
            query.setLong(1, run);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // ------------------------------------------------------------------ conditions

    /** Records the conditions of a run, in one transaction. */
    public synchronized void recordConditions(List<VcRecord> records) {
        try (PreparedStatement insert = connection.prepareStatement(
                "MERGE INTO vc KEY (run_id, key_hash) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            connection.setAutoCommit(false);
            for (VcRecord record : records) {
                insert.setLong(1, record.run());
                insert.setString(2, record.keyHash());
                insert.setString(3, record.key());
                insert.setString(4, record.kind());
                insert.setString(5, record.name());
                insert.setString(6, record.fingerprint());
                insert.setString(7, record.status());
                insert.addBatch();
            }
            insert.executeBatch();
            connection.commit();
        } catch (SQLException e) {
            throw failure(e);
        } finally {
            autoCommit();
        }
    }

    /** The conditions a run produced, by key hash. */
    public synchronized Map<String, VcRecord> conditionsOf(long run) {
        Map<String, VcRecord> records = new LinkedHashMap<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT key_hash, key_text, kind, name, fp, status FROM vc WHERE run_id = ? ORDER BY name")) {
            query.setLong(1, run);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    records.put(rows.getString(1), new VcRecord(run, rows.getString(1), rows.getString(2),
                            rows.getString(3), rows.getString(4), rows.getString(5), rows.getString(6)));
                }
            }
        } catch (SQLException e) {
            throw failure(e);
        }
        return records;
    }

    /** Every run that produced a condition under this key hash, oldest first. */
    public synchronized List<VcRecord> historyOf(String keyHash) {
        List<VcRecord> records = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT run_id, key_hash, key_text, kind, name, fp, status FROM vc WHERE key_hash = ? ORDER BY run_id")) {
            query.setString(1, keyHash);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    records.add(new VcRecord(rows.getLong(1), rows.getString(2), rows.getString(3),
                            rows.getString(4), rows.getString(5), rows.getString(6), rows.getString(7)));
                }
            }
        } catch (SQLException e) {
            throw failure(e);
        }
        return records;
    }

    /** Key hashes whose key or condition name contains the text, for finding a condition by part of it. */
    public synchronized List<String> findKeys(String text) {
        List<String> found = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT DISTINCT key_hash FROM vc WHERE key_hash = ? OR key_text = ? OR name = ? OR key_text LIKE ?")) {
            query.setString(1, text);
            query.setString(2, text);
            query.setString(3, text);
            query.setString(4, "%" + text.replace("%", "\\%") + "%");
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    found.add(rows.getString(1));
                }
            }
        } catch (SQLException e) {
            throw failure(e);
        }
        return found;
    }

    /** Keeps a condition's canonical form, for explaining later what changed in it. */
    public synchronized void putTask(String fingerprint, String canonical) {
        try (PreparedStatement insert = connection.prepareStatement(
                "MERGE INTO task KEY (fp) VALUES (?, ?)")) {
            insert.setString(1, fingerprint);
            insert.setBytes(2, gzip(canonical));
            insert.executeUpdate();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public synchronized String task(String fingerprint) {
        try (PreparedStatement query = connection.prepareStatement("SELECT canon FROM task WHERE fp = ?")) {
            query.setString(1, fingerprint);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? gunzip(rows.getBytes(1)) : null;
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // ------------------------------------------------------------------ solver

    /** The answer recorded for a query, if any. */
    public synchronized Optional<SmtAnswer> answer(String query, String prover) {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT verdict, stage, timeout_ms, elapsed_ms, core, run_id "
                        + "FROM smt_result WHERE query = ? AND prover = ?")) {
            select.setString(1, query);
            select.setString(2, prover);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next()
                        ? Optional.of(new SmtAnswer(rows.getString(1), rows.getString(2), rows.getLong(3),
                        rows.getLong(4), rows.getString(5), rows.getLong(6)))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /**
     * Records an answer. A proof or a counterexample is final; an answer that is neither
     * replaces an earlier one only when it was given more time, and never replaces a final one.
     */
    public synchronized void putAnswer(String query, String prover, SmtAnswer answer, long run) {
        Optional<SmtAnswer> earlier = answer(query, prover);
        if (earlier.isPresent()) {
            SmtAnswer old = earlier.get();
            boolean oldFinal = old.verdict().equals("UNSAT") || old.verdict().equals("SAT");
            boolean newFinal = answer.verdict().equals("UNSAT") || answer.verdict().equals("SAT");
            if (oldFinal || (!newFinal && old.timeoutMillis() >= answer.timeoutMillis())) {
                return;
            }
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "MERGE INTO smt_result KEY (query, prover) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            insert.setString(1, query);
            insert.setString(2, prover);
            insert.setString(3, answer.verdict());
            insert.setString(4, answer.stage());
            insert.setLong(5, answer.timeoutMillis());
            insert.setLong(6, answer.millis());
            insert.setString(7, answer.core());
            insert.setLong(8, run);
            insert.executeUpdate();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /** One unsat core: the goal it proves, the query made of it alone, and its hypotheses. */
    public record Core(String goal, String coreQuery, String hypotheses, long run) {
        public Core(String goal, String coreQuery, String hypotheses) {
            this(goal, coreQuery, hypotheses, 0);
        }
    }

    /** Records an unsat core, whose query is proved by the same answer as the one it came from. */
    public synchronized void putCore(Core core, String prover, long run) {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO smt_core (goal, core_query, prover, hyps, run_id) "
                        + "SELECT ?, ?, ?, ?, ? WHERE NOT EXISTS "
                        + "(SELECT 1 FROM smt_core WHERE goal = ? AND prover = ? AND core_query = ?)")) {
            insert.setString(1, core.goal());
            insert.setString(2, core.coreQuery());
            insert.setString(3, prover);
            insert.setString(4, core.hypotheses());
            insert.setLong(5, run);
            insert.setString(6, core.goal());
            insert.setString(7, prover);
            insert.setString(8, core.coreQuery());
            insert.executeUpdate();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /** Every core recorded for a goal. */
    public synchronized List<Core> coresFor(String goal, String prover) {
        List<Core> cores = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT goal, core_query, hyps, run_id FROM smt_core WHERE goal = ? AND prover = ?")) {
            select.setString(1, goal);
            select.setString(2, prover);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    cores.add(new Core(rows.getString(1), rows.getString(2), rows.getString(3), rows.getLong(4)));
                }
            }
        } catch (SQLException e) {
            throw failure(e);
        }
        return cores;
    }

    // ------------------------------------------------------------------ Isabelle

    /**
     * Which part lemmas Isabelle proved in a condition file, recorded under a hash of the
     * file and of every theory it was built on - so a file is not built again until it, or
     * anything beneath it, changes.
     *
     * @return the lemmas proved, space separated, or empty when none is recorded
     */
    public synchronized Optional<String> kernelResult(String file, String isabelle) {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT proved FROM kernel_result WHERE file = ? AND isabelle = ?")) {
            select.setString(1, file);
            select.setString(2, isabelle);
            try (ResultSet rows = select.executeQuery()) {
                return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public synchronized void putKernelResult(String file, String isabelle, String proved, long run) {
        try (PreparedStatement insert = connection.prepareStatement(
                "MERGE INTO kernel_result KEY (file, isabelle) VALUES (?, ?, ?, ?)")) {
            insert.setString(1, file);
            insert.setString(2, isabelle);
            insert.setString(3, proved);
            insert.setLong(4, run);
            insert.executeUpdate();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // ------------------------------------------------------------------ housekeeping

    /**
     * Forgets all but the last {@code keep} runs, and the condition texts no remaining run
     * refers to. Solver answers are kept: they are true of their query whatever run asked it.
     */
    public synchronized int collectGarbage(int keep) {
        try (Statement statement = connection.createStatement()) {
            int removed = statement.executeUpdate("DELETE FROM run WHERE id NOT IN "
                    + "(SELECT id FROM run ORDER BY id DESC LIMIT " + Math.max(0, keep) + ")");
            statement.executeUpdate("DELETE FROM vc WHERE run_id NOT IN (SELECT id FROM run)");
            statement.executeUpdate("DELETE FROM task WHERE fp NOT IN (SELECT fp FROM vc)");
            return removed;
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    /** How many records each table holds, for the report. */
    public synchronized Map<String, Long> sizes() {
        Map<String, Long> sizes = new LinkedHashMap<>();
        for (String table : List.of("run", "vc", "task", "smt_result", "smt_core", "kernel_result")) {
            try (Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                rows.next();
                sizes.put(table, rows.getLong(1));
            } catch (SQLException e) {
                throw failure(e);
            }
        }
        return sizes;
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    private void autoCommit() {
        try {
            connection.setAutoCommit(true);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    private static IllegalStateException failure(SQLException e) {
        return new IllegalStateException("store: " + e.getMessage(), e);
    }

    private static byte[] gzip(String text) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    private static String gunzip(byte[] data) {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
