package net.sf.hajdbc.sql;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.balancer.load.LoadBalancer;
import net.sf.hajdbc.dialect.Dialect;
import net.sf.hajdbc.dialect.h2.H2Dialect;
import net.sf.hajdbc.io.simple.SimpleInputSinkStrategy;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** 用真实 JDBC 代理与停库策略检查部分失败、清理和适用范围。 */
@SuppressWarnings("unchecked")
public class H2ValidationStrategyTest
{
	private final DatabaseClusterImpl<java.sql.Driver, DriverDatabase> cluster = mock(DatabaseClusterImpl.class);
	private final DriverDatabase a = new DriverDatabase();
	private final DriverDatabase b = new DriverDatabase();
	private final Connection first = mock(Connection.class);
	private final Connection second = mock(Connection.class);
	private final PreparedStatement left = mock(PreparedStatement.class);
	private final PreparedStatement right = mock(PreparedStatement.class);
	private final ExecutorService executor = Executors.newFixedThreadPool(2);
	private final SQLException broken = new SQLException("closed", "90067", 90067);
	private final SQLException closed = new SQLException("statement closed", "90007", 90007);
	private final Map<DriverDatabase, Connection> connections = new LinkedHashMap<>();
	private LoadBalancer<java.sql.Driver, DriverDatabase> active;
	private Connection proxy;

	@Before
	public void setup() throws Exception
	{
		a.setId("a");
		b.setId("b");
		connections.put(a, first);
		connections.put(b, second);
		active = new LoadBalancer<>(connections.keySet());
		when(cluster.getBalancer()).thenReturn(active);
		when(cluster.getExecutor()).thenReturn(executor);
		doReturn(new SimpleInputSinkStrategy()).when(cluster).getInputSinkStrategy();
		when(cluster.getDialect()).thenReturn(new H2Dialect());
		when(cluster.isActive()).thenReturn(true);
		when(cluster.deactivate(a, null)).thenAnswer(call -> active.remove(a));
		when(cluster.deactivate(b, null)).thenAnswer(call -> active.remove(b));
		when(cluster.deactivate(any(), any(), any())).thenAnswer(call ->
				call.getArguments()[2] == active.getDatabases() && cluster.deactivate((DriverDatabase) call.getArguments()[0], null));
		when(first.prepareStatement("SELECT 1")).thenReturn(left);
		when(second.prepareStatement("SELECT 1")).thenReturn(right);
		DriverProxyFactory parent = mock(DriverProxyFactory.class);
		when(parent.getDatabaseCluster()).thenReturn(cluster);
		proxy = new ConnectionProxyFactory<>(null, parent, null, connections, mock(TransactionContext.class)).createProxy();
	}

	@After
	public void stop() throws Exception
	{
		executor.shutdownNow();
		assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
	}

	@Test
	public void validationDoesNotRetryOrHideFirstFailure() throws Exception
	{
		when(left.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
		when(first.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
		when(left.executeQuery()).thenThrow(broken);
		try { proxy.prepareStatement("SELECT 1").executeQuery(); fail(); }
		catch (SQLException e)
		{
			assertSame(broken, e);
		}
		verify(left).executeQuery();
		verify(right, never()).executeQuery();
		verify(cluster).deactivate(a, null);
		verify(cluster, never()).deactivate(b, null);
	}

	@Test
	public void validationFailureCannotRemoveConcurrentSurvivor() throws Exception
	{
		when(left.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
		when(first.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
		when(left.executeQuery()).thenAnswer(call -> { active.remove(b); throw broken; });
		try { proxy.prepareStatement("SELECT 1").executeQuery(); fail(); }
		catch (SQLException e) { assertSame(broken, e); }
		assertTrue(active.contains(a));
		verify(right, never()).executeQuery();
	}

	@Test
	public void isolationFailureAfterRejoinCannotRemoveNewRouteOrRetry() throws Exception
	{
		when(left.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
		when(first.getTransactionIsolation()).thenAnswer(call -> {
			active.remove(a);
			active.add(a);
			throw broken;
		});
		try { proxy.prepareStatement("SELECT 1").executeQuery(); fail(); }
		catch (SQLException e) { assertSame(broken, e); }
		assertEquals(2, active.size());
		verify(second, never()).getTransactionIsolation();
		verify(left, never()).executeQuery();
		verify(right, never()).executeQuery();
	}

	@Test
	public void concurrencyFailureCannotRetryOnAnotherStatement() throws Exception
	{
		when(left.getResultSetConcurrency()).thenThrow(broken);
		try { proxy.prepareStatement("SELECT 1").executeQuery(); fail(); }
		catch (SQLException e) { assertSame(broken, e); }
		assertFalse(active.contains(a));
		assertTrue(active.contains(b));
		verify(right, never()).getResultSetConcurrency();
		verify(right, never()).executeQuery();
	}

	@Test
	public void closeListenerFailureDoesNotMaskJdbcFailure() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		RuntimeException callback = new java.util.concurrent.RejectedExecutionException();
		doThrow(callback).when(cluster).deactivate(eq(a), any(), any());
		doThrow(broken).when(left).close();
		try { cached.close(); fail(); }
		catch (SQLException e) {
			assertSame(broken, e);
			assertArrayEquals(new Throwable[]{callback}, e.getSuppressed());
		}
		verify(right).close();
		proxy.close();
		verify(first).close();
		verify(second).close();
	}

	@Test
	public void removalAfterSnapshotNeverCallsFactoryGet() throws Exception
	{
		ProxyFactory<java.sql.Driver, DriverDatabase, Connection, SQLException> factory = mock(ProxyFactory.class);
		when(factory.getDatabaseCluster()).thenReturn(cluster);
		when(factory.getExceptionFactory()).thenReturn(net.sf.hajdbc.ExceptionType.SQL.getExceptionFactory());
		when(factory.entries()).thenReturn(connections.entrySet());
		// 第一次取路由，复制物理对象，再次核对活动集合时模拟异步清理。
		doReturn(active).doAnswer(call -> {
			connections.remove(b);
			return active;
		}).when(cluster).getBalancer();
		try { H2ValidationStrategy.PREPARE.invoke(factory, (db, c) -> c.prepareStatement("SELECT 1")); fail(); }
		catch (SQLException e) { assertTrue(e.getMessage().contains("changed")); }
		verify(factory, never()).get(any());
		verify(left).close();
		verify(right).close();
	}

	@Test
	public void routeChangeDuringIsolationLookupPreventsQuery() throws Exception
	{
		when(left.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
		when(first.getTransactionIsolation()).thenAnswer(call -> { active.remove(b); return Connection.TRANSACTION_READ_COMMITTED; });
		try { proxy.prepareStatement("SELECT 1").executeQuery(); fail(); }
		catch (SQLException e) { assertTrue(e.getMessage().contains("changed")); }
		verify(left, never()).executeQuery();
		verify(right, never()).executeQuery();
	}

	@Test
	public void staleQueryClosesResultWithoutDeactivatingSuccess() throws Exception
	{
		ResultSet result = mock(ResultSet.class);
		when(left.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
		when(first.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
		when(left.executeQuery()).thenAnswer(call -> { active.remove(b); return result; });
		doThrow(closed).when(result).close();
		try { proxy.prepareStatement("SELECT 1").executeQuery(); fail(); }
		catch (SQLException e) { assertArrayEquals(new Throwable[]{closed}, e.getSuppressed()); }
		verify(result).close();
		assertTrue(active.contains(a));
	}

	@Test
	public void bothValidationStatementsFailingCloseKeepBothRoutes() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		SQLException other = new SQLException("broken B", "90067", 90067);
		doThrow(broken).when(left).close();
		doThrow(other).when(right).close();
		try { cached.close(); fail(); }
		catch (SQLException e) {
			assertSame(broken, e);
			assertArrayEquals(new Throwable[]{other}, e.getSuppressed());
		}
		assertEquals(2, active.size());
		verify(cluster, never()).deactivate(any(), any(), any());
	}

	@Test
	public void bothConnectionsFailingCloseKeepBothRoutesEvenAfterCleanup() throws Exception
	{
		SQLException other = new SQLException("broken B", "90067", 90067);
		doThrow(broken).doNothing().when(first).close();
		doThrow(other).doNothing().when(second).close();
		try { proxy.close(); fail(); }
		catch (SQLException e) {
			assertSame(broken, e);
			assertArrayEquals(new Throwable[]{other}, e.getSuppressed());
		}
		verify(first, times(2)).close();
		verify(second, times(2)).close();
		assertEquals(2, active.size());
		verify(cluster, never()).deactivate(any(), any(), any());
	}

	@Test
	public void inactiveCloseSuccessCannotJustifyRemoval() throws Exception
	{
		DriverDatabase c = new DriverDatabase();
		c.setId("c");
		active.remove(b);
		active.add(c);
		when(first.isClosed()).thenReturn(true);
		doThrow(broken).when(first).close();
		try { proxy.close(); fail(); } catch (SQLException e) { assertSame(broken, e); }
		verify(second).close();
		assertTrue(active.contains(a));
		assertTrue(active.contains(c));
	}

	@Test
	public void onlySecondConnectionFailingCloseStillRemovesSecond() throws Exception
	{
		when(second.isClosed()).thenReturn(true);
		doThrow(broken).when(second).close();
		try { proxy.close(); fail(); } catch (SQLException e) { assertSame(broken, e); }
		assertTrue(active.contains(a));
		assertFalse(active.contains(b));
	}

	@Test
	public void persistentCloseFailureIsBoundedAndDoesNotHideOtherErrors() throws Exception
	{
		SQLException retry = new SQLException("still open");
		SQLException other = new SQLException("other closed");
		doThrow(closed).doThrow(retry).when(first).close();
		doThrow(other).when(second).close();
		when(second.isClosed()).thenReturn(true);
		try { proxy.close(); fail(); }
		catch (SQLException e) {
			assertSame(closed, e);
			assertArrayEquals(new Throwable[]{retry, other}, e.getSuppressed());
		}
		verify(first, times(2)).close();
		verify(second).close();
		verify(first, never()).commit();
		verify(first, never()).rollback();
		assertEquals(2, active.size());
	}

	@Test
	public void closeFailureDoesNotRemoveSuccessfulBranch() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		doThrow(closed).when(left).close();
		doThrow(closed).when(first).close();
		try { cached.close(); fail(); } catch (SQLException e) { assertSame(closed, e); }
		try { proxy.close(); fail(); } catch (SQLException e) { assertSame(closed, e); }
		verify(right).close();
		verify(second).close();
		assertEquals(2, active.size());
	}

	@Test
	public void businessQueryStillReturnsFallbackResult() throws Exception
	{
		ResultSet fallback = mock(ResultSet.class);
		when(first.prepareStatement("SELECT 10")).thenReturn(left);
		when(second.prepareStatement("SELECT 10")).thenReturn(right);
		when(left.getResultSetConcurrency()).thenReturn(ResultSet.CONCUR_READ_ONLY);
		when(first.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_REPEATABLE_READ);
		when(left.executeQuery()).thenThrow(broken);
		when(right.executeQuery()).thenReturn(fallback);
		try (ResultSet result = proxy.prepareStatement("SELECT 10").executeQuery())
		{
			assertNotNull(result);
			verify(fallback, never()).close();
		}
		verify(fallback).close();
	}

	@Test
	public void closedStatementDuringPrepareDoesNotProveDatabaseFailure() throws Exception
	{
		when(first.prepareStatement("SELECT 1")).thenThrow(closed);
		try
		{
			proxy.prepareStatement("SELECT 1");
			fail();
		}
		catch (SQLException e) { assertSame(closed, e); }
		verify(right).close();
		verify(cluster, never()).deactivate(any(), any(), any());
	}

	@Test
	public void closedStatementDuringTimeoutDoesNotProveDatabaseFailure() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		doThrow(closed).when(left).setQueryTimeout(3);
		try
		{
			cached.setQueryTimeout(3);
			fail();
		}
		catch (SQLException e) { assertSame(closed, e); }
		verify(left).setQueryTimeout(3);
		verify(right).setQueryTimeout(3);
		verify(cluster, never()).deactivate(any(), any(), any());
	}

	@Test
	public void statementErrorCannotMaskOtherDatabaseFailure() throws Exception
	{
		when(first.prepareStatement("SELECT 1")).thenThrow(closed);
		when(second.prepareStatement("SELECT 1")).thenThrow(broken);
		try { proxy.prepareStatement("SELECT 1"); fail(); }
		catch (SQLException e) {
			assertSame(closed, e);
			assertArrayEquals(new Throwable[]{broken}, e.getSuppressed());
		}
		verify(cluster).deactivate(b, null);
		verify(cluster, never()).deactivate(a, null);
	}

	@Test
	public void bothStatementsClosedCannotRemoveLastRoute() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		doThrow(closed).when(left).setQueryTimeout(3);
		doThrow(new SQLException("statement closed", "90007", 90007)).when(right).setQueryTimeout(3);
		try
		{
			cached.setQueryTimeout(3);
			fail();
		}
		catch (SQLException e) { assertSame(closed, e); }
		verify(cluster, never()).deactivate(any(), any());
	}

	@Test
	public void ordinaryUpdateStillUsesPrimaryComparison() throws Exception
	{
		String sql = "UPDATE LAB SET ID=2 WHERE ID=1";
		when(first.prepareStatement(sql)).thenThrow(closed);
		when(second.prepareStatement(sql)).thenReturn(right);
		try
		{
			proxy.prepareStatement(sql);
			fail();
		}
		catch (SQLException e) { assertSame(closed, e); }
		verify(cluster, never()).deactivate(a, null);
		verify(cluster).deactivate(b, null);
	}

	@Test
	public void partialPrepareClosesSuccessAndPreservesCause() throws Exception
	{
		when(second.prepareStatement("SELECT 1")).thenThrow(broken);
		SQLException cleanup = new SQLException("cleanup");
		doThrow(cleanup).when(left).close();
		try
		{
			proxy.prepareStatement("SELECT 1");
			fail();
		}
		catch (SQLException e)
		{
			assertSame(broken, e);
			assertArrayEquals(new Throwable[]{cleanup}, e.getSuppressed());
		}
		verify(left).close();
		verify(cluster).deactivate(b, null);
		verify(cluster, never()).deactivate(a, null);
	}

	@Test
	public void cachedTimeoutFailureIsVisibleAfterOriginalDeactivation() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		cached.setQueryTimeout(6);
		doThrow(broken).when(right).setQueryTimeout(3);
		try
		{
			cached.setQueryTimeout(3);
			fail();
		}
		catch (SQLException e) { assertSame(broken, e); }
		verify(cluster).deactivate(b, null);
		verify(left).setQueryTimeout(3);
		verify(right).setQueryTimeout(3);
	}

	@Test
	public void missingBranchCannotBeRecreatedForValidation() throws Exception
	{
		connections.remove(b);
		try
		{
			proxy.prepareStatement("SELECT 1");
			fail();
		}
		catch (SQLException e) { assertTrue(e.getMessage().contains("Incomplete")); }
		verifyZeroInteractions(first, second);
		verify(cluster, never()).deactivate(any(), any());
	}

	@Test
	public void legitimateSingleDatabaseStillValidates() throws Exception
	{
		active.remove(b);
		connections.remove(b);
		proxy.prepareStatement("SELECT 1").setQueryTimeout(3);
		verify(left).setQueryTimeout(3);
		verifyZeroInteractions(second);
	}

	@Test
	public void successThatLeftDuringPartialFailureCannotJustifyRemoval() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		doThrow(closed).when(left).setQueryTimeout(3);
		doAnswer(call -> { active.remove(b); return null; }).when(right).setQueryTimeout(3);
		try { cached.setQueryTimeout(3); fail(); }
		catch (SQLException e) { assertSame(closed, e); }
		verify(cluster, never()).deactivate(any(), any(), any());
		assertTrue(active.contains(a));
	}

	@Test(timeout = 10000)
	public void unchangedRouteSurvivesLockContention() throws Exception
	{
		for (net.sf.hajdbc.balancer.Balancer<java.sql.Driver, DriverDatabase> routes :
				java.util.Arrays.asList(active, new net.sf.hajdbc.balancer.roundrobin.RoundRobinBalancer<java.sql.Driver, DriverDatabase>(connections.keySet())))
		{
			java.util.Set<DriverDatabase> expected = routes.getDatabases();
			java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
			java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
			FutureTask<Boolean> holder = new FutureTask<>(() -> routes.addAll(new java.util.AbstractCollection<DriverDatabase>() {
				public int size() { return 1; }
				public java.util.Iterator<DriverDatabase> iterator() {
					held.countDown();
					try { assertTrue(release.await(3, TimeUnit.SECONDS)); }
					catch (InterruptedException e) { throw new AssertionError(e); }
					return java.util.Collections.singleton(a).iterator();
				}
			}));
			executor.execute(holder);
			try
			{
				assertTrue(held.await(3, TimeUnit.SECONDS));
				FutureTask<Boolean> removal = new FutureTask<>(() -> routes.removeIfUnchanged(b, expected));
				executor.execute(removal);
				try { removal.get(150, TimeUnit.MILLISECONDS); fail("Removal abandoned on contention"); }
				catch (java.util.concurrent.TimeoutException waiting) { release.countDown(); }
				assertTrue(removal.get(3, TimeUnit.SECONDS));
				assertFalse(holder.get());
			}
			finally { release.countDown(); }
		}
	}

	@Test
	public void staleSnapshotCannotRemoveLastOrRejoinedDatabase()
	{
		for (net.sf.hajdbc.balancer.Balancer<java.sql.Driver, DriverDatabase> routes :
				java.util.Arrays.asList(active, new net.sf.hajdbc.balancer.roundrobin.RoundRobinBalancer<java.sql.Driver, DriverDatabase>(connections.keySet())))
		{
			java.util.Set<DriverDatabase> original = routes.getDatabases();
			assertTrue(routes.remove(b));
			assertFalse(routes.removeIfUnchanged(a, original));
			assertFalse(routes.removeIfUnchanged(a, routes.getDatabases()));
			assertTrue(routes.add(b));
			assertFalse(routes.removeIfUnchanged(a, original));
			assertTrue(routes.removeIfUnchanged(a, routes.getDatabases()));
			assertTrue(routes.contains(b));
		}
	}

	@Test
	public void cachedStatementCloseStillVisitsOtherBranch() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		AbstractProxyFactory<?, ?, ?, ?, ?> factory = (AbstractProxyFactory<?, ?, ?, ?, ?>)
				((InvocationHandler<?, ?, ?, ?, ?>) java.lang.reflect.Proxy.getInvocationHandler(cached)).getProxyFactory();
		doAnswer(call -> {
			FutureTask<Void> remove = new FutureTask<>(() -> { ((AbstractProxyFactory) factory).remove(a); return null; });
			executor.execute(remove);
			remove.get(3, TimeUnit.SECONDS);
			return null;
		}).when(left).close();
		cached.close();
		verify(right).close();
	}

	@Test
	public void removingFirstBranchDuringCloseDoesNotSkipSecond() throws Exception
	{
		doAnswer(call -> {
			FutureTask<Void> remove = new FutureTask<>(() -> { connections.remove(a); return null; });
			executor.execute(remove);
			remove.get(3, TimeUnit.SECONDS);
			return null;
		}).when(first).close();
		proxy.close();
		verify(second).close();
	}

	@Test
	public void timeoutVisitsOnlyCapturedStatementsWhenFirstCallClearsLiveMap() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		AbstractProxyFactory factory = (AbstractProxyFactory)
				((InvocationHandler) java.lang.reflect.Proxy.getInvocationHandler(cached)).getProxyFactory();
		org.mockito.stubbing.Answer<Void> clear = call -> {
			factory.remove(a);
			factory.remove(b);
			return null;
		};
		doAnswer(clear).when(left).setQueryTimeout(3);
		doAnswer(clear).when(right).setQueryTimeout(3);
		try { cached.setQueryTimeout(3); fail(); }
		catch (SQLException e) { assertTrue(e.getMessage().contains("changed")); }
		verify(left).setQueryTimeout(3);
		verify(right).setQueryTimeout(3);
		verify(cluster, never()).deactivate(any(), any(), any());
	}

	@Test
	public void stoppedClusterAllowsOnlyResourceCleanupWithoutDeactivation() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		when(cluster.isActive()).thenReturn(false);
		try { cached.executeQuery(); fail(); } catch (SQLException expected) {}
		try { proxy.prepareStatement("INSERT INTO LAB VALUES(1)"); fail(); } catch (SQLException expected) {}
		try { proxy.commit(); fail(); } catch (SQLException expected) {}
		verifyZeroInteractions(left, right);
		verify(first, never()).commit();
		verify(second, never()).commit();
		doThrow(broken).when(left).close();
		try { cached.close(); fail(); } catch (SQLException e) { assertSame(broken, e); }
		proxy.close();
		verify(right).close();
		verify(first).close();
		verify(second).close();
		verify(cluster, never()).deactivate(any(), any(), any());
	}

	@Test
	public void membershipChangeDuringCheckRejectsEvenSuccessfulResults() throws Exception
	{
		PreparedStatement cached = proxy.prepareStatement("SELECT 1");
		doAnswer(call -> { active.remove(b); return null; }).when(right).setQueryTimeout(3);
		try
		{
			cached.setQueryTimeout(3);
			fail();
		}
		catch (SQLException e) { assertTrue(e.getMessage().contains("changed")); }
		verify(cluster, never()).deactivate(any(), any());
	}

	@Test
	public void replacedConnectionInvalidatesPrepareAndClosesBothStatements() throws Exception
	{
		Connection replacement = mock(Connection.class);
		when(second.prepareStatement("SELECT 1")).thenAnswer(call -> {
			connections.put(b, replacement);
			return right;
		});
		try
		{
			proxy.prepareStatement("SELECT 1");
			fail();
		}
		catch (SQLException e) { assertTrue(e.getMessage().contains("changed")); }
		verify(left).close();
		verify(right).close();
		verifyZeroInteractions(replacement);
		verify(cluster, never()).deactivate(any(), any());
	}

	@Test
	public void interruptedPrepareDiscardsLateSuccess() throws Exception
	{
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch closed = new CountDownLatch(1);
		when(first.prepareStatement("SELECT 1")).thenAnswer(call -> {
			entered.countDown();
			// 模拟驱动忽略任务取消，直到调用方已经收到中断才返回物理语句。
			try { release.await(10, TimeUnit.SECONDS); }
			catch (InterruptedException ignored) { release.await(10, TimeUnit.SECONDS); }
			return left;
		});
		doAnswer(call -> { closed.countDown(); return null; }).when(left).close();
		FutureTask<Boolean> prepare = new FutureTask<>(() -> {
			try { proxy.prepareStatement("SELECT 1"); return false; }
			catch (IllegalStateException e) { return e.getCause() instanceof InterruptedException; }
		});
		Thread caller = new Thread(prepare, "h2-validation-interrupt");
		caller.start();
		try
		{
			assertTrue(entered.await(5, TimeUnit.SECONDS));
			caller.interrupt();
			assertTrue(prepare.get(5, TimeUnit.SECONDS));
		}
		finally
		{
			release.countDown();
			caller.join(5000);
			assertFalse(caller.isAlive());
		}
		assertTrue(closed.await(5, TimeUnit.SECONDS));
		verify(left).close();
	}

	@Test
	public void externalConnectionFactoryIsExcluded() throws Exception
	{
		ProxyFactory<Void, net.sf.hajdbc.MockDatabase, Object, SQLException> parent = mock(ProxyFactory.class);
		DatabaseCluster<Void, net.sf.hajdbc.MockDatabase> external = mock(DatabaseCluster.class);
		when(parent.getDatabaseCluster()).thenReturn(external);
		when(external.getDialect()).thenReturn(new H2Dialect());
		ConnectionProxyFactory<Void, net.sf.hajdbc.MockDatabase, Object> other =
				new ConnectionProxyFactory<>(null, parent, null, new LinkedHashMap<>(), mock(TransactionContext.class));
		assertFalse(H2ValidationStrategy.matches(other, Connection.class.getMethod("prepareStatement", String.class), new Object[]{"SELECT 1"}));
	}

	@Test
	public void otherQueryStillUsesOriginalStrategy() throws Exception
	{
		when(first.prepareStatement("SELECT 10")).thenReturn(left);
		when(second.prepareStatement("SELECT 10")).thenReturn(right);
		doThrow(broken).when(right).setQueryTimeout(3);
		proxy.prepareStatement("SELECT 10").setQueryTimeout(3);
		verify(cluster).deactivate(b, null);
	}

	@Test
	public void overloadedPrepareStillUsesOriginalStrategy() throws Exception
	{
		when(first.prepareStatement("SELECT 1", 2)).thenReturn(left);
		when(second.prepareStatement("SELECT 1", 2)).thenThrow(broken);
		assertNotNull(proxy.prepareStatement("SELECT 1", 2));
		verify(cluster).deactivate(b, null);
	}

	@Test
	public void otherDialectStillUsesOriginalStrategy() throws Exception
	{
		when(cluster.getDialect()).thenReturn(mock(Dialect.class));
		doThrow(broken).when(right).setQueryTimeout(3);
		proxy.prepareStatement("SELECT 1").setQueryTimeout(3);
		verify(cluster).deactivate(b, null);
	}
}
