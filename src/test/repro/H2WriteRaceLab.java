package net.sf.hajdbc.sql;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.*;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.DatabaseClusterListener;
import net.sf.hajdbc.state.DatabaseEvent;
import net.sf.hajdbc.management.MBeanRegistrar;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** Isolated observations. The candidate veto is test-only, never wired to elections. */
@SuppressWarnings({"rawtypes","unchecked"})
public final class H2WriteRaceLab extends H2DbcpLab {
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);
    private final CountDownLatch stopping = new CountDownLatch(1), finishStop = new CountDownLatch(1);
    private final List<String> events = new CopyOnWriteArrayList<>();
    private volatile String fault = "";
    private final Window window = new Window();

    // Scope: one candidate, distinct tickets even for two connections to the same DB.
    private static final class Window {
        int pending;
        boolean invalid, frozen;
        synchronized Ticket begin() {
            if (frozen) return null;
            pending++;
            return new Ticket(this);
        }
        synchronized boolean freeze() {
            frozen = true;
            if (pending != 0) invalid = true;
            return !invalid;
        }
        synchronized boolean clear() { return pending == 0 && !invalid; }
        synchronized void invalidate() { invalid = true; }
    }
    private static final class Ticket {
        final Window owner;
        boolean done;
        Ticket(Window owner) { this.owner = owner; }
        void end() {
            synchronized (owner) {
                if (!done) { owner.pending--; done = true; }
            }
        }
    }
    private static void awaitSignal(CountDownLatch latch) {
        try { assertTrue("barrier timeout", latch.await(10, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
    @Override void configureLab(DriverDatabaseClusterConfiguration cfg) {
        MBeanRegistrar registrar = mock(MBeanRegistrar.class);
        doAnswer(call -> {
            if ("stop".equals(fault)) {
                stopping.countDown();
                awaitSignal(finishStop);
            }
            return null;
        }).when(registrar).unregister(any(DatabaseCluster.class));
        cfg.setMBeanRegistrar(registrar);
    }
    @Override void beforeRemoval(DriverDatabase target) {
        events.add("before-" + target.getId() + "-clear=" + window.clear());
    }
    @Override <T> T observe(Class<T> api, T actual, int index) {
        T base = super.observe(api, actual, index);
        if (api != Connection.class && api != PreparedStatement.class) return base;
        return api.cast(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{api}, (p, m, args) -> {
            if (m.getName().equals("commit") && index == 1 && "fail".equals(fault)) {
                window.invalidate();
                events.add("physical-failure");
                throw new SQLException("test commit failure", "08006", 90067);
            }
            if (m.getName().equals("executeUpdate") && "stop".equals(fault)) {
                entered.countDown();
                awaitSignal(resume);
            }
            Object result;
            try { result = m.invoke(base, args); }
            catch (InvocationTargetException e) { throw e.getCause(); }
            if (m.getName().equals("prepareStatement") && ((String)args[0]).startsWith("INSERT INTO LAB"))
                return observe(PreparedStatement.class, (PreparedStatement) result, index);
            if (m.getName().equals("commit") && index == 0 && "late".equals(fault)) {
                entered.countDown();
                awaitSignal(resume);
            }
            return result;
        }));
    }

    private void checkIds(int expectedA, int expectedB) throws SQLException {
        // Only keys 1 and 2, both primary keys. A sum of 3 means both were committed.
        String sql = "SELECT COALESCE(SUM(ID),0) FROM LAB";
        assertEquals(expectedA, query(admin[0], sql));
        assertEquals(expectedB, query(admin[1], sql));
    }

    private void twoConnections(boolean invalidate) throws Exception {
        try (Connection first = pool.getConnection(); Connection second = pool.getConnection()) {
            first.setAutoCommit(false);
            second.setAutoCommit(false);
            Ticket t1 = window.begin();
            insert(first, 1);
            Ticket t2 = window.begin();
            insert(second, 2);
            fault = "late";
            Future<?> slow = workers.submit(() -> { first.commit(); t1.end(); return null; });
            try {
                awaitSignal(entered);
                checkIds(1, 1);
                fault = "";
                second.rollback();
                t2.end();
                t2.end();
                assertFalse(window.clear());
                assertFalse(slow.isDone());
                if (invalidate) window.invalidate();
            } finally { resume.countDown(); }
            slow.get(10, TimeUnit.SECONDS);
            assertEquals(!invalidate, window.clear());
            checkIds(1, 1);
            Ticket next = window.begin();
            t1.end();
            assertFalse(window.clear());
            next.end();
            assertEquals(!invalidate, window.clear());
        }
    }

    private void removalOrder() throws Exception {
        cluster.addListener(new DatabaseClusterListener() {
            public void activated(DatabaseEvent event) {}
            public void deactivated(DatabaseEvent event) {
                events.add("listener-routes=" + cluster.getBalancer().size());
            }
        });
        try (Connection c = pool.getConnection()) {
            c.setAutoCommit(false);
            Ticket ticket = window.begin();
            insert(c, 1);
            fault = "fail";
            c.commit();
            events.add("logical-success");
            ticket.end();
            assertFalse(window.clear());
            System.out.println("order " + events);
            assertEquals(java.util.Arrays.asList("physical-failure", "before-b-clear=false",
                    "listener-routes=1", "logical-success"), events);
            assertTrue(cluster.getBalancer().contains(db[0]));
            checkIds(1, 0);
        }
    }

    private void stopRace() throws Exception {
        boolean verified = false;
        try (Connection first = pool.getConnection(); Connection second = pool.getConnection()) {
            fault = "stop";
            Ticket inFlight = window.begin();
            Future<?> write = workers.submit(() -> {
                PreparedStatement statement = first.prepareStatement("INSERT INTO LAB(ID) VALUES(?)");
                try {
                    statement.setInt(1, 1);
                    assertEquals(1, statement.executeUpdate());
                    inFlight.end();
                } finally {
                    try { statement.close(); }
                    catch (SQLException e) {
                        if (!e.getMessage().contains("is not active")) throw e;
                        System.out.println("late statement close: " + e.getMessage());
                    }
                }
                return null;
            });
            try {
                awaitSignal(entered);
                Future<?> stop = workers.submit(() -> { Driver.stop(id); return null; });
                try {
                    awaitSignal(stopping);
                    assertFalse(cluster.isActive());
                    assertFalse(window.clear());
                    assertFalse(window.freeze());
                    assertNull(window.begin());
                    try { insert(second, 2); fail("new write admitted after stop"); }
                    catch (SQLException expected) {
                        assertTrue(expected.getMessage().contains("is not active"));
                        System.out.println("rejected " + expected.getMessage());
                    }
                    checkIds(0, 0);
                    resume.countDown();
                    write.get(10, TimeUnit.SECONDS);
                    checkIds(1, 1);
                    System.out.println("stop late write visible on both databases");
                    assertFalse(window.clear());
                } finally { finishStop.countDown(); }
                stop.get(10, TimeUnit.SECONDS);
                verified = true;
            } finally { resume.countDown(); finishStop.countDown(); }
        } catch (SQLException e) {
            if (!verified || !"Cannot close connection (isClosed check failed)".equals(e.getMessage())
                    || !(e.getCause() instanceof SQLException) || !e.getCause().getMessage().contains("is not active"))
                throw e;
            for (Throwable other : e.getSuppressed()) assertEquals(e.getMessage(), other.getMessage());
            System.out.println("pool close errors=" + (1 + e.getSuppressed().length));
        }
    }

    private void freezeFirst() throws Exception {
        try (Connection c = pool.getConnection()) {
            CountDownLatch ready = new CountDownLatch(1);
            Future<Boolean> request = workers.submit(() -> {
                ready.countDown();
                awaitSignal(resume);
                Ticket ticket = window.begin();
                if (ticket == null) return false;
                insert(c, 2);
                ticket.end();
                return true;
            });
            awaitSignal(ready);
            assertTrue(window.freeze());
            resume.countDown();
            assertFalse(request.get(10, TimeUnit.SECONDS));
            checkIds(0, 0);
        }
    }

    private void runCase(String scenario) throws Exception {
        observeIsolation = true;
        start(false);
        pool.setMaxTotal(2);
        switch (scenario) {
            case "overlap": twoConnections(false); break;
            case "late": twoConnections(true); break;
            case "remove": removalOrder(); break;
            case "stop": stopRace(); break;
            case "freeze": freezeFirst(); break;
            default: throw new AssertionError(scenario);
        }
        pool.close();
        awaitEmpty();
    }
    @Override public void close() throws Exception {
        resume.countDown();
        finishStop.countDown();
        workers.shutdownNow();
        try { assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS)); }
        finally { super.close(); }
    }
    public static void main(String[] args) throws Exception {
        for (String name : new String[]{"overlap","late","remove","stop","freeze"}) {
            try (H2WriteRaceLab lab = new H2WriteRaceLab()) { lab.runCase(name); }
            System.out.println("verified " + name);
        }
    }
}
