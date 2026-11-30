package net.sf.hajdbc.sql;

import java.lang.reflect.Method;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Wrapper;
import java.util.concurrent.Executor;
import javax.sql.XADataSource;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.MockDatabase;
import net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator;
import net.sf.hajdbc.dialect.h2.H2RecoveryStore;
import net.sf.hajdbc.invocation.InvocationStrategy;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class H2HandoffJdbcAccessTest {
  @Rule public final TemporaryFolder temp = new TemporaryFolder();
  private static final H2HandoffJdbcAccess.Untracked BLOCKED = () -> { throw new SQLException("untracked"); };
  private static final H2HandoffJdbcAccess.Call NEVER = () -> { throw new AssertionError("Physical driver was invoked"); };

  @Test public void startupCreationAcceptsOnlySimpleColumnsAndOneStatement() {
    assertTrue(H2HandoffJdbcAccess.startupTable("create table if not exists io0(`name` varchar(256), `inb` bigint(20) unsigned NOT NULL)"));
    for (String sql : new String[]{"create table if not exists io0 as select my_func()",
        "create table if not exists io0(`name` varchar(256) default my_func())",
        "create table if not exists io0(`name` varchar(256)); CALL my_func()",
        "create table if not exists io0(`name` varchar(256), check(my_func()=1))"}) {
      assertFalse(sql, H2HandoffJdbcAccess.startupTable(sql));
    }
  }

  @Test public void standardUnwrapReturnsHaObjectAndVendorEscapeCannotCrossAnOpenWindow() throws Throwable {
    Connection safe = mock(Connection.class);
    Method unwrap = Wrapper.class.getMethod("unwrap", Class.class);
    assertTrue(H2HandoffJdbcAccess.inspect(unwrap));
    assertSame(safe, H2HandoffJdbcAccess.invoke(safe, unwrap, new Object[] { Connection.class }, BLOCKED, NEVER));
    try {
      H2HandoffJdbcAccess.invoke(safe, unwrap, new Object[] { Vendor.class }, BLOCKED, () -> new Vendor());
      fail();
    } catch (SQLException expected) { assertEquals("untracked", expected.getMessage()); }
  }

  @Test public void opaqueOrAsynchronousOperationsAreStoppedBeforeTheDriver() throws Throwable {
    for (Method method : new Method[] {Connection.class.getMethod("prepareCall", String.class),
        Connection.class.getMethod("abort", Executor.class), XADataSource.class.getMethod("getXAConnection")}) {
      assertTrue(H2HandoffJdbcAccess.inspect(method));
      try {
        H2HandoffJdbcAccess.invoke(null, method, null, BLOCKED, NEVER);
        fail(method.toString());
      } catch (SQLException expected) { assertEquals("untracked", expected.getMessage()); }
    }
  }

  @Test public void opaqueSqlIsGuardedAcrossPreparedAndStatementEntryPoints() throws Throwable {
    Method prepare = Connection.class.getMethod("prepareStatement", String.class);
    Method query = Statement.class.getMethod("executeQuery", String.class);
    Method execute = Statement.class.getMethod("execute", String.class);
    for (String sql : new String[] {"/*hibernate*/ CALL WRITE_DATA()", "SET /*c*/ AUTOCOMMIT TRUE",
        "SELECT 1; DELETE FROM users", "SELECT NEXT VALUE FOR SEQ", "SELECT csvwrite('a','b')",
        "SELECT * FROM FINAL TABLE (INSERT INTO t VALUES (1))"}) {
      for (Method method : new Method[] {prepare, query, execute}) {
        assertTrue(H2HandoffJdbcAccess.inspect(method));
        try {
          H2HandoffJdbcAccess.invoke(null, method, new Object[] {sql}, BLOCKED, NEVER);
          fail(method.getName() + " allowed " + sql);
        } catch (SQLException expected) { assertEquals("untracked", expected.getMessage()); }
      }
    }
    assertEquals("ok", H2HandoffJdbcAccess.invoke(null, prepare,
        new Object[] {"/* Hibernate SQL */ update t set v='file_write;--' where id=?;"}, BLOCKED, () -> "ok"));
    assertNull(H2HandoffJdbcAccess.invoke(null, query,
        new Object[] {"/* h */ select '--;/*x*/' from t;"}, BLOCKED, () -> null));
  }

  @Test public void metadataCursorAllowsRowsAndCloseButNeverExposesThePhysicalStatementOrLocator() throws Throwable {
    ResultSet physical = mock(ResultSet.class);
    when(physical.next()).thenReturn(true);
    when(physical.getString(1)).thenReturn("TABLE_NAME");
    when(physical.getObject(1)).thenReturn(7);
    when(physical.getBlob(2)).thenReturn(mock(Blob.class));
    when(physical.getStatement()).thenReturn(mock(Statement.class));
    Method metadata = DatabaseMetaData.class.getMethod("getTables", String.class, String.class, String.class, String[].class);
    assertTrue(H2HandoffJdbcAccess.inspect(metadata));
    ResultSet safe = (ResultSet) H2HandoffJdbcAccess.invoke(null, metadata, null, BLOCKED, () -> physical);
    assertNotSame(physical, safe);
    assertTrue(safe.next());
    assertEquals("TABLE_NAME", safe.getString(1));
    assertEquals(7, safe.getObject(1));
    assertSame(safe, safe.unwrap(ResultSet.class));
    reject(safe::getStatement);
    reject(() -> safe.getBlob(2));
    reject(safe::updateRow);
    verify(physical, never()).updateRow();
    safe.close();
    verify(physical).close();
  }

  @Test public void generatedKeysReturnsTheOriginalHaStatementAndGenericLocatorIsNotHandedOut() throws Throwable {
    ResultSet physical = mock(ResultSet.class);
    Statement safeStatement = mock(Statement.class);
    Method keys = Statement.class.getMethod("getGeneratedKeys");
    ResultSet safe = (ResultSet) H2HandoffJdbcAccess.invoke(safeStatement, keys, null, BLOCKED, () -> physical);
    assertSame(safeStatement, safe.getStatement());
    verify(physical, never()).getStatement();
    Method getObject = ResultSet.class.getMethod("getObject", int.class);
    try {
      H2HandoffJdbcAccess.invoke(safe, getObject, new Object[] {1}, BLOCKED, () -> mock(Blob.class));
      fail();
    } catch (SQLException expected) { assertEquals("untracked", expected.getMessage()); }
    assertEquals("text", H2HandoffJdbcAccess.invoke(safe, getObject, new Object[] {1}, BLOCKED, () -> "text"));
  }

  private interface Operation { void run() throws SQLException; }
  private static void reject(Operation operation) throws SQLException {
    try { operation.run(); fail(); }
    catch (SQLException expected) { assertEquals("untracked", expected.getMessage()); }
  }
  private static final class Vendor {}

  @SuppressWarnings("unchecked")
  @Test public void largeStatementAndPreparedWritesUseTheSameTransactionEntryWhenEnabled() throws Exception {
    DatabaseCluster<Void, MockDatabase> cluster = mock(DatabaseCluster.class);
    DistributedStateManager<Void, MockDatabase> state = mock(DistributedStateManager.class);
    when(cluster.getDistributedManager()).thenReturn(state);
    when(state.getDatabaseCluster()).thenReturn(cluster);
    AbstractStatementProxyFactory<Void, MockDatabase, Statement> statements = mock(AbstractStatementProxyFactory.class);
    PreparedStatementProxyFactory<Void, MockDatabase> prepared = mock(PreparedStatementProxyFactory.class);
    TransactionContext<Void, MockDatabase> tx = mock(TransactionContext.class);
    Connection connection = mock(Connection.class);
    when(statements.getParentProxy()).thenReturn(connection);
    when(prepared.getParentProxy()).thenReturn(connection);
    when(statements.getTransactionContext()).thenReturn(tx);
    when(prepared.getTransactionContext()).thenReturn(tx);
    when(statements.getDatabaseCluster()).thenReturn(cluster);
    when(prepared.getDatabaseCluster()).thenReturn(cluster);
    StatementInvocationHandler<Void, MockDatabase> statementHandler = new StatementInvocationHandler<>(statements);
    PreparedStatementInvocationHandler<Void, MockDatabase> preparedHandler = new PreparedStatementInvocationHandler<>(prepared);
    Method batch = Statement.class.getMethod("executeLargeBatch");
    Method update = Statement.class.getMethod("executeLargeUpdate", String.class);
    Method preparedUpdate = PreparedStatement.class.getMethod("executeLargeUpdate");
    // 缺少 coordinator 的普通集群继续使用原分发策略。
    statementHandler.getInvocationStrategy(null, batch);
    verifyZeroInteractions(tx);
    Map<String, String> ids = new HashMap<>();
    ids.put("A", String.join("", Collections.nCopies(64, "a")));
    ids.put("B", String.join("", Collections.nCopies(64, "b")));
    Path directory = temp.getRoot().toPath().resolve("state");
    H2RecoveryStore.initialize(directory, "test", "A", ids, ids.keySet());
    String flag = "ha-jdbc.h2-planned-handoff", previous = System.getProperty(flag);
    try (H2RecoveryStore store = new H2RecoveryStore(directory, "test", "A", ids)) {
      System.setProperty(flag, "true");
      H2RecoveryCoordinator<Void, MockDatabase> coordinator = new H2RecoveryCoordinator<>(store, null, state, null);
      when(state.getExtContext(H2RecoveryCoordinator.class.getName())).thenReturn(coordinator);
      statementHandler.getInvocationStrategy(null, update, "update t set v=2");
      statementHandler.getInvocationStrategy(null, batch);
      preparedHandler.getInvocationStrategy(null, preparedUpdate);
      verify(tx, times(3)).start(any(InvocationStrategy.class), same(connection));
    } finally {
      if (previous == null) System.clearProperty(flag); else System.setProperty(flag, previous);
    }
  }
}
