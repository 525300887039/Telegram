package org.telegram.SQLite;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * JVM test double for {@link SQLiteDatabase} backed by a real SQLite engine via Python's stdlib
 * sqlite3 module. It delegates {@link #beginTransaction()}, {@link #commitTransaction()}, and
 * {@link #isInTransaction()} to the real production {@link SQLiteDatabase} implementation while
 * overriding the package-private native hooks.
 */
public class TestSQLiteDatabase extends SQLiteDatabase implements Closeable {

    private static final Gson GSON = new Gson();
    private static final String PYTHON_WORKER =
            "import json, sqlite3, sys\n" +
            "conn = sqlite3.connect(sys.argv[1], isolation_level=None)\n" +
            "for line in sys.stdin:\n" +
            "    req = json.loads(line)\n" +
            "    op = req['op']\n" +
            "    try:\n" +
            "        if op == 'exec':\n" +
            "            cur = conn.execute(req['sql'], req.get('params', []))\n" +
            "            rows = cur.fetchall() if cur.description is not None else []\n" +
            "            resp = {'ok': True, 'rows': rows}\n" +
            "        elif op == 'close':\n" +
            "            conn.close()\n" +
            "            resp = {'ok': True}\n" +
            "            sys.stdout.write(json.dumps(resp) + '\\n')\n" +
            "            sys.stdout.flush()\n" +
            "            break\n" +
            "        else:\n" +
            "            resp = {'ok': False, 'error': 'unknown op'}\n" +
            "    except Exception as e:\n" +
            "        resp = {'ok': False, 'error': str(e)}\n" +
            "    sys.stdout.write(json.dumps(resp) + '\\n')\n" +
            "    sys.stdout.flush()\n";

    private Process process;
    private BufferedWriter writer;
    private BufferedReader reader;

    private int beginTransactionCalls;
    private int commitTransactionCalls;
    private int prepareCalls;
    private int disposeCalls;
    private int activeStatements;
    private Map<String, Integer> preparedSqlCounts;
    private int failOnStepNumber;
    private int stepCounter;

    private TestSQLiteDatabase() throws SQLiteException {
        super("");
    }

    public static TestSQLiteDatabase create(File dbFile) throws Exception {
        TestSQLiteDatabase db = allocateInstance(TestSQLiteDatabase.class);
        Field isOpenField = SQLiteDatabase.class.getDeclaredField("isOpen");
        isOpenField.setAccessible(true);
        isOpenField.setBoolean(db, true);

        db.preparedSqlCounts = new HashMap<>();
        db.failOnStepNumber = -1;
        db.stepCounter = 0;

        ProcessBuilder pb = new ProcessBuilder("python3", "-u", "-c", PYTHON_WORKER, dbFile.getAbsolutePath());
        pb.redirectErrorStream(true);
        db.process = pb.start();
        db.writer = new BufferedWriter(new OutputStreamWriter(db.process.getOutputStream(), StandardCharsets.UTF_8));
        db.reader = new BufferedReader(new InputStreamReader(db.process.getInputStream(), StandardCharsets.UTF_8));
        return db;
    }

    public void resetCounters() {
        beginTransactionCalls = 0;
        commitTransactionCalls = 0;
        prepareCalls = 0;
        disposeCalls = 0;
        preparedSqlCounts.clear();
        failOnStepNumber = -1;
        stepCounter = 0;
    }

    public void failOnStep(int oneBasedStepNumber) {
        this.failOnStepNumber = oneBasedStepNumber;
        this.stepCounter = 0;
    }

    public int getBeginTransactionCalls() {
        return beginTransactionCalls;
    }

    public int getCommitTransactionCalls() {
        return commitTransactionCalls;
    }

    public int getPrepareCalls() {
        return prepareCalls;
    }

    public int getDisposeCalls() {
        return disposeCalls;
    }

    public int getActiveStatements() {
        return activeStatements;
    }

    public int getPrepareCountForPrefix(String sqlPrefix) {
        int total = 0;
        for (Map.Entry<String, Integer> entry : preparedSqlCounts.entrySet()) {
            if (entry.getKey().startsWith(sqlPrefix)) {
                total += entry.getValue();
            }
        }
        return total;
    }

    public List<List<Object>> queryRows(String sql, Object... args) throws SQLiteException {
        List<Object> params = new ArrayList<>();
        Collections.addAll(params, args);
        return executeOnWorker(sql, params);
    }

    public void execSql(String sql, Object... args) throws SQLiteException {
        List<Object> params = new ArrayList<>();
        Collections.addAll(params, args);
        executeOnWorker(sql, params);
    }

    @Override
    void beginTransaction(long sqliteHandle) {
        beginTransactionCalls++;
        try {
            executeOnWorker("BEGIN", Collections.emptyList());
        } catch (SQLiteException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    void commitTransaction(long sqliteHandle) {
        commitTransactionCalls++;
        try {
            executeOnWorker("COMMIT", Collections.emptyList());
        } catch (SQLiteException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public SQLitePreparedStatement executeFast(String sql) throws SQLiteException {
        checkOpened();
        return createStatement(sql);
    }

    @Override
    public SQLiteCursor queryFinalized(String sql, Object... args) throws SQLiteException {
        checkOpened();
        TestSQLitePreparedStatement stmt = createStatement(sql);
        try {
            return stmt.query(args);
        } catch (SQLiteException | RuntimeException e) {
            stmt.dispose();
            throw e;
        }
    }

    @Override
    public Integer executeInt(String sql, Object... args) throws SQLiteException {
        checkOpened();
        SQLiteCursor cursor = queryFinalized(sql, args);
        try {
            if (!cursor.next()) {
                return null;
            }
            return cursor.intValue(0);
        } finally {
            cursor.dispose();
        }
    }

    @Override
    public void close() {
        try {
            if (isInTransaction()) {
                commitTransaction();
            }
        } catch (Throwable ignored) {
        }
        if (writer != null) {
            try {
                JsonObject req = new JsonObject();
                req.addProperty("op", "close");
                writer.write(GSON.toJson(req));
                writer.newLine();
                writer.flush();
                reader.readLine();
            } catch (IOException ignored) {
            }
        }
        if (process != null) {
            process.destroy();
            process = null;
        }
    }

    private TestSQLitePreparedStatement createStatement(String sql) throws SQLiteException {
        prepareCalls++;
        activeStatements++;
        preparedSqlCounts.put(sql, preparedSqlCounts.getOrDefault(sql, 0) + 1);
        try {
            TestSQLitePreparedStatement stmt = allocateInstance(TestSQLitePreparedStatement.class);
            stmt.init(this, sql);
            return stmt;
        } catch (Exception e) {
            throw new SQLiteException(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    void onStatementDisposed() {
        disposeCalls++;
        activeStatements--;
    }

    List<List<Object>> executeStatementStep(String sql, List<Object> params) throws SQLiteException {
        stepCounter++;
        if (failOnStepNumber > 0 && stepCounter == failOnStepNumber) {
            throw new SQLiteException("Injected test failure on step " + stepCounter);
        }
        return executeOnWorker(sql, params);
    }

    private synchronized List<List<Object>> executeOnWorker(String sql, List<Object> params) throws SQLiteException {
        try {
            JsonObject req = new JsonObject();
            req.addProperty("op", "exec");
            req.addProperty("sql", sql);
            req.add("params", GSON.toJsonTree(params));
            writer.write(GSON.toJson(req));
            writer.newLine();
            writer.flush();

            String line = reader.readLine();
            if (line == null) {
                throw new SQLiteException("SQLite worker exited unexpectedly");
            }
            JsonObject resp = JsonParser.parseString(line).getAsJsonObject();
            if (!resp.get("ok").getAsBoolean()) {
                throw new SQLiteException(resp.get("error").getAsString());
            }
            List<List<Object>> result = new ArrayList<>();
            if (resp.has("rows") && resp.get("rows").isJsonArray()) {
                JsonArray rows = resp.getAsJsonArray("rows");
                for (JsonElement rowEl : rows) {
                    JsonArray rowArr = rowEl.getAsJsonArray();
                    List<Object> row = new ArrayList<>(rowArr.size());
                    for (JsonElement cell : rowArr) {
                        if (cell.isJsonNull()) {
                            row.add(null);
                        } else if (cell.getAsJsonPrimitive().isNumber()) {
                            row.add(cell.getAsLong());
                        } else if (cell.getAsJsonPrimitive().isString()) {
                            row.add(cell.getAsString());
                        } else {
                            row.add(cell.getAsBoolean());
                        }
                    }
                    result.add(row);
                }
            }
            return result;
        } catch (SQLiteException e) {
            throw e;
        } catch (Exception e) {
            throw new SQLiteException(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    public static <T> T allocateInstance(Class<T> clazz) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
        return (T) allocate.invoke(unsafe, clazz);
    }

    static class TestSQLitePreparedStatement extends SQLitePreparedStatement {
        private TestSQLiteDatabase db;
        private String sql;
        private List<Object> bindings;
        private boolean disposed;

        private TestSQLitePreparedStatement() throws SQLiteException {
            super(null, "");
        }

        void init(TestSQLiteDatabase db, String sql) {
            this.db = db;
            this.sql = sql;
            this.bindings = new ArrayList<>();
            this.disposed = false;
        }

        @Override
        public void requery() throws SQLiteException {
            if (disposed) {
                throw new SQLiteException("Prepared query finalized");
            }
            bindings.clear();
        }

        @Override
        public void bindInteger(int index, int value) {
            setBinding(index, (long) value);
        }

        @Override
        public void bindLong(int index, long value) {
            setBinding(index, value);
        }

        @Override
        public void bindDouble(int index, double value) {
            setBinding(index, value);
        }

        @Override
        public void bindString(int index, String value) {
            setBinding(index, value);
        }

        @Override
        public void bindNull(int index) {
            setBinding(index, null);
        }

        private void setBinding(int oneBasedIndex, Object value) {
            while (bindings.size() < oneBasedIndex) {
                bindings.add(null);
            }
            bindings.set(oneBasedIndex - 1, value);
        }

        @Override
        public int step() throws SQLiteException {
            if (disposed) {
                throw new SQLiteException("Prepared query finalized");
            }
            db.executeStatementStep(sql, new ArrayList<>(bindings));
            return 1;
        }

        @Override
        public SQLitePreparedStatement stepThis() throws SQLiteException {
            step();
            return this;
        }

        @Override
        public SQLiteCursor query(Object[] args) throws SQLiteException {
            if (disposed) {
                throw new SQLiteException("Prepared query finalized");
            }
            List<Object> params = new ArrayList<>();
            if (args != null) {
                Collections.addAll(params, args);
            }
            List<List<Object>> rows = db.executeStatementStep(sql, params);
            return new TestSQLiteCursor(this, rows);
        }

        @Override
        public void dispose() {
            if (!disposed) {
                disposed = true;
                db.onStatementDisposed();
            }
        }
    }

    static class TestSQLiteCursor extends SQLiteCursor {
        private final TestSQLitePreparedStatement stmt;
        private final List<List<Object>> rows;
        private int index = -1;

        TestSQLiteCursor(TestSQLitePreparedStatement stmt, List<List<Object>> rows) {
            super(stmt);
            this.stmt = stmt;
            this.rows = rows;
        }

        @Override
        public boolean next() {
            index++;
            return index < rows.size();
        }

        @Override
        public int intValue(int columnIndex) {
            Object val = rows.get(index).get(columnIndex);
            return val == null ? 0 : ((Number) val).intValue();
        }

        @Override
        public long longValue(int columnIndex) {
            Object val = rows.get(index).get(columnIndex);
            return val == null ? 0L : ((Number) val).longValue();
        }

        @Override
        public String stringValue(int columnIndex) {
            Object val = rows.get(index).get(columnIndex);
            return val == null ? null : val.toString();
        }

        @Override
        public void dispose() {
            stmt.dispose();
        }
    }
}
