package net.sf.hajdbc.dialect.h2;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import net.sf.hajdbc.LocalDatabaseTestSupport;
import net.sf.hajdbc.cache.simple.SimpleDatabaseMetaDataCacheFactory;
import net.sf.hajdbc.durability.none.NoDurabilityFactory;
import net.sf.hajdbc.sql.DataSourceDatabase;
import net.sf.hajdbc.sql.DataSourceDatabaseClusterConfiguration;
import net.sf.hajdbc.sql.DataSourceProxyFactory;
import net.sf.hajdbc.sql.DatabaseClusterImpl;
import net.sf.hajdbc.state.distributed.DistributedManager;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
import net.sf.hajdbc.state.simple.SimpleStateManagerFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** 用两个独立的内存 H2 验证交接登记覆盖实际 HA-JDBC 连接、语句和保存点。 */
public class H2PlannedHandoffJdbcTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final String name = "handoff-" + UUID.randomUUID();
  private Connection first, second;
  private DatabaseClusterImpl<DataSource, DataSourceDatabase> cluster;
  private H2RecoveryStore store;
  private H2HandoffWrites writes;
  private DataSource proxy;

  @Before public void open() throws Exception {
    DataSourceDatabase a = database("A", LocalDatabaseTestSupport.localIp());
    DataSourceDatabase b = database("B", LocalDatabaseTestSupport.remoteIp());
    first = a.getConnectionSource().getConnection();
    second = b.getConnectionSource().getConnection();
    for (Connection observer : Arrays.asList(first, second)) {
      try (Statement statement = observer.createStatement()) {
        statement.execute("CREATE TABLE ITEMS (ID INT PRIMARY KEY, N INT NOT NULL)");
        statement.executeUpdate("INSERT INTO ITEMS VALUES (1, 10)");
      }
    }
    DataSourceDatabaseClusterConfiguration config = new DataSourceDatabaseClusterConfiguration();
    config.setDatabases(Arrays.asList(a, b));
    config.setDialectFactory(new H2DialectFactory());
    config.setDatabaseMetaDataCacheFactory(new SimpleDatabaseMetaDataCacheFactory());
    config.setStateManagerFactory(new SimpleStateManagerFactory());
    config.setDurabilityFactory(new NoDurabilityFactory());
    config.setMBeanRegistrar(null);
    @SuppressWarnings("unchecked")
    DistributedStateManager<DataSource, DataSourceDatabase> state = mock(DistributedStateManager.class);
    cluster = new DatabaseClusterImpl<DataSource, DataSourceDatabase>(name, config, null) {
      @Override public DistributedManager<DataSource, DataSourceDatabase> getDistributedManager() { return state; }
    };
    cluster.start();
    assertEquals(2, cluster.getBalancer().size());
    Map<String, String> identities = new HashMap<>();
    identities.put("A", String.join("", Collections.nCopies(64, "a")));
    identities.put("B", String.join("", Collections.nCopies(64, "b")));
    Path path = temporary.getRoot().toPath().resolve("recovery");
    H2RecoveryStore.initialize(path, name, "A", identities, identities.keySet());
    store = new H2RecoveryStore(path, name, "A", identities);
    when(state.getDatabaseCluster()).thenReturn(cluster);
    String key = "ha-jdbc.h2-planned-handoff";
    String previous = System.setProperty(key, "true");
    try {
      H2RecoveryCoordinator<DataSource, DataSourceDatabase> coordinator =
          new H2RecoveryCoordinator<>(store, null, state, null);
      when(state.getExtContext(H2RecoveryCoordinator.class.getName())).thenReturn(coordinator);
      writes = coordinator.handoffWrites();
    } finally {
      if (previous == null) System.clearProperty(key); else System.setProperty(key, previous);
    }
    proxy = new DataSourceProxyFactory(cluster).createProxy();
  }

  private DataSourceDatabase database(String id, String ip) {
    DataSourceDatabase database = new DataSourceDatabase();
    database.setId(id);
    database.setIp(ip);
    database.setLocation("org.h2.jdbcx.JdbcDataSource");
    database.setProperty("URL", "jdbc:h2:mem:" + name + "-" + id);
    database.setProperty("user", "sa");
    database.setProperty("password", "");
    return database;
  }

  @After public void close() throws Exception {
    try {
      if (cluster != null) cluster.stop();
    } finally {
      try (Connection a = first; Connection b = second; H2RecoveryStore owned = store) {
        // 释放最后两个 H2 连接会销毁本例的内存库。
      }
    }
  }

  private int sum(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
         ResultSet rows = statement.executeQuery("SELECT SUM(N) FROM ITEMS")) {
      assertTrue(rows.next());
      return rows.getInt(1);
    }
  }

  @Test public void offlineTargetCanOnlyUseCurrentSourceWindowAndDelayedRetryCannotStartNewRecovery() throws Exception {
    H2RecoveryCoordinator<?, ?> coordinator = H2RecoveryCoordinator.get(cluster);
    String firstWindow = UUID.randomUUID().toString();
    String nextWindow = UUID.randomUUID().toString();
    assertNull(coordinator.sourceWindowFor("B"));
    // 这里独立测试恢复入口的窗口保护；双进程用例覆盖实际的发现和成员应答。
    java.lang.reflect.Field discovered = H2RecoveryCoordinator.class.getDeclaredField("discovered");
    discovered.setAccessible(true);
    discovered.setBoolean(coordinator, true);
    assertNull(coordinator.sourceWindowFor("B"));
    store.armSource(1, firstWindow);
    assertNull(coordinator.sourceWindowFor("A"));
    assertNull(coordinator.sourceWindowFor("unknown"));
    String captured = coordinator.sourceWindowFor("B");
    assertEquals("1:" + firstWindow, captured);
    store.revokeSource(1, firstWindow);
    assertNull(coordinator.sourceWindowFor("B"));
    store.armSource(2, nextWindow);
    assertEquals("2:" + nextWindow, coordinator.sourceWindowFor("B"));
    try {
      coordinator.synchronize("B", () -> fail("stale request reached recovery"), captured);
      fail("stale request was accepted");
    } catch (java.io.IOException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().contains("window has changed"));
    }
    assertEquals(10, sum(second));
  }

  @Test public void cancellationMustPersistAndRemoveStandbyBeforeReopeningWrites() throws Exception {
    String operation = UUID.randomUUID().toString();
    store.armSource(1, operation);
    writes.beginSourceDrain(store, operation, writes.revision());
    try {
      writes.cancelSource(store, 2, operation, () -> fail("wrong window removed a route"));
      fail("wrong window cancelled");
    } catch (java.io.IOException expected) {
      assertEquals("SOURCE_DRAINING", store.handoffPhase());
    }
    try {
      writes.cancelSource(store, 1, operation, () -> { throw new IllegalStateException("remove failed"); });
      fail("failed removal reopened writes");
    } catch (IllegalStateException expected) {
      assertEquals("SOURCE_REVOKED", store.handoffPhase());
    }
    try (Connection connection = proxy.getConnection(); Statement statement = connection.createStatement()) {
      try {
        statement.executeUpdate("UPDATE ITEMS SET N=N+1");
        fail("writes reopened before route removal");
      } catch (SQLException expected) {
        assertEquals(10, sum(first));
      }
      writes.cancelSource(store, 1, operation, () -> cluster.retainCancelledHandoffSource(operation, "A"));
      assertEquals(1, statement.executeUpdate("UPDATE ITEMS SET N=N+1"));
      assertEquals(11, sum(first));
      assertEquals(10, sum(second));
      assertFalse(store.allowsActivation("B"));
    }
  }

  @Test public void managerStartupDdlCanFinishBeforeArmingButItsPreparedHandleCannotExecuteInTheWindow() throws Exception {
    String ddl = "create table if not exists disk_io_hour (`id` bigint(20) unsigned NOT NULL PRIMARY KEY, "
        + "`name` varchar(256), `outb` bigint(20) unsigned NOT NULL, `hour` int(10) unsigned)";
    for (Connection observer : Arrays.asList(first, second)) {
      try (Statement sql = observer.createStatement()) { sql.execute("SET MODE MySQL"); }
    }
    String operation = UUID.randomUUID().toString();
    try (Connection client = proxy.getConnection(); PreparedStatement startup = client.prepareStatement(ddl);
         Statement sql = client.createStatement()) {
      client.setAutoCommit(false);
      sql.executeUpdate("INSERT INTO ITEMS VALUES(2,1)");
      assertEquals(0, startup.executeUpdate());
      assertEquals(11, sum(first));
      assertEquals(11, sum(second));
      // DDL 已隐式提交；显式事务边界仍须由调用者收口，开窗时不能漏计。
      try {
        writes.openWindow(store, 1, operation, true);
        fail("Explicit transaction is still registered");
      } catch (java.io.IOException expected) { assertTrue(expected.getMessage().contains("outstanding")); }
      client.commit();
      writes.openWindow(store, 1, operation, true);
      try {
        startup.executeUpdate();
        fail("Prepared DDL entered an open source window");
      } catch (SQLException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("Startup DDL")); }
      try {
        sql.executeUpdate(ddl);
        fail("Statement DDL entered an open source window");
      } catch (SQLException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("Startup DDL")); }
      try {
        startup.execute();
        fail("Alternative execution method bypassed the gate");
      } catch (SQLException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("Untracked")); }
    }
  }

  @Test public void savepointRollbackKeepsTransactionRegisteredUntilBothPhysicalCommits() throws Exception {
    long baseline = writes.revision();
    try (Connection connection = proxy.getConnection(); Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try (PreparedStatement insert = connection.prepareStatement("INSERT INTO ITEMS VALUES (?, ?)")) {
        for (int id : Arrays.asList(2, 3)) {
          insert.setInt(1, id);
          insert.setInt(2, id);
          insert.addBatch();
        }
        assertArrayEquals(new int[]{1, 1}, insert.executeBatch());
      }
      Savepoint savepoint = connection.setSavepoint();
      statement.executeUpdate("INSERT INTO ITEMS VALUES (4, 100)");
      connection.rollback(savepoint);
      connection.setAutoCommit(false);
      assertEquals(10, sum(first));
      assertEquals(10, sum(second));
      assertTrue(writes.beginDrain(baseline));
      assertFalse(writes.trySeal(baseline));
      connection.commit();
      assertEquals(15, sum(first));
      assertEquals(15, sum(second));
      assertTrue(writes.trySeal(baseline));
    }
  }

  @Test public void preparingStandbyRejectsExplicitTransactionAndClosesExistingClientConnectionToWrites() throws Exception {
    String window = UUID.randomUUID().toString();
    try (Connection client = proxy.getConnection(); Statement statement = client.createStatement()) {
      client.setAutoCommit(false);
      try {
        writes.openWindow(store, 1, window, false);
        fail("Explicit client transaction was still open");
      } catch (java.io.IOException expected) { assertTrue(expected.getMessage().contains("outstanding")); }
      client.rollback();
      writes.openWindow(store, 1, window, false);
      try {
        statement.executeUpdate("INSERT INTO ITEMS VALUES (2, 50)");
        fail("Standby must reject new writes through existing HA connections");
      } catch (SQLException expected) { assertTrue(expected.getMessage(), expected.getMessage().contains("sealed")); }
      assertEquals(10, sum(first));
      assertEquals(10, sum(second));
    }
  }

  @Test public void sameSqlDifferentUpdateCountsRemovesBackupAndInvalidatesBaseline() throws Exception {
    long baseline = writes.revision();
    try (Statement outOfBand = second.createStatement()) {
      outOfBand.executeUpdate("DELETE FROM ITEMS");
    }
    try (Connection connection = proxy.getConnection(); Statement statement = connection.createStatement()) {
      assertEquals(1, statement.executeUpdate("UPDATE ITEMS SET N = 11 WHERE ID = 1"));
      assertEquals(Collections.singleton("A"), cluster.getActiveDatabases());
      assertEquals(11, sum(first));
      assertEquals(0, sum(second));
      assertFalse(writes.beginDrain(baseline));
      long afterMismatch = writes.revision();
      assertEquals(1, statement.executeUpdate("UPDATE ITEMS SET N = 12 WHERE ID = 1"));
      assertEquals(12, sum(first));
      assertEquals(0, sum(second));
      assertFalse(writes.beginDrain(afterMismatch));
    }
  }
}
