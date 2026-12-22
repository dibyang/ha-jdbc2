package net.sf.hajdbc.sql;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.Lock;
import static org.junit.Assert.*;

/** Observe the HA proxy below DBCP. A successful probe means snapshot exclusion was absent. */
public final class H2WriteEntryLab extends H2DbcpLab {
    private final List<Boolean> available = new ArrayList<>();
    private volatile boolean sampling;

    private synchronized void probe() {
        Lock snapshot = cluster.getLockManager().writeLock(null);
        boolean acquired = snapshot.tryLock();
        if (acquired) snapshot.unlock();
        available.add(acquired);
    }

    @Override <T> T observe(Class<T> api, T actual, int index) {
        T base = super.observe(api, actual, index);
        if (api != Connection.class && !Statement.class.isAssignableFrom(api)) return base;
        return api.cast(Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{api}, (p, m, args) -> {
            if (sampling && m.getName().startsWith("execute")) probe();
            Object result;
            try { result = m.invoke(base, args); }
            catch (InvocationTargetException failure) { throw failure.getCause(); }
            if (result instanceof CallableStatement) return observe(CallableStatement.class, (CallableStatement) result, index);
            if (result instanceof PreparedStatement) return observe(PreparedStatement.class, (PreparedStatement) result, index);
            if (result instanceof Statement) return observe(Statement.class, (Statement) result, index);
            return result;
        }));
    }

    private void runCase(String mode) throws Exception {
        boolean control = mode.endsWith("Control");
        observeIsolation = !control;
        start(false);
        try (Connection borrowed = pool.getConnection()) {
            assertTrue(borrowed.getAutoCommit());
            Connection c = control ? borrowed : last();
            String sql = "INSERT INTO LAB VALUES (1)";
            try (Statement s = c.createStatement(); PreparedStatement ps = c.prepareStatement(sql)) {
                sampling = true;
                switch (mode) {
                    case "execute": s.execute(sql); break;
                    case "update": s.executeUpdate(sql); break;
                    case "prepared": ps.executeUpdate(); break;
                    case "batch": s.addBatch(sql); s.executeBatch(); break;
                    case "large": s.executeLargeUpdate(sql); break;
                    case "preparedLarge": ps.executeLargeUpdate(); break;
                    case "largeBatch": s.addBatch(sql); s.executeLargeBatch(); break;
                    case "query": case "queryControl":
                        try (ResultSet rs = s.executeQuery("SELECT ID FROM FINAL TABLE (" + sql + ")")) {
                            assertTrue(rs.next());
                            assertEquals(1, rs.getInt(1));
                        }
                        break;
                    case "preparedQueryControl":
                        try (PreparedStatement q = c.prepareStatement("SELECT ID FROM FINAL TABLE (" + sql + ")");
                             ResultSet rs = q.executeQuery()) {
                            assertTrue(rs.next());
                            assertEquals(1, rs.getInt(1));
                        }
                        break;
                    case "unwrapControl":
                        Connection raw = last().unwrap(org.h2.jdbc.JdbcConnection.class);
                        try (Statement nativeStatement = raw.createStatement()) {
                            assertEquals(1, nativeStatement.executeUpdate(sql));
                        }
                        break;
                    default: throw new AssertionError(mode);
                }
                sampling = false;
            }
            String visible = rows();
            System.out.println("entry " + mode + " snapshotAvailable=" + available + " rows=" + visible);
            if (!control) assertFalse(available.isEmpty());
            if ("query".equals(mode) || control) {
                assertTrue("1:0".equals(visible) || "0:1".equals(visible) || "1:1".equals(visible));
                if (!"1:1".equals(visible)) System.out.println("DIVERGENCE " + mode + " " + visible);
            } else {
                assertEquals("1:1", visible);
                assertEquals(2, available.size());
            }
            if (mode.matches("execute|update|prepared|batch")) assertFalse(available.contains(true));
        }
        pool.close();
        awaitEmpty();
    }

    public static void main(String[] args) throws Exception {
        for (String mode : new String[]{"execute","update","prepared","batch","large","preparedLarge","largeBatch",
                "query","queryControl","preparedQueryControl","unwrapControl"})
            try (H2WriteEntryLab lab = new H2WriteEntryLab()) { lab.runCase(mode); }
    }
}
