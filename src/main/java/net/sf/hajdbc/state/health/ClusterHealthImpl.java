package net.sf.hajdbc.state.health;

import java.io.File;
import java.io.IOException;
import java.net.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;

import net.sf.hajdbc.Database;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.DatabaseClusterListener;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.distributed.jgroups.AddressMember;
import net.sf.hajdbc.exception.CommandNotFoundException;
import net.sf.hajdbc.exception.StartFailException;
import net.sf.hajdbc.logging.Level;
import net.sf.hajdbc.state.DatabaseEvent;
import net.sf.hajdbc.state.DatabasesEvent;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
import net.sf.hajdbc.state.distributed.NodeState;
import net.sf.hajdbc.state.distributed.SyncActiveDbsCommand;
import net.sf.hajdbc.util.FileReader;
import net.sf.hajdbc.util.HaJdbcPaths;
import net.sf.hajdbc.util.HaJdbcThreadFactory;
import net.sf.hajdbc.util.StopWatch;
import org.joda.time.DateTime;
import org.joda.time.DateTimeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ClusterHealthImpl implements Runnable, ClusterHealth, DatabaseClusterListener {

  private final static Logger logger = LoggerFactory.getLogger(ClusterHealthImpl.class);

  public static final int MAX_INACTIVATED = 30;
  /**
   * 默认最大观察者探测失败生效次数
   */
  public static final int MAX_UNOBSERVABLE = 6;

  public static final String HOST_ELECT = "HOST_ELECT";
  public static final long DEFAULT_MAX_ELECT_TIME = 3 * 60 * 1000L;
  public static final long DEFAULT_FORCE_ELECT_TIME = 60 * 1000L;
  public static final String MAX_ELECT_TIME = "MAX_ELECT_TIME";
  public static final String NODE_DOWN_LOCK = "node_down";
  public static final String FORCE_ELECT_TIME = "FORCE_ELECT_TIME";

  private DistributedStateManager stateManager;
  private final Arbiter arbiter;
  /**
   * 节点是否需要更新token，true：需要，false：不需要
   */
  private final AtomicBoolean nodeUpdated = new AtomicBoolean(false);
  private final AtomicBoolean updatingToken = new AtomicBoolean();
  //private volatile boolean unattended = true;
  private final ExecutorService executorService;

  private volatile NodeState state = NodeState.offline;
  private volatile long offsetTime = 0;
  //准备选主
  private volatile boolean readyElect = false;
  private volatile boolean coldElectionConflict;
  // 只串行本机升主落盘和上一轮备机清标记，不占用分布式状态管理器的监视器。
  private final Object soleHostLock = new Object();
  private volatile Member host = null;
  private FileWatchDog fileWatchDog;
  private final CachedNetworkInterfaceResolver networkInterfaceResolver;
  private String lastLocalIp;
  private volatile List<String> managerFsIps = Collections.emptyList();
  private final FileWatchDog managerFsIpFileWatchDog;

  private final FileReader<Integer> maxUnobservableReader = FileReader.of4int("max_unobservable");

  private final HeartBeatCommand beatCommand = new HeartBeatCommand();
  private final NodeHealthCommand healthCommand = new NodeHealthCommand();

  private final UpdateTokenCommand updateTokenCommand = new UpdateTokenCommand();
  private final AtomicInteger dbInActivated = new AtomicInteger();
  private final AtomicInteger unObservable = new AtomicInteger();

  private final ScheduledExecutorService scheduledService = Executors.newScheduledThreadPool(1, HaJdbcThreadFactory.c("cluster-health-Thread"));


  public ClusterHealthImpl(DistributedStateManager stateManager) {
    this(stateManager, new CachedNetworkInterfaceResolver());
  }

  ClusterHealthImpl(DistributedStateManager stateManager, CachedNetworkInterfaceResolver networkInterfaceResolver) {
    this.stateManager = stateManager;
    this.networkInterfaceResolver = networkInterfaceResolver;
    managerFsIpFileWatchDog = new FileWatchDog(HaJdbcPaths.managerFsIpFile().toFile(), file -> {
      Path path = file.toPath();
      List<String> loaded = Collections.emptyList();
      try {
        List<String> lines = Files.readAllLines(path);
        if (!lines.isEmpty()) {
          loaded = Collections.unmodifiableList(new ArrayList<String>(Arrays.asList(lines.get(0).split(","))));
        }
      } catch (Exception e) {
        logger.error("load manager fs ip error", e);
      } finally {
        managerFsIps = loaded;
        networkInterfaceResolver.invalidateAll();
      }
    });
    this.stateManager.getDatabaseCluster().addListener(this);
    executorService = Executors.newFixedThreadPool(3, HaJdbcThreadFactory.c("cluster-executor-Thread"));
    stateManager.setExtContext(ClusterHealth.class.getName(), this);
    fileWatchDog = new FileWatchDog(HaJdbcPaths.mountsFile().toFile(), MountPathHolder.H);
    arbiter = new Arbiter(stateManager.getDatabaseCluster().getId());
  }

  @Override
  public void start() {
    fileWatchDog.watch();
    String localIp = stateManager.getLocalIp();
    arbiter.setLocalIp(localIp);
    arbiter.setIps(this.stateManager.getDatabaseCluster().getNodes());
    try {
      runStartupTask();
    } catch (StartFailException e){
      throw new IllegalStateException(StartFailException.MESSAGE, e);
    }catch (Exception e) {
      logger.warn("", e);
    }
    scheduledService.scheduleWithFixedDelay(this, 500, 500, TimeUnit.MILLISECONDS);

  }

  /**
   * 执行启动期健康检查。独立成受保护方法，便于测试启动失败不会退出 JVM。
   */
  protected void runStartupTask() throws InterruptedException, StartFailException {
    doTask();
  }



  @Override
  public void stop() {
    scheduledService.shutdown();
    arbiter.getLocalTokenStore().retire();
    executorService.shutdown();
  }

  @Override
  public NodeHealth getNodeHealth() {
    NodeHealth health = new NodeHealth();
    health.setRecoveryEligible(recoveryEligible());
    DatabaseCluster cluster = stateManager.getDatabaseCluster();
    if (net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator.get(cluster) != null) {
      Database local = cluster.getLocalDatabase();
      if (local != null) health.setLocalDatabaseActive(local.isActive() && cluster.getBalancer().contains(local));
    }
    health.setState(state);
    TokenStore.Snapshot progress = arbiter.getLocalTokenStore().current();
    health.setLastOnlyHost(progress != null && progress.onlyHost);
    health.setLocal(progress == null ? -1L : progress.token);
    health.setArbiter(cluster.getNodeCount() == 2 ? arbiter.sharedToken() : arbiter.getArbiter().getToken());
    Set databases = stateManager.getActiveDatabases();
    health.getActiveDBs().retainAll(databases);
    health.getActiveDBs().addAll(databases);
    return health;
  }

  @Override
  public NodeHealth getNodeHealth(Member member) {
    NodeHealthCommand cmd = new NodeHealthCommand();
    return (NodeHealth) stateManager.execute(cmd, member);
  }


  /**
   * Receive host node heart beat.
   */
  @Override
  public void receiveHeartbeat(long sendTime) {
    logger.debug("receive host heart beat.");
    DateTime now = new DateTime();
    long offset = ((sendTime - now.getMillis()) / 1000) * 1000;
    if (offset != offsetTime) {
      offsetTime = offset;
      DateTimeUtils.setCurrentMillisOffset(offsetTime);
    }

  }


  @Override
  public long getOffsetTime() {
    return offsetTime;
  }

  @Override
  public long getHostTime() {
    DateTime now = new DateTime();
    return now.getMillis();
  }

  @Override
  public boolean canWrite() {
    return state.isCanUpdate();
  }

  @Override
  public NodeState getState() {
    return state;
  }

  @Override
  public boolean isHost() {
    return NodeState.host.equals(state);
  }

  @Override
  public void setState(NodeState state) {
    if (state == null) {
      state = NodeState.offline;
    }
    if (!state.equals(this.state)) {
      NodeState old = this.state;
      net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator<?, ?> recovery = null;
      if (old == NodeState.host || state == NodeState.host) {
        recovery = net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator.get(stateManager.getDatabaseCluster());
        if (recovery != null) {
          if (state == NodeState.host && !stateManager.getLocal().equals(host)) return;
          if (old == NodeState.host && state == NodeState.ready && !recovery.isLocalEligible()) recovery.suspendHost();
          else recovery.hostChanged(old == NodeState.backup && state == NodeState.host);
        }
      }
      synchronized (stateManager) {
        // 角色切换期间可能已有新的选主通知，不能用迟到的结果发布本机升主。
        if (state == NodeState.host && recovery != null
            && (!stateManager.getLocal().equals(host) || !recovery.isLocalEligible())) return;
        this.state = state;
      }
      changeState(old, state);
    }
  }

  void changeState(NodeState oldState, NodeState newState) {
    logger.info("node state from " + oldState + " to " + newState);
    stateManager.getDatabaseCluster().changeState(oldState, newState);
  }

  @Override
  public void incrementToken() {
    nodeUpdated.compareAndSet(false, true);
  }

  @Override
  public void updateToken(long token) {
    if (canWrite()) {
      if (getMinNodeCount() == 2) arbiter.getLocalTokenStore().update(token);
      else arbiter.update(token);
    }
  }

  /**
   * Send heartbeat.
   */
  private void sendHeartbeat() {
    stateManager.executeAll(beatCommand.preSend(), stateManager.getLocal());
    logger.debug("host send heart beat end.");
  }


  private boolean isLostHost() {
    boolean lost = (host == null);
    if (host != null) {
      NodeHealth health = this.getNodeHealth(host);
      if (health != null && health.getState() != null && !NodeState.host.equals(health.getState())) {
        lost = true;
      }

    }
    return lost;
  }

  /**
   * Returns can it elect.
   *
   * @return Can it elect.
   */
  private boolean canElect() {
    if (!recoveryEligible()) return false;
    if (isUp()) {
      if (arbiter.isObservable(false)) {
        DatabaseCluster cluster = stateManager.getDatabaseCluster();
        Database database = cluster.getLocalDatabase();
        if (cluster.isAlive(database, Level.WARN)) {
          return true;
        } else {
          logger.info("database not active.");
        }
      }
    } else {
      logger.info("nic is down.");
    }
    return false;
  }

  /**
   * start elect host node.
   */
  private synchronized void elect() throws InterruptedException, StartFailException {
    if (scheduledService.isShutdown() || !recoveryEligible()) return;
    //准备开始选主
    this.readyElect = true;
    Lock lock = stateManager.getDatabaseCluster().getLockManager().onlyLock(HOST_ELECT);
    lock.lockInterruptibly();
    try {
      //如果有别的节点完成选主了的话直接跳过，否者继续选主
      if (readyElect && !scheduledService.isShutdown()) {
        logger.info("host elect begin. force mode is {}",isForceMode());
        StopWatch stopWatch = StopWatch.createStarted();
        long waitTime = 1;
        long beginElectTime = System.nanoTime();
        Entry<Member, NodeHealth> host = doElect(beginElectTime);
        while (host == null && !scheduledService.isShutdown()) {
          host = doElect(beginElectTime);
          if (host == null && !scheduledService.isShutdown()) {
            long costTime = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beginElectTime);
            if(costTime>getMaxElectTime()&&!isForceMode()){
              break;
            }
            logger.info("cost time {}s, can not elect host node. try elect again after {}s", costTime/1000, waitTime);
            Thread.sleep(waitTime * 1000);
            if (waitTime < 16) {
              //10s内等待时间不延长
              if (costTime > 10000) {
                waitTime = waitTime * 2;
              }
            }
          } else {
            break;
          }
        }
        // shutdown 不会中断正在退避的健康轮。停止后只释放选举锁，不再发布结果。
        if (scheduledService.isShutdown()) return;
        if (host != null) {
          logger.info("host elect:{}. cost time:{}", host.getKey(), stopWatch.toString());

          HostCommand hostCommand = new HostCommand();
          hostCommand.setHost(host.getKey());
          hostCommand.setToken(host.getValue().getLocal());
          this.host(host.getKey(), host.getValue().getLocal());
          if (!host.getKey().equals(this.host)) return;
          stateManager.executeAll(hostCommand, stateManager.getLocal());
        }else{
          logger.warn("can not elect host node. try start from another node.");
          throw new StartFailException();
        }
        logger.info("host elect end. cost time:{}", stopWatch.toString());
      }
    } catch (StartFailException e) {
      throw e;
    } catch (Exception e) {
      logger.warn("", e);
    } finally {
      lock.unlock();
    }

  }

  // 选举锁的等待者也可能先超时、重建集群，再单独发起选举。
  void recordColdConflict() {
    if (host != null || state == NodeState.host || state == NodeState.backup) return;
    coldElectionConflict = true;
    arbiter.getLocalTokenStore().setConflict(true);
  }

  private Entry<Member, NodeHealth> doElect(long beginElectTime) {
    Map<Member, NodeHealth> all = stateManager.executeAll(healthCommand);
    // 通道关闭时可能返回 null，启动超时前发出的请求也可能在停止后才返回。
    if (all == null || scheduledService.isShutdown()) return null;

    //delete invalid data.
    removeInvalidReceive(all);
    //毫秒
    long costTime = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - beginElectTime);
    Entry<Member, NodeHealth> host = null;
    if (all.size() >= stateManager.getMembers().size()) {
      //find host
      host = findNodeByState(all, NodeState.host);
      if (host != null) {
        logger.info("elect host by host state. host={}", host);
      } else {
        //not find host node. find backup node
        host = findNodeByState(all, NodeState.backup);
        if (host != null) {
          if (!liveNodesMatch(all.size())) return null;
          logger.info("elect host by backup state. host={}", host);
        } else {
          // 等待期内先记住已经看到的双机冲突，防止视图缩小后只剩低进度单主。
          Entry<Member, NodeHealth> preferred = null;
          if (getMinNodeCount() == 2) {
            boolean force = isForceMode() && costTime > getMaxElectTime() + getForceElectTime();
            boolean unresolved = !force && (coldElectionConflict || arbiter.getLocalTokenStore().hasConflict());
            if (all.size() < 2 && unresolved) return null;
            // 双方都在时，不让单侧读到的旧仲裁值盖过另一端已知的更高进度。
            for (NodeHealth health : all.values()) {
              if (health.isRecoveryEligible() && health.getLocal() < 0) return null;
              // 共享进度已经否定旧单主。即使下一轮挂载暂失，也不能再用旧标记抢主。
              if (!force && all.size() == 1 && health.getLocalDatabaseActive() != null
                  && health.isRecoveryEligible() && health.getArbiter() > health.getLocal()) {
                recordColdConflict();
                logger.warn("H2 cold election deferred: shared token exceeds local progress");
                return null;
              }
            }
            if (all.size() == 2) {
              Iterator<NodeHealth> candidates = all.values().iterator();
              NodeHealth first = candidates.next(), second = candidates.next();
              if (unresolved && first.getLocalDatabaseActive() != null && second.getLocalDatabaseActive() != null
                  && (!first.isRecoveryEligible() || !second.isRecoveryEligible())) return null;
              // 旧成员没有本库活动字段，混跑仍按原有仲裁、上次单主、token 顺序。
              if (first.getLocalDatabaseActive() != null && second.getLocalDatabaseActive() != null
                  && first.isRecoveryEligible() && second.isRecoveryEligible()) {
                Entry<Member, NodeHealth> sole = findNodeByLastOnlyHost(all);
                Entry<Member, NodeHealth> highest = findNodeByToken(all);
                boolean conflict = (first.isLastOnlyHost() && second.isLastOnlyHost())
                    || (sole != null && sole.getValue().getLocal() < highest.getValue().getLocal());
                if (conflict && !force) {
                  recordColdConflict();
                  stateManager.executeAll(new NodeHealthCommand(true), stateManager.getLocal());
                  logger.warn("H2 cold election deferred: conflicting token or sole host evidence");
                  return null;
                }
                // 进度相同、仅一方曾单独服务时，不依赖回包顺序。
                preferred = first.getLocal() != second.getLocal() ? highest : sole;
              }
            }
          }
          if (costTime < 8000 || !liveNodesMatch(all.size())) return null;
          if (preferred != null) return preferred;
          //not find backup node. find by valid local node
          host = findNodeByValidLocal(all);
          if (host != null) {
            logger.info("elect host by valid local. host={}", host);
          } else {
            //not find valid local node. find last only host node
            host = findNodeByLastOnlyHost(all);
            if (host != null) {
              logger.info("elect host by only host. host={}", host);
            } else {
              //not find last only host node. find empty node
              host = findNodeByEmpty(all);
              if (host != null) {
                logger.info("elect host by empty node. host={}", host);
              } else {
                //满足最小节点数
                if (all.size() >= getMinNodeCount()) {
                  host = findNodeByToken(all);
                }
                if (host != null) {
                  logger.info("elect any node by ge min node count. host={}", host);
                } else {

                  //选举超时
                  if ((costTime > (getMaxElectTime()+getForceElectTime())) && isForceMode()) {
                    host = findNodeByToken(all);
                  }
                  if (host != null) {
                    logger.info("elect any node by ge max elect time. host={}", host);
                  }
                }
              }
            }
          }
        }
      }

      if (host != null) {
        logger.info("find host node " + host.getKey() + ".");
      }
    } else {
      logger.info("some nodes are not responding.");
    }
    return host;

  }

  /** TCP 探测只决定本轮能否选主，不否定已经收到的冲突证据。 */
  private boolean liveNodesMatch(int replies) {
    int live = getLiveNodeCount();
    if (live == 0 || live == replies) return true;
    logger.info("some nodes are not responding. live node count [{}], all size [{}]", live, replies);
    return false;
  }

  private int getLiveNodeCount() {
    int liveNodeCount = 0;
    //ip 和端口对应关系
    Map<String, String> nodeMap = getNodePort();
    for (Entry<String, String> entry : nodeMap.entrySet()) {
      try (Socket socket = new Socket()) {
        //默认超时时间为1s
        socket.connect(new InetSocketAddress(entry.getKey(), Integer.parseInt(entry.getValue())), 1000);
        logger.info("connect node [{}] success", entry.getKey());
        liveNodeCount++;
      } catch (IOException ignored) {
        logger.info("connect node [{}] failed", entry.getKey());
      }
    }
    return liveNodeCount;
  }

  private Map<String, String> getNodePort() {
    Map<String, String> nodeMap = new HashMap<>();
    String[] lines = System.getProperty("jgroups.tcpping.initial_hosts").split(",");
    for (String line : lines) {
      String ip = line.substring(0, line.indexOf("["));
      String port = line.substring(line.indexOf("[") + 1, line.indexOf("]"));
      if (!ip.isEmpty() && !port.isEmpty()) {
        nodeMap.put(ip, port);
      }
    }
    return nodeMap;
  }


  public long getMaxElectTime() {
    long maxElectTime = DEFAULT_MAX_ELECT_TIME;
    try {
      maxElectTime = Long.parseLong(System.getProperty(MAX_ELECT_TIME, String.valueOf(DEFAULT_MAX_ELECT_TIME)));
    } catch (NumberFormatException e) {
      logger.warn("MAX_ELECT_TIME format is error.", e);
    }
    return maxElectTime;
  }

  public long getForceElectTime() {
    long maxElectTime = DEFAULT_FORCE_ELECT_TIME;
    try {
      maxElectTime = Long.parseLong(System.getProperty(FORCE_ELECT_TIME, String.valueOf(DEFAULT_FORCE_ELECT_TIME)));
    } catch (NumberFormatException e) {
      logger.warn("FORCE_ELECT_TIME format is error.", e);
    }
    return maxElectTime;
  }

  /**
   * 是否启用强制模式
   * @return 是否启用强制模式
   */
  public boolean isForceMode() {
    return System.getProperty("ha_force_mode","false").equals("true");
  }

  private int getMinNodeCount() {
    return stateManager.getDatabaseCluster().getNodeCount();
  }

  @Override
  public void host(Member host, long token) {
    net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator<?, ?> recovery =
        net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator.get(stateManager.getDatabaseCluster());
    boolean local = host != null && stateManager.getLocal().equals(host);
    Database<?> database = recovery != null && host != null && !local
        ? stateManager.getDatabaseCluster().getDatabaseByIp(getIp(host)) : null;
    boolean sameHost;
    boolean firstHost;
    boolean eligible;
    // 与 removeH2Replica 同锁。先发布的隔离否决升主，先发布的新主使旧主的摘库请求失效。
    // 激活及角色回调留在锁外。
    synchronized (stateManager) {
      eligible = recovery == null || host == null || (local ? recovery.isLocalEligible()
          : database != null && recovery.isEligible(database.getId()));
      sameHost = recovery != null && host != null && host.equals(this.host)
          && (state == NodeState.backup || state == NodeState.ready);
      firstHost = this.host == null && database != null && (state == NodeState.backup || state == NodeState.ready);
      this.host = eligible ? host : null;
    }
    if (!eligible) { this.readyElect = false; setState(NodeState.ready); return; }
    if (host != null) {
      if (local && !isHost() && getMinNodeCount() == 2 && !confirmPromotion(host)) {
        synchronized (stateManager) {
          if (!isHost() && host.equals(this.host)) this.host = null;
        }
        readyElect = false;
        return;
      }
      if (getMinNodeCount() == 2 && (coldElectionConflict || arbiter.getLocalTokenStore().hasConflict())) {
        arbiter.getLocalTokenStore().setConflict(false);
        coldElectionConflict = false;
      }
      if (local) {
        if (!state.equals(NodeState.host)) {
          setState(NodeState.host);
          if (isHost() && host.equals(this.host)) activeHostDb();
        }
      } else {
        DatabaseCluster databaseCluster = stateManager.getDatabaseCluster();
        //补充将主节点直接加入活动数据库
        Database<?> hostDb = databaseCluster.getDatabaseByIp(getIp(host));
        if(hostDb!=null){
          // StateManager 返回防御副本；必须经过实际激活入口，继续核对 H2 隔离资格。
          databaseCluster.activate(hostDb, stateManager.getLocalStateManager());
        }
        if (sameHost) { readyElect = false; return; }
        if(databaseCluster.getBalancer().size()>1){
          Database localDatabase = databaseCluster.getLocalDatabase();
          if (localDatabase.isActive()) {
            // 启动恢复可能先于首次主机通知完成。仅保留本视图内从该主机恢复的活动备库。
            if (firstHost && host.equals(this.host) && databaseCluster.getBalancer().contains(hostDb)
                && databaseCluster.getBalancer().contains(localDatabase) && recovery.restoredFrom(host, database.getId())) {
              readyElect = false;
              return;
            }
            databaseCluster.deactivate(localDatabase, stateManager);
          }
        }

        setState(NodeState.ready);
      }
    } else {
      //setState(NodeState.offline);
    }
    //选主结束
    readyElect = false;
  }

  private void activeHostDb() {
    DatabaseCluster databaseCluster = stateManager.getDatabaseCluster();
    Database database = databaseCluster.getLocalDatabase();
    if (!database.isActive()&&!database.isSyncing()) {
      databaseCluster.activate(database, stateManager);
    }
  }

  /** 对端退群可能早于摘库。即使活动列表仍有两库，也不能先通知业务接管。 */
  private boolean isSoleHost() {
    return stateManager.getActiveDatabases().size() < 2
        || (getMinNodeCount() == 2 && stateManager.getMembers().size() < 2);
  }

  // 活动库记录可能滞后，升主和后续刷新都以锁内的实际路由补充判断。
  private boolean missingPeerRoute() {
    return getMinNodeCount() == 2 && stateManager.getDatabaseCluster().getBalancer().size() < 2;
  }

  private boolean confirmPromotion(Member candidate) {
    boolean sole = state == NodeState.backup || isSoleHost();
    synchronized (soleHostLock) {
      if (scheduledService.isShutdown() || !candidate.equals(host)) return false;
      if ((!sole && !missingPeerRoute()) || arbiter.getLocalTokenStore().confirmOnlyHost()) return true;
      logger.warn("Deferring host promotion: cannot persist local sole-host marker for {}", candidate);
      return false;
    }
  }

  /** 原主摘除备库时没有角色切换。先留重启证据，再发布单库路由。 */
  public boolean removeStandby(java.util.function.BooleanSupplier remove) {
    synchronized (soleHostLock) {
      if (isHost() && !arbiter.getLocalTokenStore().confirmOnlyHost()) {
        logger.warn("Cannot persist local sole-host marker before standby removal; health check will retry");
      }
      return remove.getAsBoolean();
    }
  }

  private void refreshSoleHost() {
    boolean sole = isSoleHost();
    synchronized (soleHostLock) {
      if (!isHost() || scheduledService.isShutdown()) return;
      arbiter.getLocalTokenStore().setOnlyHost(sole || missingPeerRoute());
    }
  }

  private String getIp(Member local) {
    return org.jgroups.util.UUID.get(((AddressMember)local).getAddress());
  }

  @Override
  public Member getHost() {
    return host;
  }

  private Entry<Member, NodeHealth> findNodeByToken(Map<Member, NodeHealth> all) {
    Entry<Member, NodeHealth> find = null;
    Iterator<Entry<Member, NodeHealth>> iterator = all.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry<Member, NodeHealth> next = iterator.next();
      NodeHealth health = next.getValue();
      if (health != null && health.isRecoveryEligible()) {
        if (find == null || health.getLocal() > find.getValue().getLocal()) {
          find = next;
        }
      }
    }
    return find;
  }

  private Entry<Member, NodeHealth> findNodeByEmpty(Map<Member, NodeHealth> all) {
    Entry<Member, NodeHealth> find = null;
    Iterator<Entry<Member, NodeHealth>> iterator = all.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry<Member, NodeHealth> next = iterator.next();
      NodeHealth health = next.getValue();
      if (health != null && health.isRecoveryEligible() && health.isEmpty()) {
        find = next;
        break;
      }
    }
    return find;
  }


  private Entry<Member, NodeHealth> findNodeByLastOnlyHost(Map<Member, NodeHealth> all) {
    Entry<Member, NodeHealth> find = null;
    Iterator<Entry<Member, NodeHealth>> iterator = all.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry<Member, NodeHealth> next = iterator.next();
      NodeHealth health = next.getValue();
      if (health != null && health.isRecoveryEligible() && health.isLastOnlyHost()) {
        if (find == null || health.getLocal() > find.getValue().getLocal()) {
          find = next;
        }
      }
    }
    return find;
  }

  private Entry<Member, NodeHealth> findNodeByValidLocal(Map<Member, NodeHealth> all) {
    Entry<Member, NodeHealth> find = null;
    Iterator<Entry<Member, NodeHealth>> iterator = all.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry<Member, NodeHealth> next = iterator.next();
      NodeHealth health = next.getValue();
      if (health != null && health.isRecoveryEligible() && health.isValidLocal()) {
        if (find == null || health.getLocal() > find.getValue().getLocal()) {
          find = next;
        }
      }
    }
    return find;
  }

  private Entry<Member, NodeHealth> findNodeByState(Map<Member, NodeHealth> all, NodeState state) {
    Entry<Member, NodeHealth> find = null;
    Iterator<Entry<Member, NodeHealth>> iterator = all.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry<Member, NodeHealth> next = iterator.next();
      NodeHealth health = next.getValue();
      if (health != null && health.isRecoveryEligible() && health.getState().equals(state)) {
        find = next;
        break;
      }
    }
    return find;
  }


  /**
   * 30以上次才认为数据库不是活的
   *
   * @param database
   * @return
   */
  private boolean isActiveLocalDb(Database database) {
    boolean active = true;
    if (!database.getDbType().equalsIgnoreCase("h2")) {
      if (database != null && !database.isActive()) {
        dbInActivated.incrementAndGet();
      } else {
        dbInActivated.set(0);
      }
      if (dbInActivated.get() > MAX_INACTIVATED) {
        active = false;
        dbInActivated.set(0);
      }
    }
    return active;
  }


  private int getMaxUnobservable() {
    int maxUnobservable = maxUnobservableReader.getData(MAX_UNOBSERVABLE);
    if (maxUnobservable < 1) {
      maxUnobservable = 1;
    }
    if (maxUnobservable > 100) {
      maxUnobservable = 100;
    }
    return maxUnobservable;
  }

  private boolean isObservable() {
    boolean observable = true;
    if (!arbiter.isObservable(true)) {
      unObservable.incrementAndGet();
    } else {
      if (arbiter.isObservable(false)) {
        unObservable.set(0);
      }
    }
    if (unObservable.get() > getMaxUnobservable()) {
      observable = false;
      dbInActivated.set(0);
    }
    return observable;
  }

  /**
   * Does it need to be down.
   *
   * @return Does it need to be down?
   */
  private boolean isNeedDown() {
    boolean up = isUp();
    boolean observable = isObservable();
    Database database = stateManager.getDatabaseCluster().getLocalDatabase();
    boolean active = isActiveLocalDb(database);
    String db = database != null ? database.getId() : "";
    if (!up || !active) {
      logger.warn("node need down. up={}, observable={}, db active={} db={}", up, observable, active, db);
      return true;
    } else if (!observable) {
      Lock lock = stateManager.getDatabaseCluster().getLockManager().onlyLock(NODE_DOWN_LOCK);
      try {
        lock.lockInterruptibly();
        try {
          Map<Member, NodeHealth> all = stateManager.executeAll(healthCommand, this.stateManager.getLocal());
          removeInvalidReceive(all);
          if (all.size() > 0) {
            for (Member member : all.keySet()) {
              NodeState nodeState = all.get(member).getState();
              if (nodeState.isCanUpdate()) {
                logger.warn("node need down. observable={} find node {} state:{}", observable, member, nodeState);
                return true;
              }
            }
          }
        } finally {
          lock.unlock();
        }
        logger.warn("observable={}, online node is not find. node can not down.", observable);
      } catch (Exception e) {
        //ignore e
      }
    }
    return false;
  }

  private void downNode() {
    setState(NodeState.offline);
  }


  @Override
  public void run() {
    this.fileWatchDog.watch();
    try {
      doTask();
    } catch (Exception e) {
      logger.warn("", e);
    }
  }

  private void doTask() throws InterruptedException, StartFailException {
    Object recovery = stateManager.getExtContext(net.sf.hajdbc.dialect.h2.H2RecoveryRuntime.class.getName());
    if (recovery instanceof net.sf.hajdbc.dialect.h2.H2RecoveryRuntime)
      ((net.sf.hajdbc.dialect.h2.H2RecoveryRuntime<?, ?>) recovery).onHealthRound();
    if (!recoveryEligible()) {
      // 备库同步暂时撤销本机资格，不代表已确认的远端主机丢失。
      // 否则 COMMIT 后误重选会再次撤销本地激活；远端离开仍由 removed 清除。
      synchronized (stateManager) {
        if (host != null && host.equals(stateManager.getLocal())) host = null;
      }
      if (!NodeState.ready.equals(state)) setState(NodeState.ready);
      return;
    }
    if (NodeState.host.equals(state)) {
      watchHostNode();
    } else {
      watchNotHostNode();
    }
  }

  private boolean recoveryEligible() {
    net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator<?, ?> recovery =
        net.sf.hajdbc.dialect.h2.H2RecoveryCoordinator.get(stateManager.getDatabaseCluster());
    return recovery == null || recovery.isLocalEligible();
  }


  private void watchHostNode() throws InterruptedException, StartFailException {

    if (findOtherHost()) {
      if (canElect()) {
        elect();
      }
    } else {
      if (isNeedDown()) {
        downNode();
      } else {
        activeHostDb();
        refreshSoleHost();
        DatabasesEvent event2 = new DatabasesEvent(stateManager.getActiveDatabases());
        sendHeartbeat();
        if (!executorService.isShutdown() && updatingToken.compareAndSet(false, true)) {
          try {
            executorService.submit(new Runnable() {
              @Override
              public void run() {
                try { updateNewToken(); }
                finally { updatingToken.set(false); }
              }
            });
          } catch (RejectedExecutionException e) {
            updatingToken.set(false);
            logger.debug("cluster health executor has been stopped.", e);
          }
        }
      }
    }
  }

  private void watchNotHostNode() throws InterruptedException, StartFailException {

    DatabaseCluster databaseCluster = stateManager.getDatabaseCluster();
    if (NodeState.backup.equals(state) || NodeState.ready.equals(state)) {
      // 恢复发现可能先把两端都置为 ready。尚未选出主机时不能改写上次单主证据。
      Member local = stateManager.getLocal();
      synchronized (soleHostLock) {
        if (scheduledService.isShutdown()) return;
        if (!isHost() && (local == null || !local.equals(host))
            && (state == NodeState.backup || host != null || getMinNodeCount() != 2))
          arbiter.getLocalTokenStore().setOnlyHost(false);
      }
      if (NodeState.backup.equals(state)) {
        if (isNeedDown()) {
          downNode();
        }
      } else {
        if (isActiveNode(databaseCluster)) {
          setState(NodeState.backup);
        }
      }
      if (this.isLostHost()) {
        if (canElect()) {
          elect();
        } else if (NodeState.backup.equals(state)) {
          //自己backup, 主丢失可以正常通信就再次选主
          NodeHealth health = this.getNodeHealth(host);
          if (health != null && !NodeState.host.equals(health.getState())) {
            elect();
          }
        }
      }
    } else {
      if (canElect()) {
        elect();
      }
      if (NodeState.offline.equals(state)) {
        Database database = databaseCluster.getLocalDatabase();
        if (database.isActive()) {
          databaseCluster.deactivate(database, stateManager);
        }
        //移除其它的数据库
        if (databaseCluster.getBalancer().size() > 0) {
          databaseCluster.getBalancer().clear();
        }
      }
    }
  }

  private boolean isActiveNode(DatabaseCluster databaseCluster) {
    boolean active = false;
    try {
      ServiceLoader<NodeActiveChecker> load = ServiceLoader.load(NodeActiveChecker.class);
      Iterator<NodeActiveChecker> iterator = load.iterator();
      while (iterator.hasNext()) {
        active = iterator.next().isActive(databaseCluster);
        if (!active) {
          break;
        }
      }
    } catch (Exception e) {
      e.printStackTrace();
      active = false;
    }
    return active;
  }

  private boolean isTrace() {
    return Files.exists(HaJdbcPaths.traceFile("health"));
  }

  private void updateNewToken() {
    if (!isHost()) return;
    boolean pair = getMinNodeCount() == 2;
    if (nodeUpdated.compareAndSet(true, false)) {
      TokenStore.Snapshot local = arbiter.getLocalTokenStore().current();
      if (local == null || local.token == Long.MAX_VALUE || !isHost()) {
        nodeUpdated.set(true);
        return;
      }
      long newToken = local.token + 1;
      if (isTrace()) {
        logger.info("update newToken=" + newToken);
      }
      updateTokenCommand.setToken(newToken);
      if (pair) {
        // 本地落盘失败时不向对端发布更高进度，保留下一轮重试。
        if (!arbiter.updateShared(newToken)) {
          nodeUpdated.set(true);
          return;
        }
        if (isHost()) stateManager.executeAll(updateTokenCommand, stateManager.getLocal());
      } else {
        stateManager.executeAll(updateTokenCommand);
      }
    }
    if (pair) arbiter.retryShared(this::isHost);
  }

  /**
   * find other host or not
   *
   * @return find other host or not
   */
  private boolean findOtherHost() {
    NodeHealthCommand cmd = new NodeHealthCommand();
    Map all = stateManager.executeAll(cmd, stateManager.getLocal());
    if (all.size() > 0) {
      Iterator iterator = all.values().iterator();
      while (iterator.hasNext()) {
        NodeHealth next = (NodeHealth) iterator.next();
        if (next != null && next.getState().equals(NodeState.host)) {
          return true;
        }
      }
    }
    return false;
  }

  private void removeInvalidReceive(Map<Member, NodeHealth> all) {
    //delete invalid data.
    removeInvalidReceiveByState(all, null);
  }

  private void removeInvalidReceiveByState(Map<Member, NodeHealth> all, NodeState state) {
    //delete invalid data.
    Iterator<Entry<Member, NodeHealth>> iterator = all.entrySet().iterator();
    while (iterator.hasNext()) {
      Entry<Member, NodeHealth> next = iterator.next();
      if (next.getValue() == null || (state != null && !state.equals(next.getValue().getState()))) {
        iterator.remove();
      }
    }
  }


  private boolean isUp() {
    String localIp = stateManager.getLocalIp();
    if (!Objects.equals(this.lastLocalIp, localIp)) {
      this.networkInterfaceResolver.invalidateAll();
      this.lastLocalIp = localIp;
    }
    return isUp(localIp, 1, new IdentityHashMap<NetworkInterface, Boolean>());
  }

  private NetworkInterface getNic(String ip) {
    try {
      return this.networkInterfaceResolver.resolve(ip);
    } catch (Exception ex) {
      logger.warn("resolve nic for ip {} fail.", ip, ex);
      return null;
    }
  }

  /**
   * @param ip             对应的IP
   * @param failedTryCount 失败后的尝试次数
   * @return
   */
  private boolean isUp(String ip, int failedTryCount, Map<NetworkInterface, Boolean> checkedInterfaces) {
    NetworkInterface nic = getNic(ip);
    if (nic != null) {
      try {
        Boolean checked = checkedInterfaces.get(nic);
        boolean up;
        if ((checked != null) || checkedInterfaces.containsKey(nic)) {
          up = checked;
        } else {
          up = nic.isUp();
          checkedInterfaces.put(nic, up);
        }
        if (!up) {
          this.networkInterfaceResolver.recordCheckFailure(ip);
        }
        return up && isManagerNicUp(checkedInterfaces);
      } catch (SocketException e) {
        this.networkInterfaceResolver.recordCheckFailure(ip);
        logger.warn("is up fail.", e);
        return true;
      }
    } else {
      logger.info("not find nic for ip {}", ip);
      if (failedTryCount > 1) {
        try {
          Thread.sleep(1000);
          return isUp(ip, failedTryCount - 1, checkedInterfaces);
        } catch (InterruptedException e) {
          //e.printStackTrace();
          return false;
        }
      } else {
        return false;
      }
    }
  }

  /**
   * 判断manager节点里文件系统里的网卡是否有启动的
   * @return
   */
  private boolean isManagerNicUp(Map<NetworkInterface, Boolean> checkedInterfaces) {
    managerFsIpFileWatchDog.watch();
    List<String> targets = this.managerFsIps;
    if (targets.isEmpty()) {
      return true;
    }
    for (String ip : targets) {
      NetworkInterface nic = getNic(ip);
      if (nic != null) {
        try {
          Boolean checked = checkedInterfaces.get(nic);
          boolean nicUp;
          if ((checked != null) || checkedInterfaces.containsKey(nic)) {
            nicUp = checked;
          } else {
            nicUp = nic.isUp();
            checkedInterfaces.put(nic, nicUp);
          }
          if (nicUp) {
            return true;
          }
          this.networkInterfaceResolver.recordCheckFailure(ip);
        } catch (SocketException e) {
          this.networkInterfaceResolver.recordCheckFailure(ip);
          logger.warn("check nic[{}] is up fail.", nic.getName(), e);
          return true;
        }
      }
    }
    return false;
  }

  @Override
  public void activated(DatabaseEvent event) {
  }

  @Override
  public void deactivated(DatabaseEvent event) {

  }

  @Override
  public void added(Member member) {
    logger.info("added node:{}", member);
  }

  @Override
  public void removed(Member member) {
    logger.info("removed node:{}", member);
    if (member != null && member.equals(host)) {
      this.host(null, 0);
      logger.info("lost Host:{}", member);

    }
  }

  public static void main(String[] args) {
    List<String> lines = new ArrayList<>();
    lines.add("1.1.1.1[7800]");
    lines.add("1.1.1.2[7800]");
    for (String line : lines) {
      System.out.println(line.substring(0, line.indexOf("[")));
      System.out.println(line.substring(line.indexOf("[") + 1, line.indexOf("]")));
    }
  }
}
