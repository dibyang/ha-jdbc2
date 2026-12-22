package net.sf.hajdbc.sql;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;

import net.sf.hajdbc.Database;
import net.sf.hajdbc.invocation.AllResultsCollector;
import net.sf.hajdbc.invocation.InvocationStrategy;
import net.sf.hajdbc.invocation.Invoker;
import net.sf.hajdbc.invocation.PhysicalInvocationScope;
import net.sf.hajdbc.invocation.TransactionalExecutorProvider;

/**
 * 普通 H2 连接的局部失败保护。写入结果不一致时回滚，不按库名选择成功端。
 * 只记首次写入时的路由快照，不跨连接登记事务，也不改变选主和恢复资格。
 */
final class H2WriteGuard<Z, D extends Database<Z>>
{
	private static final AllResultsCollector WRITES = new AllResultsCollector(new TransactionalExecutorProvider(false));
	private static final AllResultsCollector ENDS = new AllResultsCollector(new TransactionalExecutorProvider(true));

	private final ConnectionProxyFactory<Z, D, ?> owner;
	private Set<D> route;
	private volatile SQLException failure;
	private volatile boolean invalid;

	H2WriteGuard(ConnectionProxyFactory<Z, D, ?> owner)
	{
		this.owner = owner;
	}

	synchronized boolean active()
	{
		return route != null;
	}

	void check() throws SQLException
	{
		if (invalid) throw new SQLException("H2 connection invalid after incomplete transaction", "08003", failure);
		if (failure != null) throw new SQLException("H2 transaction requires full rollback", "25000", failure);
	}

	boolean invalid() { return invalid; }

	private boolean unchanged()
	{
		return route == owner.getDatabaseCluster().getBalancer().getDatabases();
	}

	private void requireRoute() throws SQLException
	{
		if (!unchanged() || route.stream().anyMatch(db -> owner.existing(db) == null))
			throw new SQLException("H2 transaction participants changed", "25000");
	}

	/** 只允许首次写入前确定分支，之后绝不补建事务参与者。 */
	private void begin() throws SQLException
	{
		check();
		if (route == null)
		{
			route = owner.getDatabaseCluster().getBalancer().getDatabases();
			if (route.isEmpty()) throw new SQLException("No active H2 transaction participants");
			for (D db : route)
			{
				Connection connection;
				try { connection = owner.beforeFirstWrite(db); }
				catch (SQLException | RuntimeException | Error e) { invalid = true; throw e; }
				if (connection.getAutoCommit())
				{
					invalid = true;
					throw new SQLException("Unexpected auto-commit H2 branch");
				}
			}
		}
		requireRoute();
	}

	/** 保留原执行器和锁顺序，手动写在交给通用结果处理前核对全部分支。 */
	<S extends Statement> InvocationStrategy write(AbstractStatementProxyFactory<Z, D, S> statement, boolean batch)
	{
		return new InvocationStrategy()
		{
			@Override
			@SuppressWarnings("unchecked")
			public <X, B extends Database<X>, T, R, E extends Exception> SortedMap<B, R> invoke(
					ProxyFactory<X, B, T, E> factory, Invoker<X, B, T, R, E> invoker) throws E
			{
				try
				{
					return (SortedMap<B, R>) execute(statement, (Invoker<Z, D, S, R, SQLException>) invoker, batch);
				}
				catch (SQLException e) { throw factory.getExceptionFactory().createException(e); }
			}
		};
	}

	private synchronized <S extends Statement, R> SortedMap<D, R> execute(AbstractStatementProxyFactory<Z, D, S> statement,
			Invoker<Z, D, S, R, SQLException> invoker, boolean batch) throws SQLException
	{
		boolean recoverable = false;
		try (PhysicalInvocationScope ignored = PhysicalInvocationScope.open())
		{
			boolean standaloneDdl = route == null && !batch && statement instanceof PreparedStatementProxyFactory
					&& ((PreparedStatementProxyFactory<?, ?>) statement).singleCreateTable;
			begin();
			Map<D, S> objects = new LinkedHashMap<>();
			for (D db : route)
			{
				S object = statement.beforeFirstWrite(db);
				if (object == null) throw new SQLException("Missing H2 statement branch");
				objects.put(db, object);
			}
			requireRoute();
			Map.Entry<SortedMap<D, R>, SortedMap<D, SQLException>> results =
					WRITES.collectResults(statement, invoker, objects);
			SortedMap<D, SQLException> errors = results.getValue();
			if (!errors.isEmpty())
			{
				SQLException first = combine(errors);
				// 仅所有分支一致的单语句约束错误保留保存点，批次或混合错误仍完整回滚。
				recoverable = !batch && results.getKey().isEmpty() && unchanged() && errors.size() == route.size()
						&& errors.values().stream().allMatch(e -> e instanceof java.sql.SQLIntegrityConstraintViolationException
									&& e.getSQLState() != null && e.getSQLState().startsWith("23")
									&& e.getSQLState().equals(first.getSQLState()) && e.getNextException() == null
									&& owner.getExceptionFactory().equals(first, e));
				if (recoverable) throw first;
				removeConnectionFailures(results);
				throw first;
			}
			requireRoute();
			SortedMap<D, R> values = results.getKey();
			if (!values.keySet().equals(route)) throw new SQLException("Incomplete H2 write results", "25000");
			R first = values.get(values.firstKey());
			for (R value : values.values())
				if (!java.util.Objects.deepEquals(first, value)) throw new SQLException("H2 write results differ", "25000");
			// execute() 仅返回是否存在结果集，false 不能说明更新行数相同。
			if (Boolean.FALSE.equals(first) && objects.size() > 1)
			{
				Integer count = null;
				for (S object : objects.values())
				{
					int actual = object.getUpdateCount();
					if (count != null && count != actual) throw new SQLException("H2 update counts differ", "25000");
					count = actual;
				}
			}
			// 普通建表成功后 H2 已隐式提交。不得把启动时的下一条独立建表绑在旧路由上。
			if (standaloneDdl) clear();
			return values;
		}
		catch (SQLException | RuntimeException | Error e)
		{
			if (!recoverable) fail(e);
			throw e;
		}
	}

	/** 业务差异无法判定哪一端正确，只处理有成功对照的明确连接故障。 */
	private void removeConnectionFailures(Map.Entry<? extends Map<D, ?>, SortedMap<D, SQLException>> results)
	{
		if (!results.getKey().isEmpty() && unchanged())
			results.getValue().forEach((db, error) -> {
				if (!conflict(error)) H2ValidationStrategy.removeFailure(owner, db, route, error);
			});
	}

	private synchronized <R> SortedMap<D, R> rollbackTo(Invoker<Z, D, Connection, R, SQLException> invoker) throws SQLException
	{
		check();
		try (PhysicalInvocationScope ignored = PhysicalInvocationScope.open())
		{
			requireRoute();
			Map.Entry<SortedMap<D, R>, SortedMap<D, SQLException>> results = ENDS.collectResults(owner, invoker, connections());
			if (!results.getValue().isEmpty())
			{
				removeConnectionFailures(results);
				throw combine(results.getValue());
			}
			requireRoute();
			if (!results.getKey().keySet().equals(route)) throw new SQLException("Incomplete H2 savepoint rollback", "25000");
			return results.getKey();
		}
		catch (SQLException | RuntimeException | Error e)
		{
			fail(e);
			throw e;
		}
	}

	static boolean conflict(SQLException error)
	{
		for (SQLException e = error; e != null; e = e.getNextException())
		{
			if (!(e.getErrorCode() == 40001 && "40001".equals(e.getSQLState()))
					&& !(e.getErrorCode() == 50200 && "HYT00".equals(e.getSQLState()))) return false;
		}
		return true;
	}

	private static SQLException combine(SortedMap<?, SQLException> errors)
	{
		SQLException first = errors.get(errors.firstKey());
		for (SQLException error : errors.values()) if (error != first) first.addSuppressed(error);
		return first;
	}

	/** 失败时立即释放其他库的未提交写入和行锁，仍要求调用方确认完整回滚。 */
	private void fail(Throwable cause)
	{
		if (failure != null) return;
		failure = cause instanceof SQLException ? (SQLException) cause : new SQLException(cause);
		rollbackBranches(cause);
	}

	private Throwable rollbackBranches(Throwable first)
	{
		SortedMap<D, SQLException> errors = new TreeMap<>();
		Map<D, Connection> existing = H2ValidationStrategy.snapshot(owner);
		for (Map.Entry<D, Connection> entry : existing.entrySet())
		{
			try { entry.getValue().rollback(); }
			catch (Throwable e)
			{
				invalid = true;
				SQLException error = e instanceof SQLException ? (SQLException) e : new SQLException(e);
				errors.put(entry.getKey(), error);
				if (first == null) first = e;
				else if (first != e) first.addSuppressed(e);
			}
		}
		if (invalid || !errors.isEmpty())
		{
			// 存在成功端时仅按原路由隔离明确的连接故障，不能用事务冲突去摘健康库。
			try
			{
				if (!errors.isEmpty() && errors.size() < existing.size())
					errors.forEach((db, error) -> H2ValidationStrategy.removeFailure(owner, db, route, error));
			}
			catch (Throwable cleanup) { if (cleanup != first) first.addSuppressed(cleanup); }
			finally { discard(first); }
		}
		return first;
	}

	private void discard(Throwable cause)
	{
		invalid = true;
		failure = cause instanceof SQLException ? (SQLException) cause : new SQLException(cause);
		for (Connection branch : H2ValidationStrategy.snapshot(owner).values())
		{
			try { branch.close(); }
			catch (Throwable e)
			{
				if (cause != e) cause.addSuppressed(e);
				// close 未释放会话时只回滚残留事务，绝不重试提交。
				try { if (!branch.isClosed() && !branch.getAutoCommit()) branch.rollback(); }
				catch (Throwable cleanup) { if (cleanup != cause) cause.addSuppressed(cleanup); }
				// 仅 Driver 直接拥有的 H2 会话可绕过损坏的包装层，不能关闭外部数据源的底层连接。
				if (owner.getParent() instanceof DriverProxyFactory)
				{
					try
					{
						Connection physical = branch.unwrap(org.h2.jdbc.JdbcConnection.class);
						if (physical != null && physical != branch && !physical.isClosed()) physical.close();
					}
					catch (Throwable cleanup) { if (cleanup != cause) cause.addSuppressed(cleanup); }
				}
			}
		}
	}

	private void clear()
	{
		route = null;
		failure = null;
	}

	/** 事务结束只使用原连接。提交开始后不再按库名推断哪一侧数据正确。 */
	final class End implements InvocationStrategy
	{
		private final boolean rollback, savepoint;

		End(boolean rollback, boolean savepoint)
		{
			this.rollback = rollback;
			this.savepoint = savepoint;
		}

		@Override
		@SuppressWarnings("unchecked")
		public <X, B extends Database<X>, T, R, E extends Exception> SortedMap<B, R> invoke(
				ProxyFactory<X, B, T, E> factory, Invoker<X, B, T, R, E> invoker) throws E
		{
			try
			{
				Invoker<Z, D, Connection, R, SQLException> action = (Invoker<Z, D, Connection, R, SQLException>) invoker;
				return (SortedMap<B, R>) (savepoint ? rollbackTo(action) : finish(action, rollback));
			}
			catch (SQLException e) { throw factory.getExceptionFactory().createException(e); }
		}
	}

	private synchronized <R> SortedMap<D, R> finish(Invoker<Z, D, Connection, R, SQLException> invoker, boolean rollback) throws SQLException
	{
		if (invalid || !rollback) check();
		if (rollback)
		{
			Throwable error = rollbackBranches(null);
			if (error instanceof Error) throw (Error) error;
			if (error instanceof RuntimeException) throw (RuntimeException) error;
			if (error instanceof SQLException) throw (SQLException) error;
			if (error != null) throw new SQLException(error);
			SortedMap<D, R> result = new TreeMap<>();
			for (D db : route) result.put(db, null);
			clear();
			return result;
		}
		// 与 SCRIPT/恢复共用读写锁。争用时不得持着未提交的行锁等待恢复结束。
		java.util.concurrent.locks.Lock admission = owner.getDatabaseCluster().getLockManager().readLock(null);
		if (!admission.tryLock())
		{
			SQLException busy = new SQLException("H2 commit blocked by exclusive operation", "25000");
			fail(busy);
			throw busy;
		}
		return commit(invoker, admission);
	}

	/** 不为结束事务补建连接。完整回滚始终覆盖当前连接上的全部物理对象。 */
	private Map<D, Connection> connections() throws SQLException
	{
		requireRoute();
		Map<D, Connection> existing = H2ValidationStrategy.snapshot(owner);
		if (!existing.keySet().equals(route)) throw new SQLException("Incomplete H2 write connections", "25000");
		// 身份快照只用于核对。SERIAL 执行器按传入顺序反向结束事务。
		Map<D, Connection> ordered = new LinkedHashMap<>();
		for (D db : route) ordered.put(db, existing.get(db));
		return ordered;
	}

	/** 错误码相同不能证明回滚，需要所有原参与者都明确报告事务回滚。 */
	private boolean allRolledBack(SortedMap<D, SQLException> errors)
	{
		return errors.keySet().equals(route) && errors.values().stream().allMatch(e ->
				e instanceof java.sql.SQLTransactionRollbackException
						&& "40001".equals(e.getSQLState()) && e.getNextException() == null);
	}

	private <R> SortedMap<D, R> commit(Invoker<Z, D, Connection, R, SQLException> invoker,
			java.util.concurrent.locks.Lock admission) throws SQLException
	{
		java.util.function.BooleanSupplier notify = null;
		Map.Entry<SortedMap<D, R>, SortedMap<D, SQLException>> results;
		SQLException error;
		try
		{
			Map<D, Connection> existing;
			try { existing = connections(); }
			catch (SQLException changed) { fail(changed); throw changed; }
			try (PhysicalInvocationScope ignored = PhysicalInvocationScope.open())
			{
				results = ENDS.collectResults(owner, invoker, existing);
				if (results.getValue().isEmpty())
				{
					if (!results.getKey().keySet().equals(route))
						throw new SQLException("Incomplete H2 commit results", "08007");
					if (!unchanged()) discard(new SQLException("H2 route changed after confirmed commit", "08003"));
					clear();
					return results.getKey();
				}
				error = combine(results.getValue());
				if (results.getKey().isEmpty() && allRolledBack(results.getValue())) throw error;
				if (route.size() == 2 && owner.getDatabaseCluster() instanceof DatabaseClusterImpl)
				{
					DatabaseClusterImpl<Z, D> cluster = (DatabaseClusterImpl<Z, D>) owner.getDatabaseCluster();
					// 双端均未确认时也要隔离备库，但摘库回执不能确认主库提交。
					D confirmed = results.getKey().isEmpty() ? null : results.getKey().firstKey();
					try { notify = cluster.reconcileH2Commit(route, confirmed); }
					catch (RuntimeException cleanup) { error.addSuppressed(cleanup); }
				}
			}
			catch (SQLException | RuntimeException | Error e)
			{
				discard(e);
				throw e;
			}
			discard(error);
		}
		finally { admission.unlock(); }

		// 物理分支已收口，集群通知不能占用恢复读锁。部分提交绝不能透传为可重试的死锁。
		if (notify != null)
		{
			try
			{
				if (notify.getAsBoolean())
				{
					DatabaseClusterImpl.logger.log(net.sf.hajdbc.logging.Level.WARN, error,
							"H2 primary committed, replica inactive. Do not replay.");
					return results.getKey();
				}
			}
			catch (RuntimeException cleanup) { error.addSuppressed(cleanup); }
		}
		throw new SQLException("H2 commit outcome uncertain. Do not replay.", "08007", error);
	}
}
