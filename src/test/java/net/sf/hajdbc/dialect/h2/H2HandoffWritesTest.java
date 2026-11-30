package net.sf.hajdbc.dialect.h2;

import java.sql.SQLException;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import net.sf.hajdbc.Database;
import net.sf.hajdbc.MockDatabase;
import net.sf.hajdbc.ExceptionType;
import net.sf.hajdbc.invocation.InvocationStrategy;
import net.sf.hajdbc.invocation.Invoker;
import net.sf.hajdbc.sql.ProxyFactory;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class H2HandoffWritesTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();
  private final H2HandoffWrites writes = new H2HandoffWrites(new HashSet<>(Arrays.asList("A", "B")));
  private final H2HandoffWrites.ConnectionWrites connection = writes.connection();
  @SuppressWarnings("unchecked")
  private final ProxyFactory<Void, MockDatabase, Object, SQLException> factory = mock(ProxyFactory.class);

  private static final InvocationStrategy EACH = new InvocationStrategy() {
    @Override public <Z, D extends Database<Z>, T, R, E extends Exception> SortedMap<D, R> invoke(
        ProxyFactory<Z, D, T, E> proxy, Invoker<Z, D, T, R, E> invoker) throws E {
      SortedMap<D, R> result = new TreeMap<>();
      for (Map.Entry<D, T> entry : proxy.entries()) {
        result.put(entry.getKey(), invoker.invoke(entry.getKey(), entry.getValue()));
      }
      return result;
    }
  };

  private void participants(String... ids) {
    Map<MockDatabase, Object> map = new LinkedHashMap<>();
    for (String id : ids) map.put(new MockDatabase(id), new Object());
    when(factory.entries()).thenReturn(map.entrySet());
  }

  private void invoke(boolean manual, boolean terminal) throws SQLException {
    connection.track(EACH, manual, terminal).invoke(factory, (db, value) -> {
      assertFalse(writes.trySeal(writes.revision()));
      return value;
    });
  }

  @Test public void standbyCannotArmOverAnActiveWriteOrAnUnfinishedTransaction() throws Exception {
    Path path = temporary.getRoot().toPath().resolve("state");
    Map<String, String> identities = new LinkedHashMap<>();
    identities.put("A", String.join("", java.util.Collections.nCopies(64, "a")));
    identities.put("B", String.join("", java.util.Collections.nCopies(64, "b")));
    H2RecoveryStore.initialize(path, "cluster", "B", identities, identities.keySet());
    String operation = java.util.UUID.randomUUID().toString();
    participants("A", "B");
    try (H2RecoveryStore store = new H2RecoveryStore(path, "cluster", "B", identities)) {
      try (AutoCloseable ddl = writes.beginStartupDdl(store)) {
        assertBusyStandby(store, operation);
        try {
          writes.openWindow(store, 1, operation, true);
          fail("An in-flight startup DDL must also block source preparation");
        } catch (IOException expected) { assertTrue(expected.getMessage().contains("outstanding")); }
      }
      connection.track(EACH, false, false).invoke(factory, (db, value) -> {
        assertBusyStandby(store, operation);
        return value;
      });
      invoke(true, false);
      assertBusyStandby(store, operation);
      invoke(false, true);
      writes.openWindow(store, 1, operation, false);
      when(factory.getExceptionFactory()).thenReturn(ExceptionType.SQL.<SQLException>getExceptionFactory());
      try {
        invoke(false, false);
        fail("Prepared standby accepted a local write");
      } catch (SQLException expected) { assertTrue(expected.getMessage().contains("sealed")); }
    }
  }

  private void assertBusyStandby(H2RecoveryStore store, String operation) {
    try {
      writes.openWindow(store, 1, operation, false);
      fail("Active local write or transaction must prevent preparing the standby");
    } catch (IOException expected) { assertTrue(expected.getMessage().contains("outstanding")); }
    assertEquals("IDLE", store.handoffPhase());
  }

  @Test public void explicitTransactionSpansCallsUntilBothParticipantsFinish() throws Exception {
    participants("A", "B");
    long baseline = writes.revision();
    invoke(true, false);
    invoke(false, false);
    assertTrue(writes.beginDrain(baseline));
    assertFalse(writes.trySeal(baseline));
    when(factory.getExceptionFactory()).thenReturn(ExceptionType.SQL.<SQLException>getExceptionFactory());
    try {
      invoke(true, false);
      fail("New statements must not enter while existing transactions drain");
    } catch (SQLException expected) {
      assertTrue(expected.getMessage().contains("sealed"));
    }
    invoke(false, true);
    assertTrue(writes.trySeal(baseline));
  }

  @Test public void successfulSingleNodeResponseInvalidatesEarlierQualification() throws Exception {
    participants("A");
    long baseline = writes.revision();
    invoke(false, false);
    participants("A", "B");
    invoke(false, false);
    assertFalse(writes.beginDrain(baseline));
    assertFalse(writes.trySeal(baseline));
  }

  @Test(timeout = 10000) public void rejoinDefersForPhysicalCallsAndTransactionsAndWakesWaitingWrites() throws Exception {
    participants("A", "B");
    connection.track(EACH, false, false).invoke(factory, (db, value) -> {
      assertFalse(writes.beginRejoin());
      return value;
    });
    invoke(true, false);
    assertFalse(writes.beginRejoin());
    invoke(false, true);
    assertTrue(writes.beginRejoin());
    java.util.concurrent.CountDownLatch submitting = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.FutureTask<Void> next = new java.util.concurrent.FutureTask<>(() -> {
      submitting.countDown();
      invoke(false, false);
      return null;
    });
    Thread client = new Thread(next);
    client.start();
    try {
      assertTrue(submitting.await(2, java.util.concurrent.TimeUnit.SECONDS));
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
      while (client.getState() != Thread.State.WAITING && !next.isDone() && System.nanoTime() < deadline) Thread.yield();
      assertEquals(Thread.State.WAITING, client.getState());
      writes.endRejoin();
      next.get(2, java.util.concurrent.TimeUnit.SECONDS);
    } finally {
      writes.endRejoin();
      client.join(2000);
    }
    assertFalse(client.isAlive());
  }

  @Test public void resultComparisonCanRemoveAReplicaAfterBothJdbcCallsSucceeded() throws Exception {
    participants("A", "B");
    long baseline = writes.revision();
    H2HandoffWrites.TrackedStrategy strategy = (H2HandoffWrites.TrackedStrategy) connection.track(EACH, false, false);
    strategy.invokeAndFinish(factory, (db, object) -> object, (original, results) -> {
      assertSame(EACH, original);
      assertTrue(writes.beginDrain(baseline));
      assertFalse(writes.trySeal(baseline));
      results.remove(results.lastKey());
      return null;
    });
    assertFalse(writes.trySeal(baseline));
  }

  @Test public void failedCommitDoesNotReleaseTransactionAndCloseInvalidatesEvidence() throws Exception {
    participants("A", "B");
    invoke(true, false);
    SQLException failure = new SQLException("commit outcome unknown");
    try {
      connection.track(EACH, false, true).invoke(factory, (db, value) -> {
        if ("B".equals(db.getId())) throw failure;
        return value;
      });
      fail();
    } catch (SQLException actual) {
      assertSame(failure, actual);
    }
    long afterFailure = writes.revision();
    assertTrue(writes.beginDrain(afterFailure));
    assertFalse(writes.trySeal(afterFailure));
    connection.close();
    assertFalse(writes.trySeal(afterFailure));
  }
}
