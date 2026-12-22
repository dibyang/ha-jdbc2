package net.sf.hajdbc.sql;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import net.sf.hajdbc.Database;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.Messages;
import net.sf.hajdbc.balancer.Balancer;
import net.sf.hajdbc.dialect.h2.H2Dialect;
import net.sf.hajdbc.invocation.AllResultsCollector;
import net.sf.hajdbc.invocation.InvocationStrategy;
import net.sf.hajdbc.invocation.Invoker;
import net.sf.hajdbc.invocation.StandardExecutorProvider;
import net.sf.hajdbc.logging.Level;
import net.sf.hajdbc.logging.Logger;
import net.sf.hajdbc.logging.LoggerFactory;

/**
 * H2 固定校验语句不能以部分成功通过池校验。准备语句和设置超时均不执行业务写，
 * 部分失败时只摘失败分支，不能按库名排序把成功分支判为数据不一致。
 */
enum H2ValidationStrategy implements InvocationStrategy
{
	PREPARE, TIMEOUT, CLOSE;

	private static final Logger LOGGER = LoggerFactory.getLogger(H2ValidationStrategy.class);
	private static final AllResultsCollector PREPARER = new AllResultsCollector(new StandardExecutorProvider());

	static boolean canCloseStopped(ProxyFactory<?, ?, ?, ?> factory, Method method)
	{
		if (!"close".equals(method.getName()) || method.getParameterCount() != 0) return false;
		return factory instanceof ConnectionProxyFactory && ordinaryH2((ConnectionProxyFactory<?, ?, ?>) factory)
				|| factory instanceof PreparedStatementProxyFactory && ((PreparedStatementProxyFactory<?, ?>) factory).h2Validation;
	}

	/** 代理 getter 会走通用换库逻辑。只读同一现有分支的属性，保持原隔离级别选路。 */
	static <Z, D extends Database<Z>> InvocationStrategy query(PreparedStatementProxyFactory<Z, D> statement) throws SQLException
	{
		Set<D> expected = statement.getDatabaseCluster().getBalancer().getDatabases();
		Map<D, PreparedStatement> statements = snapshot(statement);
		Map<D, Connection> connections = snapshot(statement.getParent());
		if (!complete(statement, statements) || !complete(statement.getParent(), connections)
				|| expected != statement.getDatabaseCluster().getBalancer().getDatabases())
			throw new SQLException("Incomplete H2 validation branches");
		D first = expected.iterator().next();
		boolean primary;
		try
		{
			int concurrency = statements.get(first).getResultSetConcurrency();
			if (concurrency != ResultSet.CONCUR_READ_ONLY || !statement.getLocks().isEmpty() || statement.isSelectForUpdate())
				throw new SQLException("Unexpected H2 validation statement mode");
			primary = connections.get(first).getTransactionIsolation() >= Connection.TRANSACTION_REPEATABLE_READ;
		}
		catch (SQLException error)
		{
			removeFailure(statement, first, expected, error);
			throw error;
		}
		return new InvocationStrategy()
		{
			@Override
			public <Z, D extends Database<Z>, T, R, E extends Exception> SortedMap<D, R> invoke(
					ProxyFactory<Z, D, T, E> factory, Invoker<Z, D, T, R, E> invoker) throws E
			{
				Balancer<Z, D> routes = factory.getDatabaseCluster().getBalancer();
				Map<D, T> before = snapshot(factory);
				D database = primary ? routes.primary() : routes.next();
				if (database == null || before.get(database) == null || !statements.equals(before)
						|| !connections.equals(snapshot(statement.getParent()))
						|| routes.getDatabases() != expected)
					throw factory.getExceptionFactory().createException("H2 validation branches changed");
				R result;
				try { result = routes.invoke(invoker, database, before.get(database)); }
				catch (Exception e)
				{
					E error = factory.getExceptionFactory().createException(e);
					removeFailure(factory, database, expected, error);
					throw error;
				}
				if (routes.getDatabases() != expected || !before.equals(snapshot(factory))
						|| !connections.equals(snapshot(statement.getParent())))
				{
					E error = factory.getExceptionFactory().createException("H2 validation branches changed");
					if (result != null) PreparedResources.close((java.sql.ResultSet) result, error);
					throw error;
				}
				SortedMap<D, R> results = new TreeMap<>();
				results.put(database, result);
				return results;
			}
		};
	}

	static <Z, D extends Database<Z>, T, E extends Exception> void removeFailure(
			ProxyFactory<Z, D, T, E> factory, D db, Set<?> expected, E error)
	{
		DatabaseCluster<Z, D> cluster = factory.getDatabaseCluster();
		try
		{
			if (cluster instanceof DatabaseClusterImpl && cluster.isActive() && factory.getExceptionFactory().indicatesFailure(error, cluster.getDialect())
					&& ((DatabaseClusterImpl<Z, D>) cluster).deactivate(db, cluster.getStateManager(), expected))
				LOGGER.log(Level.ERROR, error, Messages.DATABASE_DEACTIVATED.getMessage(), db, cluster);
		}
		catch (RuntimeException callback)
		{
			// DBCP reallyClose 只容忍语句关闭抛出的 SQLException，必须保留原始异常。
			if (callback != error) error.addSuppressed(callback);
		}
	}

	private static <Z, D extends Database<Z>, T, R, E extends Exception> SortedMap<D, R> resolve(
			ProxyFactory<Z, D, T, E> factory, Map.Entry<SortedMap<D, R>, SortedMap<D, E>> results, Set<D> expected) throws E
	{
		SortedMap<D, E> errors = results.getValue();
		if (errors.isEmpty()) return results.getKey();
		// 校验失败必须交给连接池。只凭语句已关闭或两个不同异常，不能判定哪一库故障。
		E first = errors.get(errors.firstKey());
		// 另一端仅语句失效时仍须立即处理已确认的连接故障，双端均故障则不靠排序摘库。
		boolean hasReference = !results.getKey().isEmpty() || errors.values().stream().anyMatch(
				error -> !factory.getExceptionFactory().indicatesFailure(error, factory.getDatabaseCluster().getDialect()));
		errors.forEach((db, error) -> {
			if (hasReference) removeFailure(factory, db, expected, error);
			if (error != first) first.addSuppressed(error);
		});
		throw first;
	}

	/** 限定普通 Driver/DataSource 的精确重载，排除 XA 和带选项的业务语句。 */
	static boolean matches(ProxyFactory<?, ?, ?, ?> factory, Method method, Object[] args)
	{
		if (!method.getName().equals("prepareStatement") || args.length != 1 || !"SELECT 1".equals(args[0])
				|| !(factory instanceof ConnectionProxyFactory)) return false;
		return ordinaryH2((ConnectionProxyFactory<?, ?, ?>) factory);
	}

	static boolean ordinaryH2(ConnectionProxyFactory<?, ?, ?> factory)
	{
		Object parent = factory.getParent();
		return (parent instanceof DriverProxyFactory || parent instanceof DataSourceProxyFactory)
				&& factory.getDatabaseCluster().getDialect() instanceof H2Dialect;
	}

	@Override
	public <Z, D extends Database<Z>, T, R, E extends Exception> SortedMap<D, R> invoke(
			ProxyFactory<Z, D, T, E> factory, Invoker<Z, D, T, R, E> invoker) throws E
	{
		Set<D> expected = factory.getDatabaseCluster().getBalancer().getDatabases();
		if (this == CLOSE)
		{
			// 关闭必须遍历全部旧对象。关闭结果不表示业务写入结果，不能据此摘除成功端。
			SortedMap<D, R> closed = new TreeMap<>();
			SortedMap<D, E> errors = new TreeMap<>();
			Throwable first = null;
			for (Map.Entry<D, T> entry : new TreeMap<>(snapshot(factory)).entrySet())
			{
				T object = entry.getValue();
				try { closed.put(entry.getKey(), invoker.invoke(entry.getKey(), object)); }
				catch (Throwable e)
				{
					if (first == null) first = e;
					else if (first != e) first.addSuppressed(e);
					if (e instanceof SQLException) errors.put(entry.getKey(), factory.getExceptionFactory().createException(e));
					// 只对仍打开的原物理连接做一次释放补救，绝不回放事务。
					if (object instanceof Connection)
					{
						Connection connection = (Connection) object;
						try { if (!connection.isClosed()) connection.close(); }
						catch (Throwable cleanup) { if (cleanup != first) first.addSuppressed(cleanup); }
					}
				}
			}
			if (first == null) return closed;
			// 没有活动分支成功关闭时，不能按遍历顺序选择摘除哪一库。
			boolean hasActiveSuccess = !java.util.Collections.disjoint(expected, closed.keySet());
			for (Map.Entry<D, E> entry : errors.entrySet())
			{
				E error = entry.getValue();
				if (hasActiveSuccess) removeFailure(factory, entry.getKey(), expected, error);
			}
			if (first instanceof Error) throw (Error) first;
			if (first instanceof RuntimeException) throw (RuntimeException) first;
			throw factory.getExceptionFactory().createException(first);
		}
		Map<D, T> before = snapshot(factory);
		if (!complete(factory, before)) throw factory.getExceptionFactory().createException("Incomplete H2 validation branches");

		AtomicReference<Exception> failure = new AtomicReference<>();
		AtomicBoolean changed = new AtomicBoolean();
		PreparedResources resources = (this == PREPARE) ? new PreparedResources() : null;
		try
		{
			Invoker<Z, D, T, R, E> checked = (database, object) -> {
				// 校验期间即使原对象随后被放回，也不能接受替换对象的成功结果。
				if (object == null || before.get(database) != object)
				{
					changed.set(true);
				}
				try
				{
					R result = invoker.invoke(database, object);
					if (resources != null)
					{
						if (result != null) resources.add((PreparedStatement) result);
						else changed.set(true);
					}
					return result;
				}
				catch (Exception e)
				{
					failure.compareAndSet(null, e);
					throw e;
				}
			};
			Map.Entry<SortedMap<D, R>, SortedMap<D, E>> collected;
			if (this == PREPARE) collected = PREPARER.collectResults(factory, checked, before);
			else
			{
				SortedMap<D, R> successes = new TreeMap<>();
				SortedMap<D, E> errors = new TreeMap<>();
				for (Map.Entry<D, T> entry : before.entrySet())
				{
					try { successes.put(entry.getKey(), checked.invoke(entry.getKey(), entry.getValue())); }
					catch (Exception e) { errors.put(entry.getKey(), factory.getExceptionFactory().createException(e)); }
				}
				collected = new java.util.AbstractMap.SimpleImmutableEntry<>(successes, errors);
			}
			if (changed.get() || expected != factory.getDatabaseCluster().getBalancer().getDatabases()
					|| !complete(factory, before) || !before.equals(snapshot(factory))
					|| before.size() != collected.getKey().size() + collected.getValue().size())
			{
				if (failure.get() != null) throw factory.getExceptionFactory().createException(failure.get());
				throw factory.getExceptionFactory().createException("H2 validation branches changed");
			}
			return resolve(factory, collected, expected);
		}
		catch (Exception | Error e)
		{
			if (resources != null) resources.discard(e);
			throw e;
		}
	}

	// 只看现有对象。get 会补建物理连接并回放设置，不能用来核对校验对象。
	static <Z, D extends Database<Z>, T, E extends Exception> Map<D, T> snapshot(ProxyFactory<Z, D, T, E> factory)
	{
		Map<D, T> objects = new IdentityHashMap<>();
		factory.entries().forEach(entry -> objects.put(entry.getKey(), entry.getValue()));
		return objects;
	}

	private static <Z, D extends Database<Z>, T, E extends Exception> boolean complete(ProxyFactory<Z, D, T, E> factory, Map<D, T> objects)
	{
		return !objects.isEmpty() && !objects.containsValue(null) && objects.keySet().equals(factory.getDatabaseCluster().getBalancer());
	}

	/** 并行 prepare 未能交付代理时，关闭已创建和取消后迟到的语句。锁内不调用 JDBC。 */
	private static final class PreparedResources
	{
		private final List<PreparedStatement> statements = new ArrayList<>();
		private Throwable failure;

		void add(PreparedStatement statement)
		{
			synchronized (this)
			{
				if (this.failure == null)
				{
					this.statements.add(statement);
					return;
				}
			}
			close(statement, this.failure);
		}

		void discard(Throwable cause)
		{
			synchronized (this)
			{
				this.failure = cause;
			}
			for (PreparedStatement statement : this.statements) close(statement, cause);
		}

		private static void close(AutoCloseable statement, Throwable cause)
		{
			try { statement.close(); }
			catch (Exception e) { if (e != cause) cause.addSuppressed(e); }
		}
	}
}
