package net.sf.hajdbc.sql;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import static org.junit.Assert.*;

/** Local DBCP/H2 observations only. Never authorizes a restore. */
public final class H2PendingWriteLab extends H2DbcpLab {
    private final CountDownLatch committed = new CountDownLatch(2);
    private final CountDownLatch reply = new CountDownLatch(1);
    private final AtomicInteger faults = new AtomicInteger();
    private final AtomicInteger commits = new AtomicInteger();
    private final AtomicInteger closesA = new AtomicInteger();
    // One known transaction, two fixed physical branches. A veto is not a recovery authorization.
    private final AtomicInteger unresolved = new AtomicInteger();
    private volatile boolean uncertain;

    private boolean veto() { return unresolved.get() != 0 || uncertain; }
    private volatile String mode = "";
    private static final String PENDING = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS "
            + "WHERE SESSION_ID<>SESSION_ID() AND CONTAINS_UNCOMMITTED";

    @Override <T> T observe(Class<T> api, T actual, int index) {
        T delegate = super.observe(api, actual, index);
        if (api != Connection.class) return delegate;
        T physical = inject(api, delegate, index);
        return api.cast(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{api}, (p, m, args) -> {
            String method = m.getName();
            boolean terminal = method.equals("commit") || (method.equals("rollback") && args == null)
                    || (method.equals("setAutoCommit") && Boolean.TRUE.equals(args[0])) || method.equals("close");
            try {
                Object result = m.invoke(physical, args);
                if (terminal) unresolved.getAndUpdate(bits -> bits & ~(1 << index));
                return result;
            } catch (InvocationTargetException e) {
                if (terminal) uncertain = true;
                throw e.getCause();
            }
        }));
    }

    private <T> T inject(Class<T> api, T delegate, int index) {
        return api.cast(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{api}, (p, m, args) -> {
            String action = mode;
            if (index == 0 && action.startsWith("destroy") && m.getName().equals("close")) {
                closesA.incrementAndGet();
                if ("destroy-always".equals(action)) throw new SQLException("persistent test close failure");
            }
            boolean commit = "commit".equals(m.getName());
            if (commit && ("before".equals(action) || (("split".equals(action) || "one".equals(action)) && index == 1)))
                throw lost();
            Object result;
            try { result = m.invoke(delegate, args); }
            catch (InvocationTargetException e) { throw e.getCause(); }
            if ("auto-lost".equals(action) && m.getName().equals("setAutoCommit") && Boolean.TRUE.equals(args[0]))
                throw lost();
            if (commit && "hold".equals(action)) {
                System.out.println("commit branch=" + index + " thread=" + Thread.currentThread().getName());
                int completed = commits.incrementAndGet();
                committed.countDown();
                if (completed == 2 && !reply.await(10, TimeUnit.SECONDS)) throw new SQLException("test barrier timeout");
            }
            if (commit && ("after".equals(action) || "split".equals(action))) throw lost();
            return result;
        }));
    }

    private SQLException lost() {
        faults.incrementAndGet();
        return new SQLException("test commit outcome unknown", "08006", 90067);
    }

    private void check(String stage, String expectedRows, String expectedPending) throws Exception {
        String pending = query(admin[0], PENDING) + ":" + query(admin[1], PENDING);
        String visible = rows();
        System.out.println(stage + " rows=" + visible + " pending=" + pending);
        assertEquals(stage, expectedRows, visible);
        assertEquals(stage, expectedPending, pending);
    }

    private void heldCommit(Connection c) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> { c.commit(); return null; });
        Thread thread = new Thread(task, "lab-commit");
        thread.start();
        try {
            assertTrue(committed.await(5, TimeUnit.SECONDS));
            Lock lock = cluster.getLockManager().writeLock(null);
            assertTrue(lock.tryLock());
            try {
                assertFalse(task.isDone());
                assertTrue(veto());
                check("in-flight", "1:1", "0:0");
            } finally { lock.unlock(); }
        } finally {
            reply.countDown();
            thread.join(5000);
            assertFalse(thread.isAlive());
        }
        task.get();
    }

    private void runCase(String name) throws Exception {
        observeIsolation = true;
        boolean destroy = name.startsWith("destroy");
        if (destroy) {
            // Exercise destroy without first settling via DBCP rollback or auto-commit.
            pool.setRollbackOnReturn(false);
            pool.setEnableAutoCommitOnReturn(false);
        }
        start(false);
        Connection c = pool.getConnection();
        Connection[] pair = physical();
        try {
            c.setAutoCommit(false);
            check("manual-idle", "0:0", "0:0");
            unresolved.set(3);
            insert(c, 1);
            assertTrue(veto());
            check("manual-dirty", "0:0", "1:1");
            mode = name;
            switch (name) {
                case "commit": c.commit(); break;
                case "hold": heldCommit(c); break;
                case "auto": c.setAutoCommit(true); break;
                case "auto-lost":
                    try { c.setAutoCommit(true); fail("missing auto-commit error"); }
                    catch (SQLException e) { assertEquals(90067, e.getErrorCode()); }
                    assertEquals(2, faults.get());
                    assertTrue(veto());
                    mode = "";
                    break;
                case "ddl":
                    try (Statement s = c.createStatement()) { s.execute("CREATE TABLE DDL_TEST(ID INT)"); }
                    assertFalse(c.getAutoCommit());
                    assertTrue(veto());
                    c.rollback();
                    break;
                case "savepoint":
                    Savepoint point = c.setSavepoint();
                    insert(c, 2);
                    c.rollback(point);
                    assertTrue(veto());
                    check("partial-rollback", "0:0", "1:1");
                    c.rollback();
                    break;
                case "return":
                    c.close();
                    assertEquals(1, pool.getNumIdle());
                    assertEquals("OO", closed(pair));
                    break;
                case "pool-close":
                    pool.close();
                    assertEquals(0, pool.getNumActive());
                    assertTrue(veto());
                    check("pool-closed-borrowed", "0:0", "1:1");
                    c.commit();
                    break;
                case "destroy": case "destroy-before": case "destroy-after": case "destroy-always":
                    pool.close();
                    failBeforeConnectionClose = name.equals("destroy-before");
                    failAfterConnectionClose = name.equals("destroy-after");
                    try { c.close(); }
                    catch (SQLException e) { System.out.println(name + " caller=" + error(e)); }
                    assertFalse(failBeforeConnectionClose || failAfterConnectionClose);
                    boolean leaked = name.equals("destroy-always");
                    System.out.println(name + " branch=" + closed(pair) + " closeA=" + closesA.get());
                    assertEquals(leaked || name.equals("destroy-before") ? 2 : 1, closesA.get());
                    assertEquals(leaked ? "OC" : "CC", closed(pair));
                    check(name, "0:0", leaked ? "1:0" : "0:0");
                    assertEquals(!name.equals("destroy"), veto());
                    return;
                case "one":
                    try { c.commit(); System.out.println("one caller=success"); }
                    catch (SQLException e) { System.out.println("one caller=" + error(e)); }
                    assertEquals(1, faults.get());
                    System.out.println("one branch=" + closed(pair) + " rows=" + rows() + " routes=" + cluster.getBalancer().size());
                    assertEquals("1:0", rows());
                    assertEquals(1, cluster.getBalancer().size());
                    assertTrue(cluster.getBalancer().contains(db[0]));
                    assertTrue(veto());
                    return;
                case "before": case "after": case "split":
                    try { c.commit(); fail("missing injected error"); }
                    catch (SQLException expected) { System.out.println(name + " caller=" + error(expected)); }
                    assertEquals(2, faults.get());
                    assertTrue(veto());
                    check(name, name.equals("before") ? "0:0" : name.equals("split") ? "1:0" : "1:1",
                            name.equals("before") ? "1:1" : name.equals("split") ? "0:1" : "0:0");
                    mode = "";
                    c.rollback();
                    break;
                default: throw new AssertionError(name);
            }
            String expected = name.equals("return") || name.equals("before") || name.equals("savepoint")
                    ? "0:0" : name.equals("split") ? "1:0" : "1:1";
            check(name + "-end", expected, "0:0");
            assertEquals(name, name.equals("before") || name.equals("after") || name.equals("split") || name.equals("auto-lost"), veto());
        } finally {
            mode = "";
            try { c.close(); }
            finally {
                try { pool.close(); }
                finally { for (Connection physical : pair) physical.close(); }
            }
            awaitEmpty();
        }
    }

    public static void main(String[] args) throws Exception {
        for (String name : new String[]{"commit","auto","auto-lost","ddl","savepoint","return","pool-close","hold","before","after","split",
                "one","destroy","destroy-before","destroy-after","destroy-always"})
            try (H2PendingWriteLab lab = new H2PendingWriteLab()) {
                lab.runCase(name);
                System.out.println("verified " + name);
            }
    }
}
