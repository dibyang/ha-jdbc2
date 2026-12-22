package net.sf.hajdbc.sql;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import net.sf.hajdbc.balancer.load.LoadBalancer;
import net.sf.hajdbc.dialect.h2.H2Dialect;
import net.sf.hajdbc.durability.none.NoDurability;
import net.sf.hajdbc.io.simple.SimpleInputSinkStrategy;
import net.sf.hajdbc.lock.LockManager;
import net.sf.hajdbc.tx.SimpleTransactionIdentifierFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** 真实 H2 双库锁竞争。用独立连接观察提交结果，模拟集群只提供路由与执行器。 */
@SuppressWarnings("unchecked")
public class H2WriteGuardTest
{
	private final DatabaseClusterImpl<java.sql.Driver, DriverDatabase> cluster = mock(DatabaseClusterImpl.class);
	private final DriverDatabase a = new DriverDatabase();
	private final DriverDatabase b = new DriverDatabase();
	private final Map<DriverDatabase, Connection> connections = new LinkedHashMap<>();
	private final Map<DriverDatabase, Connection> observers = new LinkedHashMap<>();
	private final ExecutorService executor = Executors.newFixedThreadPool(2);
	private LoadBalancer<java.sql.Driver, DriverDatabase> route;
	private Connection proxy;
	private final ReentrantReadWriteLock admission = new ReentrantReadWriteLock();

	@Before
	public void start() throws Exception
	{
		a.setId("a");
		b.setId("b");
		for (DriverDatabase db : new DriverDatabase[] { a, b })
		{
			String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";LOCK_TIMEOUT=150";
			connections.put(db, DriverManager.getConnection(url));
			Connection observer = DriverManager.getConnection(url);
			observers.put(db, observer);
			try (Statement s = observer.createStatement())
			{
				s.execute("CREATE TABLE t(id INT PRIMARY KEY, v INT)");
				s.execute("INSERT INTO t VALUES(1,0),(2,0)");
			}
		}
		connectProxy();
	}

	private void connectProxy() throws SQLException
	{
		route = new LoadBalancer<>(connections.keySet());
		when(cluster.getBalancer()).thenReturn(route);
		when(cluster.getExecutor()).thenReturn(executor);
		when(cluster.getTransactionMode()).thenReturn(TransactionModeEnum.PARALLEL);
		when(cluster.getDialect()).thenReturn(new H2Dialect());
		when(cluster.getDurability()).thenReturn(new NoDurability<>());
		doReturn(new SimpleTransactionIdentifierFactory()).when(cluster).getTransactionIdentifierFactory();
		doReturn(new SimpleInputSinkStrategy()).when(cluster).getInputSinkStrategy();
		LockManager locks = mock(LockManager.class);
		when(locks.readLock(null)).thenReturn(admission.readLock());
		when(cluster.getLockManager()).thenReturn(locks);
		when(cluster.isActive()).thenReturn(true);
		DriverProxyFactory parent = mock(DriverProxyFactory.class);
		when(parent.getDatabaseCluster()).thenReturn(cluster);
		proxy = new ConnectionProxyFactory<>(null, parent, (db, driver) ->
				DriverManager.getConnection(observers.get(db).getMetaData().getURL()), connections, new LocalTransactionContext<>(cluster)).createProxy();
		proxy.setAutoCommit(false);
	}

	@Test(timeout = 10000)
	public void restoreExcludesExplicitAndImplicitCommit() throws Exception
	{
		for (boolean implicit : new boolean[]{false, true})
		{
			try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=2"); }
			admission.writeLock().lock();
			try
			{
				SQLException error = executor.submit(() -> rejected(() -> {
					if (implicit) proxy.setAutoCommit(true);
					else proxy.commit();
				})).get(3, TimeUnit.SECONDS);
				assertEquals("25000", error.getSQLState());
				proxy.rollback();
			}
			finally { admission.writeLock().unlock(); }
			verifyBoth(0);
			assertFalse(proxy.getAutoCommit());
		}
	}

	@Test(timeout = 10000)
	public void physicalCommitExcludesConcurrentRestore() throws Exception
	{
		java.util.concurrent.atomic.AtomicBoolean crossed = new java.util.concurrent.atomic.AtomicBoolean();
		intercept(a, "commit", () -> {
			if (admission.writeLock().tryLock())
			{
				crossed.set(true);
				admission.writeLock().unlock();
			}
		});
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=2"); }
		proxy.commit();
		assertFalse(crossed.get());
		assertTrue(admission.writeLock().tryLock());
		admission.writeLock().unlock();
		verifyBoth(4);
	}

	@Test
	public void mutableBytesSurviveFirstWriteRejoin() throws Exception
	{
		for (Connection c : observers.values())
			try (Statement s = c.createStatement()) { s.execute("ALTER TABLE t ADD data VARBINARY(8)"); }
		route.remove(b);
		connections.remove(b).close();
		try (PreparedStatement s = proxy.prepareStatement("UPDATE t SET data=? WHERE id=1"))
		{
			byte[] bytes = {1,2};
			s.setBytes(1, bytes);
			bytes[0] = 9;
			route.add(b);
			assertEquals(1, s.executeUpdate());
			proxy.commit();
		}
		for (Connection c : observers.values())
			try (Statement s = c.createStatement(); java.sql.ResultSet r = s.executeQuery("SELECT data FROM t WHERE id=1"))
			{
				assertTrue(r.next());
				assertArrayEquals(new byte[]{1,2}, r.getBytes(1));
			}
	}

	@Test
	public void lobSnapshotsSurviveFirstWriteRejoin() throws Exception
	{
		for (Connection c : observers.values())
			try (Statement s = c.createStatement()) { s.execute("ALTER TABLE t ADD (data CLOB, other_data CLOB)"); }
		route.remove(b);
		connections.remove(b).close();
		try (PreparedStatement s = proxy.prepareStatement("UPDATE t SET data=?, other_data=? WHERE id=1"))
		{
			java.sql.Clob clob = observers.get(a).createClob();
			clob.setString(1, "original");
			s.setClob(1, clob);
			clob.free();
			try (java.io.StringReader reader = new java.io.StringReader("snapshot")) {
				s.setCharacterStream(2, reader, 8);
			}
			route.add(b);
			assertEquals(1, s.executeUpdate());
			proxy.commit();
		}
		for (Connection c : observers.values())
			try (Statement s = c.createStatement(); java.sql.ResultSet r = s.executeQuery("SELECT data,other_data FROM t WHERE id=1"))
			{
				assertTrue(r.next());
				assertEquals("original", r.getString(1));
				assertEquals("snapshot", r.getString(2));
			}
	}

	@Test
	public void opaqueObjectCannotBeReboundToNewBranch() throws Exception
	{
		for (Connection c : observers.values())
			try (Statement s = c.createStatement()) { s.execute("ALTER TABLE t ADD data JAVA_OBJECT"); }
		route.remove(b);
		connections.remove(b).close();
		try (PreparedStatement s = proxy.prepareStatement("UPDATE t SET data=?, v=1 WHERE id=1"))
		{
			s.setObject(1, new StringBuilder("original"));
			route.add(b);
			assertEquals("25000", rejected(s::executeUpdate).getSQLState());
			proxy.rollback();
		}
		verifyBoth(0);
	}

	@Test
	public void serialEndsReverseTheOriginalWriteRoute() throws Exception
	{
		// 有意让物理对象哈希遍历顺序与活动库顺序相反，避免依赖 JVM 的对象分配顺序。
		Map<DriverDatabase, Connection> unordered = new java.util.IdentityHashMap<>();
		unordered.putAll(connections);
		DriverDatabase last = unordered.keySet().iterator().next();
		DriverDatabase first = last == a ? b : a;
		first.setLocal(true);
		route = new LoadBalancer<>(connections.keySet());
		when(cluster.getBalancer()).thenReturn(route);
		when(cluster.getTransactionMode()).thenReturn(TransactionModeEnum.SERIAL);
		java.util.List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
		for (DriverDatabase db : connections.keySet())
			for (String op : new String[] {"rollback", "commit", "setAutoCommit"})
				intercept(db, op, () -> calls.add(op + db.getId()));
		try (Statement s = proxy.createStatement())
		{
			s.executeUpdate("UPDATE t SET v=1");
			java.sql.Savepoint point = proxy.setSavepoint();
			s.executeUpdate("UPDATE t SET v=2");
			proxy.rollback(point);
			proxy.commit();
			s.executeUpdate("UPDATE t SET v=3");
			proxy.setAutoCommit(true);
		}
		verifyBoth(6);
		java.util.List<String> expected = new java.util.ArrayList<>();
		for (String op : new String[] {"rollback", "commit", "setAutoCommit"})
		{
			expected.add(op + last.getId());
			expected.add(op + first.getId());
		}
		assertEquals(expected, calls);
	}

	@Test
	public void commitCodeAloneCannotProveRollback() throws Exception
	{
		for (DriverDatabase db : observers.keySet())
		{
			Connection raw = connections.get(db);
			intercept(db, "commit", () -> {
				if (db == a) raw.commit(); else raw.rollback();
				throw new SQLException("ambiguous", "40001", 40001);
			});
		}
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=2"); }
		SQLException uncertain = rejected(proxy::commit);
		assertEquals("08007", uncertain.getSQLState());
		assertEquals("40001", ((SQLException) uncertain.getCause()).getSQLState());
		assertTrue(proxy.isClosed());
		verify(cluster).reconcileH2Commit(same(route.getDatabases()), isNull(DriverDatabase.class));
	}

	@Test
	public void explicitRollbackOnEveryBranchDiscardsOnlyTheFailedConnection() throws Exception
	{
		for (DriverDatabase db : observers.keySet())
		{
			Connection raw = connections.get(db);
			intercept(db, "commit", () -> {
				raw.rollback();
				throw new java.sql.SQLTransactionRollbackException("rolled back", "40001", 40001);
			});
		}
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=2"); }
		assertEquals("40001", rejected(proxy::commit).getSQLState());
		verify(cluster, never()).reconcileH2Commit(any(), any());
		assertTrue(proxy.isClosed());
		verifyBoth(0);
	}

	@Test
	public void standbyJoinsAfterBindBeforeFirstManualWrite() throws Exception
	{
		route.remove(b);
		connections.remove(b).close();
		try (java.sql.PreparedStatement s = proxy.prepareStatement("UPDATE t SET v=? WHERE id=1"))
		{
			s.setInt(1, 17);
			route.add(b);
			assertEquals(1, s.executeUpdate());
			verifyBoth(0);
			proxy.commit();
			verifyBoth(17);
		}
	}

	@After
	public void stop() throws Exception
	{
		try
		{
			for (Connection c : observers.values()) c.close();
			for (Connection c : connections.values()) c.close();
		}
		finally
		{
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
		}
	}

	private void lock(DriverDatabase db) throws SQLException
	{
		Connection observer = observers.get(db);
		observer.setAutoCommit(false);
		try (Statement s = observer.createStatement()) { s.executeUpdate("UPDATE t SET v=0 WHERE id=2"); }
	}

	private void verifyBoth(int sum) throws SQLException
	{
		for (Connection c : observers.values())
			try (Statement s = c.createStatement(); java.sql.ResultSet r = s.executeQuery("SELECT SUM(v) FROM t"))
			{
				assertTrue(r.next());
				assertEquals(sum, r.getInt(1));
			}
		verify(cluster, never()).deactivate(any(), any());
		verify(cluster, never()).deactivate(any(), any(), any());
	}

	private interface Action { void call() throws SQLException; }

	@Test
	public void secondPreparedStatementUsesExistingConnectionsAfterJoin() throws Exception
	{
		route.remove(b);
		connections.remove(b).close();
		try (java.sql.PreparedStatement x = proxy.prepareStatement("UPDATE t SET v=? WHERE id=1");
				java.sql.PreparedStatement y = proxy.prepareStatement("UPDATE t SET v=? WHERE id=2"))
		{
			x.setInt(1, 3);
			y.setInt(1, 4);
			route.add(b);
			assertEquals(1, x.executeUpdate());
			assertEquals(1, y.executeUpdate());
			proxy.commit();
			verifyBoth(7);
		}
	}

	@Test
	public void routeChangeRejectsCommentedWriteBeforeDispatch() throws Exception
	{
		route.remove(b);
		connections.remove(b).close();
		try (Statement statement = proxy.createStatement())
		{
			statement.executeUpdate("UPDATE t SET v=7 WHERE id=1");
			route.add(b);
			assertEquals("25000", rejected(() -> statement.executeUpdate("/* business */ UPDATE t SET v=9 WHERE id=2")).getSQLState());
			proxy.rollback();
			proxy.setAutoCommit(true);
			verifyBoth(0);
		}
	}

	@Test
	public void largeUpdateCannotCommitDifferentRowCounts() throws Exception
	{
		try (Statement seed = observers.get(b).createStatement();
				PreparedStatement update = proxy.prepareStatement("UPDATE t SET v=5 WHERE id=2"))
		{
			seed.execute("DELETE FROM t WHERE id=2");
			assertEquals("25000", rejected(update::executeLargeUpdate).getSQLState());
			assertEquals("25000", rejected(proxy::commit).getSQLState());
			proxy.rollback();
			assertEquals(2, route.size());
		}
	}

	@Test
	public void largeStatementCannotBypassOriginalRoute() throws Exception
	{
		try (Statement s = proxy.createStatement())
		{
			s.executeUpdate("UPDATE t SET v=7 WHERE id=1");
			route.remove(b);
			assertEquals("25000", rejected(() -> s.executeLargeUpdate("UPDATE t SET v=9")).getSQLState());
			proxy.rollback();
			verifyBoth(0);
		}
	}

	@Test
	public void largeBatchMustNotReplayWhenReplicaJoins() throws Exception
	{
		route.remove(b);
		connections.remove(b).close();
		try (Statement s = proxy.createStatement())
		{
			s.addBatch("UPDATE t SET v=v+1 WHERE id=1");
			assertArrayEquals(new long[]{1}, s.executeLargeBatch());
			proxy.rollback();
			route.add(b);
			s.addBatch("UPDATE t SET v=v+2 WHERE id=1");
			assertArrayEquals(new long[]{1}, s.executeLargeBatch());
			proxy.commit();
			verifyBoth(2);
		}
	}

	@Test
	public void genericExecuteDoesNotAssumeAResultSetIsReadOnly() throws Exception
	{
		try (Statement s = proxy.createStatement())
		{
			assertTrue(s.execute("SELECT v FROM t"));
			route.remove(b);
			assertEquals("25000", rejected(proxy::commit).getSQLState());
			proxy.rollback();
			verifyBoth(0);
		}
	}

	@Test
	public void readOnlyExecuteQueryDoesNotPinParticipants() throws Exception
	{
		try (Statement s = proxy.createStatement(); java.sql.ResultSet rows = s.executeQuery("SELECT v FROM t"))
		{
			assertTrue(rows.next());
			route.remove(b);
			proxy.commit();
		}
	}

	@Test
	public void completedCreateTableDoesNotPinNextStartupStatement() throws Exception
	{
		for (int i = 0; i < 2; i++)
		{
			try (java.sql.PreparedStatement ddl = proxy.prepareStatement("create table if not exists startup_test(id int)"))
			{
				ddl.executeUpdate();
			}
			if (i == 0) route.remove(b);
		}
		proxy.commit();
	}

	@Test
	public void pendingWriteCannotSwitchRouteForStartupDdl() throws Exception
	{
		try (Statement s = proxy.createStatement();
				java.sql.PreparedStatement ddl = proxy.prepareStatement("create table if not exists startup_test(id int)"))
		{
			s.executeUpdate("UPDATE t SET v=7 WHERE id=1");
			route.remove(b);
			assertEquals("25000", rejected(ddl::executeUpdate).getSQLState());
			proxy.rollback();
			verifyBoth(0);
		}
	}

	@Test
	public void routeChangeCannotImplicitlyCommitThroughDdl() throws Exception
	{
		try (Statement s = proxy.createStatement())
		{
			s.executeUpdate("UPDATE t SET v=7 WHERE id=1");
			route.remove(b);
			assertEquals("25000", rejected(() -> s.execute("CREATE TABLE extra(id INT)")).getSQLState());
			proxy.rollback();
			verifyBoth(0);
		}
	}

	@Test
	public void matchingCheckViolationsKeepEarlierSavepoint() throws Exception
	{
		for (Connection observer : observers.values())
			try (Statement ddl = observer.createStatement()) { ddl.execute("ALTER TABLE t ADD CHECK(v >= 0)"); }
		try (Statement s = proxy.createStatement())
		{
			s.executeUpdate("UPDATE t SET v=3 WHERE id=1");
			java.sql.Savepoint point = proxy.setSavepoint();
			s.executeUpdate("UPDATE t SET v=4 WHERE id=2");
			assertEquals(23513, rejected(() -> s.executeUpdate("UPDATE t SET v=-1")).getErrorCode());
			proxy.rollback(point);
			proxy.commit();
		}
		verifyBoth(3);
	}

	@Test(timeout = 10000)
	public void isolationCannotCommitAfterRemoval() throws Exception
	{
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		route.remove(b);
		assertEquals("25000", rejected(() -> proxy.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE)).getSQLState());
		proxy.rollback();
		verifyBoth(0);
	}

	@Test(timeout = 10000)
	public void duplicateKeyKeepsSavepoint() throws Exception
	{
		try (Statement s = proxy.createStatement())
		{
			s.executeUpdate("UPDATE t SET v=1");
			java.sql.Savepoint point = proxy.setSavepoint();
			assertEquals(23505, rejected(() -> s.executeUpdate("INSERT INTO t VALUES(1,7)")).getErrorCode());
			proxy.rollback(point);
			s.executeUpdate("UPDATE t SET v=2 WHERE id=1");
			proxy.commit();
		}
		verifyBoth(3);
	}

	@Test(timeout = 10000)
	public void missingSavepointCannotBeRecreatedAfterWriting() throws Exception
	{
		try (Statement s = proxy.createStatement())
		{
			s.executeUpdate("UPDATE t SET v=1");
			java.sql.Savepoint point = proxy.setSavepoint();
			s.executeUpdate("UPDATE t SET v=2");
			SavepointInvocationHandler<?, ?> handler =
					(SavepointInvocationHandler<?, ?>) java.lang.reflect.Proxy.getInvocationHandler(point);
			assertTrue(handler.getProxyFactory().entries().removeIf(e -> e.getKey().equals(b)));
			assertEquals("3B001", rejected(() -> proxy.rollback(point)).getSQLState());
			assertEquals("25000", rejected(proxy::commit).getSQLState());
			proxy.rollback();
		}
		verifyBoth(0);
	}

	@Test(timeout = 10000)
	public void partialSavepointFailureRequiresFullRollback() throws Exception
	{
		java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
		intercept(b, "rollback", () -> {
			if (calls.incrementAndGet() == 1) throw new SQLException("savepoint failed", "HY000");
		});
		try (Statement s = proxy.createStatement())
		{
			s.executeUpdate("UPDATE t SET v=1");
			java.sql.Savepoint point = proxy.setSavepoint();
			s.executeUpdate("UPDATE t SET v=2");
			assertEquals("HY000", rejected(() -> proxy.rollback(point)).getSQLState());
			assertEquals(2, calls.get());
			assertEquals("25000", rejected(proxy::commit).getSQLState());
			assertEquals("25000", rejected(() -> s.executeUpdate("UPDATE t SET v=3")).getSQLState());
			proxy.rollback();
		}
		verifyBoth(0);
	}

	@Test(timeout = 10000)
	public void firstBatchFailureBeforeRegistrationCannotReplay() throws Exception
	{
		java.util.concurrent.atomic.AtomicBoolean failOnce = new java.util.concurrent.atomic.AtomicBoolean();
		intercept(a, "getAutoCommit", () -> {
			if (failOnce.getAndSet(false)) throw new SQLException("read mode failed", "HY000");
		});
		try (PreparedStatement s = proxy.prepareStatement("UPDATE t SET v=v+? WHERE id=1"))
		{
			s.setInt(1, 1);
			s.addBatch();
			failOnce.set(true);
			assertEquals("HY000", rejected(s::executeBatch).getSQLState());
			proxy.rollback();
			s.setInt(1, 4);
			s.addBatch();
			assertArrayEquals(new int[]{1}, s.executeBatch());
			proxy.commit();
		}
		verifyBoth(4);
	}

	@Test(timeout = 10000)
	public void differentUpdateCountsAbortWithoutChoosingAWinner() throws Exception
	{
		try (Statement seed = observers.get(a).createStatement(); Statement s = proxy.createStatement())
		{
			seed.executeUpdate("INSERT INTO t VALUES(3,0)");
			s.executeUpdate("UPDATE t SET v=2 WHERE id=1");
			assertEquals("25000", rejected(() -> s.executeUpdate("UPDATE t SET v=1 WHERE id=3")).getSQLState());
			assertEquals("25000", rejected(proxy::commit).getSQLState());
			proxy.rollback();
		}
		verifyBoth(0);
	}

	@Test(timeout = 10000)
	public void rejectedBatchCannotReplayAfterRejoin() throws Exception
	{
		try (PreparedStatement s = proxy.prepareStatement("UPDATE t SET v=v+? WHERE id=1"))
		{
			s.setInt(1, 1);
			s.executeUpdate();
			s.setInt(1, 2);
			s.addBatch();
			route.remove(b);
			route.add(b);
			assertEquals("25000", rejected(s::executeBatch).getSQLState());
			proxy.rollback();
			s.setInt(1, 4);
			s.addBatch();
			assertArrayEquals(new int[]{1}, s.executeBatch());
			proxy.commit();
		}
		verifyBoth(4);
	}

	private void intercept(DriverDatabase database, String operation, Action action)
	{
		Connection raw = connections.get(database);
		connections.put(database, (Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
				new Class<?>[]{Connection.class}, (p, method, args) -> {
					if (operation.equals(method.getName())) action.call();
					try { return method.invoke(raw, args); }
					catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
				}));
	}

	@Test(timeout = 10000)
	public void rollbackErrorInvalidatesBothBranches() throws Exception
	{
		AssertionError fault = new AssertionError("rollback");
		intercept(a, "rollback", () -> { throw fault; });
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		try { proxy.rollback(); fail(); }
		catch (AssertionError error) { assertSame(fault, error); }
		for (Connection c : connections.values()) assertTrue(c.isClosed());
		assertTrue(proxy.isClosed());
		rejected(proxy::commit);
		rejected(proxy::createStatement);
		verifyBoth(0);
	}

	@Test(timeout = 10000)
	public void failedCommitPreservesCauseWithoutSortingMembers() throws Exception
	{
		SQLException refused = new SQLException("refused", "40001", 40001);
		AssertionError cleanup = new AssertionError("close");
		Connection raw = connections.get(a);
		intercept(a, "commit", () -> { raw.rollback(); throw refused; });
		intercept(a, "close", () -> { throw cleanup; });
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		try
		{
			SQLException partial = rejected(proxy::commit);
			assertEquals("08007", partial.getSQLState());
			assertSame(refused, partial.getCause());
			assertSame(cleanup, refused.getSuppressed()[0]);
			assertTrue(raw.isClosed());
			assertTrue(connections.get(b).isClosed());
			verify(cluster, never()).deactivate(any(), any());
			verify(cluster, never()).deactivate(any(), any(), any());
		}
		finally { connections.put(a, raw); }
	}

	@Test(timeout = 10000)
	public void confirmedCommitSurvivesConcurrentReplicaRemoval() throws Exception
	{
		intercept(b, "commit", () -> route.remove(b));
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		proxy.commit();
		verifyBoth(2);
		assertTrue(proxy.isClosed());
	}

	@Test(timeout = 10000)
	public void sameNameRejoinDoesNotInheritConfirmedCommit() throws Exception
	{
		intercept(b, "commit", () -> { route.remove(b); route.add(b); });
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		proxy.commit();
		verifyBoth(2);
		assertTrue(proxy.isClosed());
	}

	@Test(timeout = 10000)
	public void removalDuringCommitDoesNotRemoveSuccess() throws Exception
	{
		Connection raw = connections.get(a);
		intercept(a, "commit", () -> { route.remove(a); raw.close(); });
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		SQLException partial = rejected(proxy::commit);
		assertEquals("08007", partial.getSQLState());
		assertEquals(90007, ((SQLException) partial.getCause()).getErrorCode());
		verify(cluster, never()).deactivate(any(), any());
		verify(cluster, never()).deactivate(any(), any(), any());
		assertTrue(route.contains(b));
		assertTrue(proxy.isClosed());
	}

	private static SQLException rejected(Action action)
	{
		try { action.call(); }
		catch (SQLException expected) { return expected; }
		throw new AssertionError("Expected transaction failure");
	}

	@Test(timeout = 15000)
	public void timeoutRequiresFullRollbackOnEitherBranch() throws Exception
	{
		for (DriverDatabase db : observers.keySet())
		{
			lock(db);
			java.sql.Savepoint point = proxy.setSavepoint();
			try (PreparedStatement s = proxy.prepareStatement("UPDATE t SET v=1 WHERE id=?"))
			{
				s.setInt(1, 1);
				assertEquals(1, s.executeUpdate());
				s.setInt(1, 2);
				assertEquals(50200, rejected(s::executeUpdate).getErrorCode());
				observers.get(db).rollback();
				assertEquals("25000", rejected(proxy::commit).getSQLState());
				rejected(() -> proxy.setAutoCommit(true));
				rejected(() -> proxy.rollback(point));
				rejected(s::executeUpdate);
				proxy.rollback();
				verifyBoth(0);
			}
		}
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=3 WHERE id=1"); }
		proxy.commit();
		verifyBoth(3);
	}

	@Test(timeout = 10000)
	public void rollbackFailureClosesBothAndPreventsReuse() throws Exception
	{
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		connections.get(b).close();
		rejected(proxy::rollback);
		assertTrue(connections.get(a).isClosed());
		rejected(() -> proxy.prepareStatement("SELECT 1"));
		rejected(proxy::commit);
		verifyBoth(0);
	}

	@Test(timeout = 10000)
	public void sameMembersAfterRejoinCannotCommitOldTransaction() throws Exception
	{
		try (Statement s = proxy.createStatement()) { s.executeUpdate("UPDATE t SET v=1"); }
		route.remove(b);
		route.add(b);
		rejected(proxy::commit);
		proxy.rollback();
		verifyBoth(0);
	}

	@Test(timeout = 10000)
	public void batchTimeoutDoesNotRetainPartialWrites() throws Exception
	{
		lock(b);
		try (Statement s = proxy.createStatement())
		{
			s.addBatch("UPDATE t SET v=1 WHERE id=1");
			s.addBatch("UPDATE t SET v=2 WHERE id=2");
			rejected(s::executeBatch);
			observers.get(b).rollback();
			rejected(proxy::commit);
			proxy.rollback();
			verifyBoth(0);
			s.addBatch("UPDATE t SET v=5 WHERE id=1");
			assertArrayEquals(new int[] { 1 }, s.executeBatch());
			proxy.commit();
			verifyBoth(5);
		}
	}

	@Test(timeout = 10000)
	public void preparedBatchTimeoutRequiresRollback() throws Exception
	{
		lock(a);
		try (PreparedStatement s = proxy.prepareStatement("UPDATE t SET v=4 WHERE id=?"))
		{
			s.setInt(1, 1);
			s.addBatch();
			s.setInt(1, 2);
			s.addBatch();
			rejected(s::executeBatch);
			observers.get(a).rollback();
			rejected(() -> proxy.setAutoCommit(true));
			proxy.rollback();
			verifyBoth(0);
		}
	}

	@Test
	public void mixedFailureIsNotAPureConflict()
	{
		SQLException timeout = new SQLException("timeout", "HYT00", 50200);
		assertTrue(H2WriteGuard.conflict(timeout));
		timeout.setNextException(new SQLException("disconnect", "08006", 90067));
		assertFalse(H2WriteGuard.conflict(timeout));
	}

	@Test(timeout = 10000)
	public void rollbackAttemptsBothDisconnectedBranches() throws Exception
	{
		try (Statement s = proxy.createStatement()) { s.executeUpdate("DELETE FROM t"); }
		for (Connection c : connections.values()) c.close();
		SQLException first = rejected(proxy::rollback);
		assertEquals(1, first.getSuppressed().length);
		rejected(proxy::rollback);
		rejected(proxy::createStatement);
		verifyBoth(0);
	}
}
