/*
 * HA-JDBC: High-Availability JDBC
 * Copyright (C) 2012  Paul Ferraro
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package net.sf.hajdbc.sql;

import net.sf.hajdbc.*;
import net.sf.hajdbc.balancer.Balancer;
import net.sf.hajdbc.cache.DatabaseMetaDataCache;
import net.sf.hajdbc.codec.Decoder;
import net.sf.hajdbc.dialect.Dialect;
import net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator;
import net.sf.hajdbc.distributed.CommandDispatcherFactory;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.durability.Durability;
import net.sf.hajdbc.durability.InvocationEvent;
import net.sf.hajdbc.durability.InvokerEvent;
import net.sf.hajdbc.io.InputSinkStrategy;
import net.sf.hajdbc.lock.LockManager;
import net.sf.hajdbc.lock.distributed.DistributedLockManager;
import net.sf.hajdbc.logging.Level;
import net.sf.hajdbc.logging.Logger;
import net.sf.hajdbc.logging.LoggerFactory;
import net.sf.hajdbc.management.*;
import net.sf.hajdbc.state.DatabaseEvent;
import net.sf.hajdbc.state.StateManager;
import net.sf.hajdbc.state.distributed.DistributedManager;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
import net.sf.hajdbc.state.distributed.NodeState;
import net.sf.hajdbc.state.health.ClusterHealth;
import net.sf.hajdbc.state.health.ClusterHealthImpl;
import net.sf.hajdbc.state.health.NodeDatabaseRestoreListener;
import net.sf.hajdbc.state.health.NodeHealth;
import net.sf.hajdbc.state.health.NodeStateListener;
import net.sf.hajdbc.state.sync.SyncMgr;
import net.sf.hajdbc.sync.SynchronizationContext;
import net.sf.hajdbc.sync.SynchronizationContextImpl;
import net.sf.hajdbc.tx.TransactionIdentifierFactory;
import net.sf.hajdbc.util.LocalHost;
import net.sf.hajdbc.util.StopWatch;
import net.sf.hajdbc.util.Tracer;
import net.sf.hajdbc.util.concurrent.cron.CronExpression;
import net.sf.hajdbc.util.concurrent.cron.CronThreadPoolExecutor;

import javax.management.JMException;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;

import static net.sf.hajdbc.sql.AbstractDatabase.H2;

/**
 * @author paul
 *
 */
@MBean
public class DatabaseClusterImpl<Z, D extends Database<Z>> implements DatabaseCluster<Z, D>
{
	static final Logger logger = LoggerFactory.getLogger(DatabaseClusterImpl.class);
	public static final String STARTUP_LOCAL_DATABASE_TIMEOUT_PROPERTY = "ha-jdbc.startup.local-database-timeout-millis";
	public static final String STARTUP_ACTIVE_DATABASE_TIMEOUT_PROPERTY = "ha-jdbc.startup.active-database-timeout-millis";
	public static final String STARTUP_RETRY_INTERVAL_PROPERTY = "ha-jdbc.startup.retry-interval-millis";
	public static final long DEFAULT_STARTUP_TIMEOUT_MILLIS = 60_000L;
	public static final long DEFAULT_STARTUP_RETRY_INTERVAL_MILLIS = 1_000L;
	
	private final String id;
	
	final DatabaseClusterConfiguration<Z, D> configuration;
	
	private Balancer<Z, D> balancer;
	private Dialect dialect;
	private Durability<Z, D> durability;
	private DatabaseMetaDataCache<Z, D> databaseMetaDataCache;
	private DatabaseClusterListener databaseMetaDataCacheListener;
	private ExecutorService executor;
	private Decoder decoder;
	private CronThreadPoolExecutor cronExecutor;
	private LockManager lockManager;
	private StateManager stateManager;
	private InputSinkStrategy<? extends Object> sinkSourceFactory;
	
	private boolean active = false;
	private volatile String localDbId = null;

	
	private final List<DatabaseClusterConfigurationListener<Z, D>> configurationListeners = new CopyOnWriteArrayList<DatabaseClusterConfigurationListener<Z, D>>();	
	private final List<DatabaseClusterListener> clusterListeners = new CopyOnWriteArrayList<DatabaseClusterListener>();
	private final List<SynchronizationListener> synchronizationListeners = new CopyOnWriteArrayList<SynchronizationListener>();
  private final List<NodeStateListener> nodeStateListeners = new CopyOnWriteArrayList<>();
  private final Object noticeLock = new Object();
  private final Object roleCallbackLock = new Object();
  private String pendingNotice;
  private volatile String handoffNoticeStatus = "IDLE";
  private String cleanedPeerOperation;
  private final Map<String,Integer> outstandingCloses = new HashMap<>();
  private final Set<String> uncertainCloses = new HashSet<>();
  private final List<NodeDatabaseRestoreListener> nodeDatabaseRestoreListeners = new CopyOnWriteArrayList<>();

	public DatabaseClusterImpl(String id, DatabaseClusterConfiguration<Z, D> configuration, DatabaseClusterConfigurationListener<Z, D> listener)
	{
		this.id = id;
		this.configuration = configuration;
		
		if (listener != null)
		{
			this.configurationListeners.add(listener);
		}
	}

	/**
	 * Deactivates the specified database.
	 * @param databaseId a database identifier
	 * @throws IllegalArgumentException if no database exists with the specified identifier.
	 */
	@ManagedOperation
	public void deactivate(String databaseId)
	{
		this.deactivate(this.getDatabase(databaseId), this.stateManager);
	}

	/**
	 * Synchronizes, using the default strategy, and reactivates the specified database.
	 * @param databaseId a database identifier
	 * @throws IllegalArgumentException if no database exists with the specified identifier.
	 * @throws IllegalStateException if synchronization fails.
	 */
	@ManagedOperation
	public void activate(String databaseId)
	{
		this.activate(databaseId, this.configuration.getDefaultSynchronizationStrategy());
	}

	/**
	 * Synchronizes, using the specified strategy, and reactivates the specified database.
	 * @param databaseId a database identifier
	 * @param strategyId the identifer of a synchronization strategy
	 * @throws IllegalArgumentException if no database exists with the specified identifier, or no synchronization strategy exists with the specified identifier.
	 * @throws IllegalStateException if synchronization fails.
	 */
	@ManagedOperation
	public void activate(String databaseId, String strategyId)
	{
		SynchronizationStrategy strategy = this.configuration.getSynchronizationStrategyMap().get(strategyId);
		
		if (strategy == null)
		{
			throw new IllegalArgumentException(Messages.INVALID_SYNC_STRATEGY.getMessage(strategyId));
		}
		
		try
		{
			if (this.activate(this.getDatabase(databaseId), strategy))
			{
				logger.log(Level.INFO, Messages.DATABASE_ACTIVATED.getMessage(this, databaseId));
			}
		}
		catch (SQLException e)
		{
			logger.log(Level.WARN, e, Messages.DATABASE_ACTIVATE_FAILED.getMessage(this, databaseId));
			
			SQLException exception = e.getNextException();
			
			while (exception != null)
			{
				logger.log(Level.ERROR, exception);
				
				exception = exception.getNextException();
			}

			throw new IllegalStateException(e.toString());
		}
		catch (InterruptedException e)
		{
			logger.log(Level.WARN, e);
			
			Thread.currentThread().interrupt();
		}
	}
	
	/**
	 * Determines whether or not the specified database is responsive
	 * @param databaseId a database identifier
	 * @return true, if the database is alive, false otherwise
	 * @throws IllegalArgumentException if no database exists with the specified identifier.
	 */
	@ManagedOperation
	public boolean isAlive(String databaseId)
	{
		return this.isAlive(this.getDatabase(databaseId), Level.WARN);
	}
	
	/**
	 * Returns a collection of active databases in this cluster.
	 * @return a list of database identifiers
	 */
	@ManagedAttribute
	public Set<String> getActiveDatabases()
	{
		Set<String> databases = new TreeSet<String>();
		
		for (D database: this.balancer)
		{
			databases.add(database.getId());
		}
		
		return databases;
	}
	
	/**
	 * Returns a collection of inactive databases in this cluster.
	 * @return a collection of database identifiers
	 */
	@ManagedAttribute
	public Set<String> getInactiveDatabases()
	{
		Set<String> databases = new TreeSet<String>(this.configuration.getDatabaseMap().keySet());
		
		for (D database: this.balancer)
		{
			databases.remove(database.getId());
		}
		
		return databases;
	}
	
	/**
	 * Return the current HA-JDBC version
	 * @return the current version
	 */
	@ManagedAttribute
	public String getVersion()
	{
		return Version.CURRENT.toString();
	}

	/**
	 * Removes the specified database from the cluster.
	 * @param databaseId a database identifier
	 * @throws JMException 
	 * @throws IllegalArgumentException if database already exists.
	 */
	@ManagedOperation
	public void add(String databaseId) throws JMException
	{
		D database = this.configuration.getDatabaseFactory().createDatabase(databaseId);
		
		if (this.configuration.getDatabaseMap().putIfAbsent(databaseId, database) != null)
		{
			throw new IllegalArgumentException(Messages.DATABASE_ALREADY_EXISTS.getMessage(databaseId, this));
		}
		
		this.configuration.getMBeanRegistrar().register(this, database);
		
		for (DatabaseClusterConfigurationListener<Z, D> listener: this.configurationListeners)
		{
			listener.added(database, this.configuration);
		}
	}
	
	/**
	 * Removes the specified database from the cluster.
	 * @param databaseId a database identifier
	 * @throws IllegalStateException if database is still active.
	 */
	@ManagedOperation
	public void remove(String databaseId)
	{
		D database = this.getDatabase(databaseId);
		
		if (this.balancer.contains(database))
		{
			throw new IllegalStateException(Messages.DATABASE_STILL_ACTIVE.getMessage(this, databaseId));
		}

		this.configuration.getMBeanRegistrar().unregister(this, database);
		
		this.configuration.getDatabaseMap().remove(databaseId);

		for (DatabaseClusterConfigurationListener<Z, D> listener: this.configurationListeners)
		{
			listener.removed(database, this.configuration);
		}
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getId()
	 */
	@ManagedAttribute
	@Override
	public String getId()
	{
		return this.id;
	}

	@Override
	public String toString()
	{
		return this.id;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#isActive()
	 */
	@ManagedAttribute
	@Override
	public boolean isActive()
	{
		return this.active;
	}

  @Override
  public void changeState(NodeState oldState, NodeState newState) {
    Iterator<NodeStateListener> iterator = nodeStateListeners.iterator();
    while (iterator.hasNext()){
			NodeStateListener listener = iterator.next();
			this.executor.submit(()->{
				try {
					if (tracksHandoffCleanup()) {
						synchronized (roleCallbackLock) {
							if (getClusterHealth().getState() == newState) listener.changeState(oldState, newState);
						}
					} else {
						listener.changeState(oldState, newState);
					}
				}catch (Exception e){
					logger.log(Level.WARN,e);
				}
			});
    }
  }

  /**
	 * Returns the set of synchronization strategies available to this cluster.
	 * @return a set of synchronization strategy identifiers
	 */
	@ManagedAttribute
	public Set<String> getSynchronizationStrategies()
	{
		return new TreeSet<String>(this.configuration.getSynchronizationStrategyMap().keySet());
	}
	
	/**
	 * Returns the default synchronization strategy used by this cluster.
	 * @return a synchronization strategy identifier
	 */
	@ManagedAttribute
	public String getDefaultSynchronizationStrategy()
	{
		return this.configuration.getDefaultSynchronizationStrategy();
	}

	/**
	 * Flushes this cluster's cache of DatabaseMetaData.
	 */
	@ManagedOperation
	@Description("Flushes this cluster's cache of database meta data")
	public void flushMetaDataCache()
	{
		try
		{
			this.databaseMetaDataCache.flush();
		}
		catch (SQLException e)
		{
			throw new IllegalStateException(e.toString(), e);
		}
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#addConfigurationListener(net.sf.hajdbc.DatabaseClusterConfigurationListener)
	 */
	@ManagedOperation
	@Override
	public void addConfigurationListener(DatabaseClusterConfigurationListener<Z, D> listener)
	{
		this.configurationListeners.add(listener);
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#addListener(net.sf.hajdbc.DatabaseClusterListener)
	 */
	@ManagedOperation
	@Override
	public void addListener(DatabaseClusterListener listener)
	{
		this.clusterListeners.add(listener);
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#addSynchronizationListener(net.sf.hajdbc.SynchronizationListener)
	 */
	@ManagedOperation
	@Override
	public void addSynchronizationListener(SynchronizationListener listener)
	{
		this.synchronizationListeners.add(listener);
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#removeConfigurationListener(net.sf.hajdbc.DatabaseClusterConfigurationListener)
	 */
	@ManagedOperation
	@Override
	public void removeConfigurationListener(DatabaseClusterConfigurationListener<Z, D> listener)
	{
		this.configurationListeners.remove(listener);
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#removeListener(net.sf.hajdbc.DatabaseClusterListener)
	 */
	@ManagedOperation
	@Override
	public void removeListener(DatabaseClusterListener listener)
	{
		this.clusterListeners.remove(listener);
	}

  @Override
  public void addListener(NodeStateListener listener) {
    nodeStateListeners.add(listener);
  }

  @Override
  public void removeListener(NodeStateListener listener) {
    nodeStateListeners.remove(listener);
  }

	@Override
	public void addListener(NodeDatabaseRestoreListener listener) {
		nodeDatabaseRestoreListeners.add(listener);
	}

	@Override
	public void removeListener(NodeDatabaseRestoreListener listener) {
		nodeDatabaseRestoreListeners.remove(listener);
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#removeSynchronizationListener(net.sf.hajdbc.SynchronizationListener)
	 */
	@ManagedOperation
	@Override
	public void removeSynchronizationListener(SynchronizationListener listener)
	{
		this.synchronizationListeners.remove(listener);
	}


	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#activate(net.sf.hajdbc.Database, net.sf.hajdbc.state.StateManager)
	 */
	@Override
	public boolean activate(D database, StateManager manager)
	{
		return activate(database, manager, false, null);
	}

	public boolean applyRemoteDatabaseEvent(D database, StateManager manager, String stamp, boolean activating) {
		return activating ? activate(database, manager, true, stamp) : deactivate(database, manager, true, stamp);
	}

	String currentWireStamp(String id) {
		H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
		return recovery == null || !recovery.requiresHandoffRouteStamp() ? null : recovery.getHandoffRouteStamp(id);
	}

	private boolean activate(D database, StateManager manager, boolean remote, String stamp) {
		boolean added;
		DatabaseEvent event;
		boolean tracked = tracksHandoffCleanup();
		DistributedStateManager<?, ?> distributed = manager instanceof DistributedStateManager
			? (DistributedStateManager<?, ?>) manager : null;
		synchronized (outstandingCloses) {
			String current = currentWireStamp(database.getId());
			if (remote && !Objects.equals(current, stamp)) return false;
			if (!recoveryAllows(database)) {
				this.balancer.remove(database);
				database.setActive(false);
				logger.log(Level.WARN, "Keep isolated H2 database inactive: {0}", database.getId());
				return false;
			}
			event = new DatabaseEvent(database, current);
			added = this.balancer.add(database);
			if (added) {
				database.setActive(true);
				if (tracked) {
					StateManager local = distributed == null ? manager : distributed.getLocalStateManager();
					local.activated(event);
				}
			}
		}
		
		if (added)
		{
			if (database.isDirty())
			{
				database.clean();
			}
			
			if (!tracked) manager.activated(event);
			else if (distributed != null) distributed.broadcastActivation(event);
			
			for (DatabaseClusterListener listener: this.clusterListeners)
			{
				listener.activated(event);
			}
		}
		return added;
	}
	
	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#deactivate(net.sf.hajdbc.Database, net.sf.hajdbc.state.StateManager)
	 */
	@Override
	public boolean deactivate(D database, StateManager manager)
	{
		return deactivate(database, manager, false, null);
	}

	private boolean deactivate(D database, StateManager manager, boolean remote, String stamp) {
		if(Tracer.db_state.isTrace()){
			logger.log(Level.WARN, new Exception("trace db_state"),"deactivate {0}", database.getId());
		}
		boolean tracked = tracksHandoffCleanup();
		DatabaseEvent event;
		synchronized (outstandingCloses) {
			String current = currentWireStamp(database.getId());
			if (remote && !Objects.equals(current, stamp)) return false;
			if (remote && database.isLocal()) {
				H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
				if (recovery != null && recovery.hasAcceptedLocalHandoff()) return false;
			}
			event = new DatabaseEvent(database, current);
			if (!this.balancer.remove(database)) return false;
			database.setActive(false);
			if (tracked) registerClose(database.getId());
		}
		boolean completed = false;
		try {
			manager.deactivated(event);
			
			for (DatabaseClusterListener listener: this.clusterListeners)
			{
				listener.deactivated(event);
			}
      if(database.isLocal() && (getClusterHealth() != null)){
        getClusterHealth().setState(NodeState.offline);
      }
			completed = true;
			return true;
		} finally {
			if (tracked) completeClose(database.getId(), completed);
		}
	}

	boolean tracksHandoffCleanup() {
		H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
		return recovery != null && (recovery.tracksHandoffWrites() || recovery.requiresHandoffRouteStamp());
	}

	private void registerClose(String databaseId) {
		synchronized (outstandingCloses) {
			outstandingCloses.merge(databaseId, 1, Integer::sum);
		}
	}

	private void completeClose(String databaseId, boolean completed) {
		synchronized (outstandingCloses) {
			if (!completed) uncertainCloses.add(databaseId);
			int count = outstandingCloses.get(databaseId) - 1;
			if (count == 0) outstandingCloses.remove(databaseId);
			else outstandingCloses.put(databaseId, count);
		}
	}

	/** 任务仍按数据库键关闭旧句柄。最后一个任务实际退出后才能重新使用同一键。 */
	void submitHandoffClose(String databaseId, Runnable close) {
		registerClose(databaseId);
		try {
			getExecutor().execute(() -> {
				boolean completed = false;
				try {
					close.run();
					completed = true;
				} finally { completeClose(databaseId, completed); }
			});
		} catch (java.util.concurrent.RejectedExecutionException rejected) {
			completeClose(databaseId, false);
			throw rejected;
		}
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getBalancer()
	 */
	@Override
	public Balancer<Z, D> getBalancer()
	{
		return this.balancer;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getDatabase(java.lang.String)
	 */
	@Override
	public D getDatabase(String id)
	{
		D database = this.configuration.getDatabaseMap().get(id);
		
		if (database == null)
		{
			throw new IllegalArgumentException(Messages.INVALID_DATABASE.getMessage(this, id));
		}
		
		return database;
	}

	@Override
	public D getDatabaseByIp(String ip) {
		D find = null;
		Iterator<D> iterator = this.configuration.getDatabaseMap().values().iterator();
		while(iterator.hasNext()){
			D next = iterator.next();
			if(next.getIp().equals(ip)){
				find = next;
				break;
			}
		}
		return find;
	}

	@Override
	public void addDatabase(D database) {
		this.configuration.getDatabaseMap().putIfAbsent(database.getId(),database);
	}

	private void checkLocalDb() throws InterruptedException {
		long deadline = deadline(STARTUP_LOCAL_DATABASE_TIMEOUT_PROPERTY, DEFAULT_STARTUP_TIMEOUT_MILLIS);
		while(this.localDbId==null) {
			for (D db : this.configuration.getDatabaseMap().values()) {
				if (LocalHost.getAllIp().contains(db.getIp())) {
					// 初始化失败重试可能复用已经 local/active 的配置对象，识别不能变成重复改配。
					if (!db.isLocal()) db.setLocal(true);
					this.localDbId = db.getId();
					break;
				}
			}
			if (isExpired(deadline)) {
				throw new IllegalStateException("Timed out waiting for local database. all db: " + this.configuration.getDatabaseMap().values());
			}
			logger.log(Level.WARN,"checkLocalDb not find local db. all db: {0}",this.configuration.getDatabaseMap().values());
			Thread.sleep(startupRetryInterval());
		}
	}
	/**
	 *
	 * @see DatabaseCluster#getLocalDatabase()
	 */
	@Override
		public D getLocalDatabase() {
		D local = null;
			String id = this.localDbId;
			if (id == null) {
				synchronized (this) {
					try {
						checkLocalDb();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
					id = this.localDbId;
				}
		}
			// 启动等待持有实例监视器；已识别的配置读取不能挡住负责激活的健康/恢复线程。
			// 这里只读取本机标识，活动资格仍由恢复记录与既有激活入口控制。
			if(id!=null) {
			Iterator<D> iterator = this.configuration.getDatabaseMap().values().iterator();
			while (iterator.hasNext()) {
				D database = iterator.next();
					if (database.getId().equals(id)) {
					local = database;
					break;
				}
			}
		}
		return local;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getDatabaseMetaDataCache()
	 */
	@Override
	public DatabaseMetaDataCache<Z, D> getDatabaseMetaDataCache()
	{
		return this.databaseMetaDataCache;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getDialect()
	 */
	@Override
	public Dialect getDialect()
	{
		return this.dialect;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getDurability()
	 */
	@Override
	public Durability<Z, D> getDurability()
	{
		return this.durability;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getLockManager()
	 */
	@Override
	public LockManager getLockManager()
	{
		return this.lockManager;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getExecutor()
	 */
	@Override
	public ExecutorService getExecutor()
	{
		return this.executor;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getTransactionMode()
	 */
	@Override
	public TransactionMode getTransactionMode()
	{
		return this.configuration.getTransactionMode();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getStateManager()
	 */
	@Override
	public StateManager getStateManager()
	{
		return this.stateManager;
	}

  @Override
  public ClusterHealth getClusterHealth() {
		if(stateManager instanceof  DistributedStateManager) {
			return ((DistributedStateManager) stateManager).getHealth();
		}
		return null;
  }

  /** 本地持久交接状态；仅查询，不触发恢复、选主或网络请求。 */
  @ManagedAttribute
  public String getH2HandoffStatus() {
    net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator<?, ?> recovery =
        net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator.get(this);
    return recovery == null ? "UNAVAILABLE" : recovery.getHandoffStatus();
  }

  private ClusterHealthImpl handoffHealth() throws IOException {
    ClusterHealth health = getClusterHealth();
    if (!(health instanceof ClusterHealthImpl)) throw new IOException("H2 planned handoff requires distributed health");
    return (ClusterHealthImpl)health;
  }

  @ManagedOperation
  public void prepareH2HandoffStandby(long sequence, String operation) throws IOException {
    handoffHealth().prepareHandoffStandby(sequence, operation);
  }

  @ManagedOperation
  public void prepareH2HandoffSource(long sequence, String operation) throws IOException {
    handoffHealth().prepareHandoffSource(sequence, operation);
  }

  @ManagedOperation
  public String sealH2Handoff(long sequence, String operation) throws IOException {
    return handoffHealth().sealHandoff(sequence, operation);
  }

  @ManagedOperation
  public void cancelH2HandoffSource(long sequence, String operation) throws IOException {
    handoffHealth().cancelHandoffSource(sequence, operation);
  }

  @ManagedOperation
  public void acceptH2Handoff(String receipt) throws IOException {
    ClusterHealthImpl health = handoffHealth();
    if (health.alreadyAcceptedHandoff(receipt)) return;
    H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
    if (recovery == null) throw new IOException("H2 handoff is unavailable");
    health.publishAcceptedHandoff(recovery.acceptHandoff(receipt));
  }

  @ManagedOperation
  public void retryH2HandoffNotification(String operation) throws IOException {
    handoffHealth().retryHandoffNotification(operation);
  }

  @ManagedAttribute
  public String getH2HandoffNotificationStatus() { return handoffNoticeStatus; }

  boolean eligibleLocalHandoff(String operation) {
    H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
    return recovery != null && recovery.isLocalEligible() && recovery.isAcceptedLocalHandoff(operation);
  }

  boolean isolatedHandoffPeer(String databaseId) {
    H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
    return recovery != null && !recovery.allowsHandoffRoute(databaseId);
  }

  /** 返回仅表示已向已有角色监听器发出通知。VIP 归属与业务就绪由外部探针确认。 */
  public void notifyAcceptedHandoff(String operation, NodeState old) throws IOException {
    synchronized (noticeLock) {
      if (!eligibleLocalHandoff(operation) || !getClusterHealth().isHost())
        throw new IOException("No matching published local handoff role");
      if (operation.equals(pendingNotice)) return;
      if (pendingNotice != null || nodeStateListeners.isEmpty())
        throw new IOException("H2 handoff role listener is unavailable or busy");
      pendingNotice = operation;
      handoffNoticeStatus = "QUEUED:" + operation;
      try {
        executor.execute(() -> {
          boolean delivered = false;
          try {
            boolean success = true;
            synchronized (roleCallbackLock) {
              for (NodeStateListener listener : nodeStateListeners) {
                if (!eligibleLocalHandoff(operation) || !getClusterHealth().isHost()) return;
                try {
                  listener.changeState(old, NodeState.host);
                } catch (RuntimeException failure) {
                  success = false;
                  logger.log(Level.WARN, failure, "H2 handoff role listener failed");
                }
              }
            }
            delivered = success;
          } catch (RuntimeException failure) {
            logger.log(Level.WARN, failure, "H2 handoff role notification failed");
          } finally {
            synchronized (noticeLock) {
              handoffNoticeStatus = (delivered ? "DELIVERED:" : "RETRY_REQUIRED:") + operation;
              pendingNotice = null;
            }
          }
        });
      } catch (RuntimeException failure) {
        pendingNotice = null;
        handoffNoticeStatus = "RETRY_REQUIRED:" + operation;
        throw new IOException("H2 handoff role notification was not queued", failure);
      }
    }
  }

  /** 受保护恢复已为本机建好路由。只做本地摘库与状态修复，禁止向已隔离的旧主广播。 */
  public void prepareAcceptedHandoffRoutes(String operation, StateManager localState) throws IOException {
    if (!eligibleLocalHandoff(operation))
      throw new IOException("No matching eligible H2 handoff");
    D local = getLocalDatabase();
    if (configuration.getDatabaseMap().size() != 2 || local == null || !local.isLocal()
        || !local.isActive() || !balancer.contains(local) || !localState.getActiveDatabases().contains(local.getId()))
      throw new IOException("The local restored H2 database is not active");
    for (D peer : configuration.getDatabaseMap().values()) {
      if (peer.getId().equals(local.getId())) continue;
      if (peer.isLocal() || !isolatedHandoffPeer(peer.getId()))
        throw new IOException("The old H2 host is not isolated");
      // 收到的旧活动列表也可能先移除 balancer 项；不能据此跳过对旧 proxy 的关闭。
      synchronized (outstandingCloses) {
        balancer.remove(peer);
        if (peer.isActive()) peer.setActive(false);
      }
      if (localState.getActiveDatabases().contains(peer.getId())) localState.deactivated(new DatabaseEvent(peer));
      if (!operation.equals(cleanedPeerOperation)) {
        DatabaseEvent event = new DatabaseEvent(peer);
        for (DatabaseClusterListener listener : clusterListeners) listener.deactivated(event);
        cleanedPeerOperation = operation;
      }
    }
    if (balancer.size() != 1 || !balancer.contains(local)
        || !localState.getActiveDatabases().equals(Collections.singleton(local.getId())))
      throw new IOException("H2 handoff local routing is incomplete");
  }

  public boolean isHandoffRouteReady(String databaseId) {
    synchronized (outstandingCloses) {
      D database = configuration.getDatabaseMap().get(databaseId);
      return database != null && database.isActive() && balancer.contains(database)
          && !outstandingCloses.containsKey(databaseId) && !uncertainCloses.contains(databaseId);
    }
  }

  /** 仅由持有交权凭据的新主调度；协调者再次核对凭据、成员和旧主的受限启动。 */
  public void synchronizeReturningHandoffPeer(String databaseId) throws Exception {
    H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
    ClusterHealth health = getClusterHealth();
    if (recovery == null || health == null || !health.isHost() || !databaseId.equals(recovery.rejoiningTarget())) return;
    D database = getDatabase(databaseId);
    SynchronizationStrategy strategy = configuration.getSynchronizationStrategyMap().get(configuration.getDefaultSynchronizationStrategy());
    if (database == null || database.isLocal() || !(strategy instanceof net.sf.hajdbc.sync.DumpRestoreSynchronizationStrategy))
      throw new IOException("H2 peer rejoin requires a remote target and protected dump/restore");
    synchronized (outstandingCloses) {
      if (outstandingCloses.containsKey(databaseId) || uncertainCloses.contains(databaseId)) return;
    }
    synchronized (database) {
      recovery.synchronizeRejoiningTarget(databaseId, () -> synchronizeH2Data(database, strategy, recovery));
    }
  }

  /** 拒绝旧窗口的激活与摘除其读写路由互斥，持锁范围仅限本地路由集合。 */
  public void retainCancelledHandoffSource(String operation, String localId) {
    synchronized (outstandingCloses) {
      H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
      if (recovery == null || !("SOURCE_REVOKED:" + operation).equals(recovery.getHandoffStatus()))
        throw new IllegalStateException("H2 source handoff has not been revoked");
      D local = getDatabase(localId);
      if (local == null || !local.isLocal()) throw new IllegalStateException("Local H2 source unavailable");
      for (D database : configuration.getDatabaseMap().values()) {
        if (!local.getId().equals(database.getId())) balancer.remove(database);
      }
      if (balancer.size() != 1 || !balancer.contains(local))
        throw new IllegalStateException("H2 cancellation requires the local source as its only route");
    }
  }

  @Override
  public DistributedManager<Z, D> getDistributedManager() {
		if(stateManager instanceof DistributedManager) {
			return ((DistributedManager) stateManager);
		}
		return null;
  }

  @Override
	public ThreadFactory getThreadFactory()
	{
		return this.configuration.getThreadFactory();
	}

	@Override
	public Decoder getDecoder()
	{
		return this.decoder;
	}

	@Override
	public InputSinkStrategy<? extends Object> getInputSinkStrategy()
	{
		return this.sinkSourceFactory;
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#getTransactionIdentifierFactory()
	 */
	@Override
	public TransactionIdentifierFactory<? extends Object> getTransactionIdentifierFactory()
	{
		return this.configuration.getTransactionIdentifierFactory();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#isCurrentDateEvaluationEnabled()
	 */
	@Override
	public boolean isCurrentDateEvaluationEnabled()
	{
		return this.configuration.isCurrentDateEvaluationEnabled();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#isCurrentTimeEvaluationEnabled()
	 */
	@Override
	public boolean isCurrentTimeEvaluationEnabled()
	{
		return this.configuration.isCurrentTimeEvaluationEnabled();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#isCurrentTimestampEvaluationEnabled()
	 */
	@Override
	public boolean isCurrentTimestampEvaluationEnabled()
	{
		return this.configuration.isCurrentTimestampEvaluationEnabled();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#isIdentityColumnDetectionEnabled()
	 */
	@Override
	public boolean isIdentityColumnDetectionEnabled()
	{
		return this.configuration.isIdentityColumnDetectionEnabled();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#isRandEvaluationEnabled()
	 */
	@Override
	public boolean isRandEvaluationEnabled()
	{
		return this.configuration.isRandEvaluationEnabled();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.DatabaseCluster#isSequenceDetectionEnabled()
	 */
	@Override
	public boolean isSequenceDetectionEnabled()
	{
		return this.configuration.isSequenceDetectionEnabled();
	}

	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.Lifecycle#start()
	 */
	@Override
	public synchronized void start() throws Exception
	{
		if (this.active) {
			return;
		}
		
		this.decoder = this.configuration.getDecoderFactory().createDecoder(this.id);
		this.lockManager = this.configuration.getLockManagerFactory().createLockManager();
		this.stateManager = this.configuration.getStateManagerFactory().createStateManager(this);
		
		CommandDispatcherFactory dispatcherFactory = this.configuration.getDispatcherFactory();
		
		if (dispatcherFactory != null)
		{
			this.lockManager = new DistributedLockManager(this, dispatcherFactory);
			this.stateManager = new DistributedStateManager<Z, D>(this, dispatcherFactory, this.configuration.getDatabaseMap().values());
		}
		
		this.balancer = this.configuration.getBalancerFactory().createBalancer(new TreeSet<D>());
		this.dialect = this.configuration.getDialectFactory().createDialect();
		this.durability = this.configuration.getDurabilityFactory().createDurability(this);
		this.executor = this.configuration.getExecutorProvider().getExecutor(this.configuration.getThreadFactory());
		this.sinkSourceFactory = this.configuration.getInputSinkProvider().createInputSinkStrategy();
		
		try {
			this.lockManager.start();
			this.stateManager.start();
			if(this.getLocalDatabase()!=null) {
				recoverDatabase(true);
				scheduleDetection();
				registerMBean();
				this.active = true;
			}
		} catch (Exception | Error failure) {
			try { stop(); } catch (RuntimeException | Error cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
			throw failure;
		}
	}



	/**
	 * Recover all active databases.
	 */
	private void recoverDatabase(boolean starting) throws InterruptedException {
		Set<String> databases = this.stateManager.getActiveDatabases();
		logger.log(Level.INFO, "Recover all active databases. databases={0}", databases);
		if (!databases.isEmpty())
		{
			for (String databaseId: databases)
			{
				D database = this.getDatabase(databaseId);
				if (database != null)
				{
					synchronized (outstandingCloses) {
						if (!recoveryAllows(database)) { this.balancer.remove(database); database.setActive(false); continue; }
						this.balancer.add(database);
						database.setActive(true);
					}
				}
				else
				{
					logger.log(Level.WARN, Messages.DATABASE_IGNORED.getMessage(), this, databaseId);
				}
			}
		}
		else
		{
			if(starting) {
				for (D database : this.configuration.getDatabaseMap().values()) {
					//没有任何活动数据库时只检测本地才检测是否可以激活
						if (recoveryAllows(database) && ((this.getClusterHealth() == null) || database.isLocal()) && this.isAlive(database, Level.WARN)) {
						this.activate(database, this.stateManager);
					}
				}
			}
		}

		if (starting) {
			// 发现尚未完成和明确隔离都不能交出空路由；旧活动列表也不代表过滤后仍可服务。
			// 状态通道和健康轮已运行，受保护的激活可在等待期间补齐路由，不需放宽隔离。
			long deadline = deadline(STARTUP_ACTIVE_DATABASE_TIMEOUT_PROPERTY, DEFAULT_STARTUP_TIMEOUT_MILLIS);
			while (this.balancer.isEmpty()) {
				if (isExpired(deadline)) {
					throw new IllegalStateException("Timed out waiting for active database. all db: " + this.configuration.getDatabaseMap().values());
				}
				logger.log(Level.INFO, "No usable active database yet; waiting for discovery or automatic recovery");
				Thread.sleep(startupRetryInterval());
			}
			logger.log(Level.INFO, "Active database=" + this.getActiveDatabases());
		}

		Map<InvocationEvent, Map<String, InvokerEvent>> invokers = this.stateManager.recover();
		if (!invokers.isEmpty())
		{
			this.durability.recover(invokers);
		}
		this.databaseMetaDataCache = this.configuration.getDatabaseMetaDataCacheFactory().createCache(this);
		if (this.databaseMetaDataCache instanceof DatabaseClusterListener)
		{
			this.databaseMetaDataCacheListener = (DatabaseClusterListener) this.databaseMetaDataCache;
			this.addListener(this.databaseMetaDataCacheListener);
		}
		try
		{
			this.flushMetaDataCache();
		}
		catch (IllegalStateException e)
		{
			// Ignore - cache will initialize lazily.
		}
	}

	/**
	 *	 Schedule failure and activation detection
	 */
	private void scheduleDetection() {
		CronExpression failureDetectionExpression = this.configuration.getFailureDetectionExpression();
		CronExpression autoActivationExpression = this.configuration.getAutoActivationExpression();
		int threads = requiredThreads(failureDetectionExpression) + requiredThreads(autoActivationExpression);

		if (threads > 0)
		{
			this.cronExecutor = new CronThreadPoolExecutor(threads, this.configuration.getThreadFactory());

			if (failureDetectionExpression != null)
			{
				this.cronExecutor.schedule(new FailureDetectionTask(), failureDetectionExpression);
			}

			if (autoActivationExpression != null)
			{
				this.cronExecutor.schedule(new AutoActivationTask(), autoActivationExpression);
			}
		}
	}

	private void registerMBean() throws JMException {
		MBeanRegistrar<Z, D> registrar = this.configuration.getMBeanRegistrar();

		if (registrar != null)
		{
			registrar.register(this);
			for (D database: this.configuration.getDatabaseMap().values())
			{
				registrar.register(this, database);
			}
		}
	}

	private static int requiredThreads(CronExpression expression)
	{
		return (expression != null) ? 1 : 0;
	}

	private static long deadline(String property, long defaultTimeoutMillis)
	{
		long timeoutMillis = systemMillis(property, defaultTimeoutMillis);
		return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
	}

	private static boolean isExpired(long deadline)
	{
		return System.nanoTime() >= deadline;
	}

	private static long startupRetryInterval()
	{
		return systemMillis(STARTUP_RETRY_INTERVAL_PROPERTY, DEFAULT_STARTUP_RETRY_INTERVAL_MILLIS);
	}

	private static long systemMillis(String property, long defaultValue)
	{
		String value = System.getProperty(property);
		if (value == null) {
			return defaultValue;
		}
		try {
			long millis = Long.parseLong(value);
			return (millis > 0L) ? millis : defaultValue;
		} catch (NumberFormatException e) {
			logger.log(Level.WARN, "Invalid millisecond value for {0}: {1}", property, value);
			return defaultValue;
		}
	}
	
	/**
	 * {@inheritDoc}
	 * @see net.sf.hajdbc.Lifecycle#stop()
	 */
	@SuppressWarnings("AlibabaRemoveCommentedCode")
	@Override
	public synchronized void stop()
	{
		this.active = false;
/*		Don't do this until we can distinguish between embedded databases, and local databases in a separate processes
		if (this.balancer != null)
		{
			// Proactively deactivate any local databases
			for (D database: this.balancer)
			{
				if (database.isLocal())
				{
					this.deactivate(database, this.stateManager);
				}
			}
		}
*/
		MBeanRegistrar<Z, D> registrar = this.configuration.getMBeanRegistrar();

		Throwable failure = null;
		if (registrar != null) {
			failure = cleanupStop(() -> registrar.unregister(this), failure);
			for (D database: this.configuration.getDatabaseMap().values())
				failure = cleanupStop(() -> registrar.unregister(this, database), failure);
		}
		
		if (this.cronExecutor != null)
		{
			failure = cleanupStop(() -> this.cronExecutor.shutdownNow(), failure);
		}
		
		if (this.stateManager != null)
		{
			failure = cleanupStop(this.stateManager::stop, failure);
		}
		
		if (this.lockManager != null)
		{
			failure = cleanupStop(this.lockManager::stop, failure);
		}

		if (this.executor != null)
		{
			failure = cleanupStop(() -> this.executor.shutdownNow(), failure);
		}

		if (this.balancer != null)
		{
			failure = cleanupStop(this.balancer::clear, failure);
		}

		if (this.databaseMetaDataCacheListener != null)
		{
			this.removeListener(this.databaseMetaDataCacheListener);
			this.databaseMetaDataCacheListener = null;
		}
		if (failure instanceof RuntimeException) throw (RuntimeException) failure;
		if (failure instanceof Error) throw (Error) failure;
	}

	private static Throwable cleanupStop(Runnable action, Throwable failure) {
		try { action.run(); } catch (RuntimeException | Error next) {
			if (failure == null) return next;
			if (failure != next) failure.addSuppressed(next);
		}
		return failure;
	}



	@Override
	public boolean isAlive(D database, Level level)
	{
		//在同步中的数据库不可以激活
		if(database.isSyncing()){
			return false;
		}
		try (Connection connection = database.connect(database.getConnectionSource(), database.decodePassword(decoder))){
			return dialect.isValid(connection);
		}catch (Exception e)
		{
			logger.log(level, e.getMessage());
			return false;
		}
	}


	@Override
	public int getNodeCount() {
		return configuration.getDatabaseMap().size();
	}

	@Override
	public SyncMgr getSyncMgr() {
		if(stateManager instanceof  DistributedStateManager) {
			return ((DistributedStateManager) stateManager).getSyncMgr();
		}
		return null;
	}

	@Override
	public List<String> getNodes() {
		List<String> nodes = new ArrayList<>();
		for (D db : configuration.getDatabaseMap().values()) {
			nodes.add(db.getIp());
		}
		return nodes;
	}

	@Override
	public void checkActiveDatabases(Set<String> activeDatabases) {
		for(String db : activeDatabases){
			logger.log(Level.INFO,"sync active database: {0} from other node.", db);
			D database = getDatabase(db);
			synchronized (outstandingCloses) {
				if (currentWireStamp(db) != null) continue;
				if (!recoveryAllows(database)) { this.balancer.remove(database); database.setActive(false); continue; }
				boolean add = this.balancer.add(database);
				if(add){
					logger.log(Level.INFO,"active database {0} is add.", db);
					database.setActive(true);
				}
			}
		}
	}

  final AtomicBoolean activating = new AtomicBoolean(false);

		private boolean recoveryAllows(D database) {
			net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator<?, ?> recovery = net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator.get(this);
			String id = database.getId();
			synchronized (outstandingCloses) {
				if (outstandingCloses.containsKey(id) || uncertainCloses.contains(id)) return false;
			}
			return recovery == null || (recovery.allowsHandoffRoute(id) && recovery.isEligible(id)) || recovery.isApplying(id);
		}

	boolean activate(D database, SynchronizationStrategy strategy) throws SQLException, InterruptedException {

		synchronized (database) {
			if (!this.isAlive(database, Level.INFO) || !stateManager.isValid(database)) {
				return false;
			}
			ClusterHealth clusterHealth = this.getClusterHealth();
			H2RecoveryCoordinator<?, ?> recovery = H2RecoveryCoordinator.get(this);
			String requiredWindow = null;
			if (recovery != null && database.getId().equals(recovery.rejoiningTarget())) return false;
			if(clusterHealth != null && !database.isLocal()){
				//远程节点需要状态正常才允许激活
				Member find = getDistributedManager().getMember(database.getIp());
				if (find != null) {
					NodeHealth nodeHealth = clusterHealth.getNodeHealth(find);
					if (nodeHealth == null || nodeHealth.getState() == null) return false;
					if (NodeState.offline.equals(nodeHealth.getState())) {
						if (!clusterHealth.isHost() || recovery == null || !(strategy instanceof net.sf.hajdbc.sync.DumpRestoreSynchronizationStrategy)) return false;
						requiredWindow = recovery.sourceWindowFor(database.getId());
						if (requiredWindow == null) return false;
					}
				} else {
					return false;
				}
			}else if(clusterHealth != null){
				//本地节点需要状态正常才允许激活
				if(NodeState.offline.equals(clusterHealth.getState())){
					return false;
				}
			}
			if(Tracer.db_state.isTrace()){
				logger.log(Level.WARN, new Exception("trace db_state"),"activate {0}", database.getId());
			}
				if (recovery != null && !recovery.usesLegacySync() && strategy instanceof net.sf.hajdbc.sync.DumpRestoreSynchronizationStrategy)
					return activateProtectedH2(database, strategy, recovery, requiredWindow);
				if (!recoveryAllows(database)) throw new SQLException("Isolated H2 target requires protected dump-restore synchronization");
				StopWatch stopWatch = StopWatch.createStarted();
			Lock lock = this.lockManager.writeLock(null);

			lock.lockInterruptibly();

			try {

				if (this.balancer.contains(database)) {
					return false;
				}
        activating.compareAndSet(false,true);
				if (!this.balancer.isEmpty()) {
					SynchronizationContext<Z, D> context = new SynchronizationContextImpl<Z, D>(this, database);

					try {
						DatabaseEvent event = new DatabaseEvent(database);

						logger.log(Level.INFO, Messages.DATABASE_SYNC_START.getMessage(this, database));

						for (SynchronizationListener listener : this.synchronizationListeners) {
							listener.beforeSynchronization(event);
						}

						strategy.synchronize(context);

						logger.log(Level.INFO, Messages.DATABASE_SYNC_END.getMessage(this, database));

						for (SynchronizationListener listener : this.synchronizationListeners) {
							listener.afterSynchronization(event);
						}
					} finally {
						context.close();
					}
				}

				return this.activate(database, this.stateManager);
			} finally {
        activating.set(false);
				lock.unlock();
				stopWatch.stop();
				logger.log(Level.INFO, "db activate lock time {0}", stopWatch.toString());
			}
		}
	}

		private boolean activateProtectedH2(D database, SynchronizationStrategy strategy,
			net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator<?, ?> recovery, String requiredWindow) throws SQLException, InterruptedException {
			if (this.balancer.contains(database)) return false;
			StopWatch watch = StopWatch.createStarted();
			activating.set(true);
			try {
				recovery.synchronize(database.getId(), () -> synchronizeH2Data(database, strategy, recovery), requiredWindow);
				logger.log(Level.INFO, Messages.DATABASE_SYNC_END.getMessage(this, database));
				return this.balancer.contains(database) && database.isActive();
			} catch (SQLException | InterruptedException failure) { throw failure; }
			catch (Exception failure) { throw new SQLException("Protected H2 synchronization did not complete", failure); }
			finally {
				activating.set(false);
				watch.stop();
				logger.log(Level.INFO, "Protected H2 synchronization time {0}", watch.toString());
			}
		}

		private void synchronizeH2Data(D database, SynchronizationStrategy strategy, H2RecoveryCoordinator<?, ?> recovery) throws Exception {
					D source = getLocalDatabase();
					if (source == null || !recovery.isEligible(source.getId())) throw new SQLException("No eligible local H2 synchronization source");
					try (SynchronizationContextImpl<Z, D> context = new SynchronizationContextImpl<Z, D>(this, database, source)) {
						DatabaseEvent event = new DatabaseEvent(database);
						logger.log(Level.INFO, Messages.DATABASE_SYNC_START.getMessage(this, database));
						for (SynchronizationListener listener : this.synchronizationListeners) listener.beforeSynchronization(event);
						strategy.synchronize(context);
						for (SynchronizationListener listener : this.synchronizationListeners) listener.afterSynchronization(event);
					}
		}

	class FailureDetectionTask implements Runnable
	{
		@Override
		public void run() {
			try {
				if (!DatabaseClusterImpl.this.getClusterHealth().isHost()) {
					return;
				}
        if(activating.get()){
          return;
        }
				Set<D> databases = DatabaseClusterImpl.this.getBalancer();

				int size = databases.size();

				if ((size > 1) || DatabaseClusterImpl.this.configuration.isEmptyClusterAllowed()) {
					List<D> deadList = new ArrayList<D>(size);

					for (D database : databases) {
						boolean alive = DatabaseClusterImpl.this.isAlive(database, Level.WARN);
						boolean valid = stateManager.isValid(database);
						if(Tracer.db_state.isTrace()){
							logger.log(Level.INFO, "db {0} alive={1}, valid={2}", database.getIp(), alive, valid);
						}
						if (!alive||!valid) {
							deadList.add(database);
						}
					}

					if ((deadList.size() < size) || DatabaseClusterImpl.this.configuration
							.isEmptyClusterAllowed()) {
						for (D database : deadList) {
							if (DatabaseClusterImpl.this
									.deactivate(database, DatabaseClusterImpl.this.getStateManager())) {
								logger.log(Level.ERROR, Messages.DATABASE_DEACTIVATED.getMessage(), database,
										DatabaseClusterImpl.this);
							}
						}
					}
				}
			}catch(Exception e){
				logger.log(Level.WARN,e);
			}
		}

	}	
	
	class AutoActivationTask implements Runnable
	{
		private final Logger taskLogger;

		AutoActivationTask() {
			this(logger);
		}

		// 包内日志接缝，验证定时任务异常不会被 Future 静默保存。
		AutoActivationTask(Logger taskLogger) {
			this.taskLogger = taskLogger;
		}

		@Override
		public void run()
		{
			String targetDatabaseId = "<not-selected>";
			try
			{
        if(isActive()) {
          D localDb = DatabaseClusterImpl.this.getLocalDatabase();
          if (localDb != null && !localDb.isActive()) {
            for (NodeStateListener stateListener : DatabaseClusterImpl.this.nodeStateListeners) {
              stateListener.notActiveDatabase(localDb);
            }
          }
        }
				boolean h2 = false;
				D localDb = DatabaseClusterImpl.this.getLocalDatabase();
				if (localDb != null && localDb.getDbType().equals(H2)) {
					h2 = true;
				}
				if (!DatabaseClusterImpl.this.getClusterHealth().isHost()&&h2) {
					return;
				}

				Set<D> activeDatabases = DatabaseClusterImpl.this.getBalancer();

				if (!activeDatabases.isEmpty())
				{
					if(h2&&activeDatabases.stream().noneMatch(Database::isLocal)){
						return;
					}
					for (D database: DatabaseClusterImpl.this.configuration.getDatabaseMap().values())
					{
						if(!activeDatabases.contains(database)) {
							targetDatabaseId = database.getId();
							try {
								if (DatabaseClusterImpl.this.activate(database, DatabaseClusterImpl.this.configuration.getSynchronizationStrategyMap().get(DatabaseClusterImpl.this.configuration.getDefaultSynchronizationStrategy()))) {
									logger.log(Level.INFO, Messages.DATABASE_ACTIVATED.getMessage(), database, DatabaseClusterImpl.this);
								}
							} catch (SQLException e) {
								logger.log(Level.WARN, e);
							}
						}
					}
				}else {
					recoverDatabase(false);
				}
			}
			catch (InterruptedException e)
			{
				logger.log(Level.WARN,e);
			}
			catch (RuntimeException e)
			{
				// ScheduledFuture 不会自动打印任务异常；记录后原样抛出，保持本轮失败语义。
				taskLogger.log(Level.WARN, e,
						"Automatic database activation failed: cluster={0}, database={1}",
						DatabaseClusterImpl.this.id, targetDatabaseId);
				throw e;
			}
		}
	}
}
