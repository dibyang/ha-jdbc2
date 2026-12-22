package net.sf.hajdbc.dialect.h2;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import net.sf.hajdbc.Database;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.distributed.MembershipSnapshot;
import net.sf.hajdbc.lock.distributed.DistributedLockManager;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
import net.sf.hajdbc.state.health.NodeHealth;
import net.sf.hajdbc.state.health.NodeHealthCommand;
import net.sf.hajdbc.state.sync.H2RecoveryCommand;
import net.sf.hajdbc.state.sync.H2RecoveryCommand.Operation;
import net.sf.hajdbc.state.sync.H2RecoveryCommand.Reply;
import net.sf.hajdbc.state.sync.H2RecoveryCommand.Status;

/** H2 同步发起端。恢复请求只发一次，未知结果只查询/重放持久决定，不重放 SQL。 */
public final class H2RecoveryCoordinator<Z, D extends Database<Z>> {
  private static final ThreadLocal<Session> CURRENT = new ThreadLocal<>();
  private final H2RecoveryStore store;
  private final H2RecoveryParticipant<Z, D> participant;
  private final DistributedStateManager<Z, D> state;
  private final DistributedLockManager locks;
  private final DatabaseCluster<Z, D> cluster;
  private final ReentrantLock operationLock = new ReentrantLock();
  // 仅在持锁读取对端健康状态时允许并发采集，进入恢复决策前结束。
  private volatile boolean observingPeer;
  private volatile boolean discovered;
  private volatile boolean stopped;
  private final Map<String, Long> settled = new HashMap<>();
  private volatile String legacyView;
  private volatile String observedView = "";
  private final H2RouteCheck route = new H2RouteCheck();
  private final java.util.concurrent.atomic.AtomicLong hostGeneration = new java.util.concurrent.atomic.AtomicLong();

  private volatile byte[] promotionBaseline;
  // 成员退群会撤销旧视图许可，但同一任主在本地写锁内采集的指纹仍可用于重新核对。
  private volatile long baselineGeneration;
  private CatchUp catchUp;

  /** 只信本进程进入单库写入前的本库快照。重启、换主、重新双写均作废。 */
  public void hostChanged(boolean promoted) {
    long generation;
    synchronized (hostGeneration) {
      hostGeneration.incrementAndGet();
      generation = ++baselineGeneration;
      if (!promoted) promotionBaseline = null;
    }
    // 3.6.x 旧主可能先交出角色、稍后才离开视图。此刻仅采本地基线，不向旧端发送恢复命令。
    if (promoted && promotionBaseline == null && store.databases().size() == 2
        && !locks.tryLocalSnapshot(() -> publishBaseline(generation, null, candidateBaseline())))
      H2RouteCheck.warn(store.getLocalDatabase(), new java.util.concurrent.TimeoutException());
  }

  /** 普通备机停机时主机角色不变，在摘除原双写路由前保存同样的证据。 */
  public boolean removeReplica(String id) {
    return removeReplica(id, null);
  }

  public boolean removeReplica(String id, java.util.Set<?> expected) {
    D db = cluster.getDatabase(id);
    java.util.function.BooleanSupplier remove = () -> expected == null ? cluster.getBalancer().remove(db)
        : cluster.getBalancer().removeIfUnchanged(db, expected);
    if (store.databases().size() != 2 || baselineBlocked() || state.getHealth() == null
        || !state.getHealth().isHost() || usesLegacySync()) {
      boolean changed = remove.getAsBoolean();
      if (changed) H2RouteCheck.baseline(id, "skipped (role, isolation or recovery)");
      return changed;
    }
    long generation = baselineGeneration;
    java.util.concurrent.atomic.AtomicBoolean removed = new java.util.concurrent.atomic.AtomicBoolean();
    if (locks.tryLocalSnapshot(() -> {
      // 指纹必须在摘库之前采集，但仅成功的摘库可以把它变为追平依据。
      // 等待本地写锁期间，健康观察可能已转入真正的恢复操作。
      // 升主到实际摘库之间可能仍有双写。仅替换本次锁内看到的旧指纹。
      byte[] previous = promotionBaseline;
      byte[] candidate = !baselineBlocked() && cluster.getBalancer().contains(db) ? candidateBaseline() : null;
      removed.set(remove.getAsBoolean());
      if (removed.get()) {
        publishBaseline(generation, previous, candidate);
        H2RouteCheck.baseline(id, promotionBaseline == null ? "unavailable" : "available");
      }
    })) return removed.get();
    // 调用方可能仍持读锁。不能无限等待锁升级，也不能从未收口的事务采信基线。
    boolean changed = remove.getAsBoolean();
    if (changed) H2RouteCheck.baseline(id, "skipped (snapshot lock unavailable)");
    return changed;
  }

  private boolean baselineBlocked() {
    return stopped || route.isolated() || (operationLock.isLocked() && !observingPeer);
  }

  private byte[] candidateBaseline() {
    if (store.databases().size() != 2 || !isLocalEligible()) return null;
    try {
      D local = cluster.getLocalDatabase();
      if (!cluster.getBalancer().contains(local)) return null;
      return H2RouteCheck.fingerprint(local, cluster.getDecoder());
    } catch (java.sql.SQLException | RuntimeException failure) {
      H2RouteCheck.warn(store.getLocalDatabase(), failure);
      return null;
    }
  }

  private void publishBaseline(long generation, byte[] previous, byte[] candidate) {
    if (candidate == null) return;
    synchronized (hostGeneration) {
      if (generation == baselineGeneration && !stopped && promotionBaseline == previous)
        promotionBaseline = candidate;
    }
  }

  /** 双通道视图短暂不同步只撤销许可，不能用其间的单库新写刷新旧库基线。 */
  public void suspendHost() {
    synchronized (hostGeneration) {
      hostGeneration.incrementAndGet();
      ++baselineGeneration;
    }
  }


  private static final class CatchUp {
    final String view;
    final long generation;
    final byte[] baseline;
    CatchUp(String view, long generation, byte[] baseline) {
      this.view = view;
      this.generation = generation;
      this.baseline = baseline;
    }
  }
  private long nextCheck;

  public H2RecoveryCoordinator(H2RecoveryStore store, H2RecoveryParticipant<Z, D> participant,
      DistributedStateManager<Z, D> state, DistributedLockManager locks) {
    this.store = store; this.participant = participant; this.state = state; this.locks = locks;
    this.cluster = state.getDatabaseCluster();
  }

  public static Session current(DatabaseCluster<?, ?> cluster) {
    Session session = CURRENT.get();
    return session != null && session.owner.cluster == cluster ? session : null;
  }

  public static H2RecoveryCoordinator<?, ?> get(DatabaseCluster<?, ?> cluster) {
    if (cluster == null || cluster.getDistributedManager() == null) return null;
    Object value = cluster.getDistributedManager().getExtContext(H2RecoveryCoordinator.class.getName());
    return value instanceof H2RecoveryCoordinator ? (H2RecoveryCoordinator<?, ?>) value : null;
  }

  public static boolean installed(net.sf.hajdbc.state.distributed.StateCommandContext<?, ?> context) {
    return registered(context) != null;
  }

  private static Object registered(net.sf.hajdbc.state.distributed.StateCommandContext<?, ?> context) {
    Object value = context instanceof net.sf.hajdbc.state.distributed.DistributedManager
        ? ((net.sf.hajdbc.state.distributed.DistributedManager<?, ?>) context).getExtContext(H2RecoveryCoordinator.class.getName()) : null;
    return value != null ? value : get(context.getDatabaseCluster());
  }

  static boolean requiresProtectedRestore(net.sf.hajdbc.state.distributed.StateCommandContext<?, ?> context) {
    Object value = registered(context);
    return value != null && (!(value instanceof H2RecoveryCoordinator) || !((H2RecoveryCoordinator<?, ?>) value).usesLegacySync());
  }

  /** 调用方不再另取普通全局写锁，也不得在本方法返回后绕开决定再次直接 activate。 */
  public void synchronize(String target, Work work) throws Exception {
    synchronize(target, work, false);
  }

  public void synchronize(String target, Work work, boolean automatic) throws Exception {
    operationLock.lockInterruptibly();
    Operation operation = null;
    try {
      if (stopped || !discovered || CURRENT.get() != null)
        throw new IOException("H2 recovery coordinator is not ready");
      route.resetSamples();
      Snapshot previous = reconcileTarget(target);
      H2ActivationIntent.Snapshot latest = latest(previous);
      if (!latest.allApplied && !previous.databases.keySet().containsAll(latest.databases))
        throw new IOException("Original participants must acknowledge the previous H2 decision before a new restore");
      for (Reply reply : previous.responses.values()) {
        if (reply.running || !reply.intent.finished || reply.intent.epoch != latest.epoch
            || reply.intent.decision != latest.decision) throw new IOException("Previous H2 recovery is unresolved");
      }
      Reply targetReply = previous.databases.get(target);
      if (targetReply == null || !previous.databases.containsKey(store.getLocalDatabase())) throw new IOException("H2 source or target member is unavailable");
      CatchUp proof = automatic ? catchUp : null;
      catchUp = null;
      byte[] expected = null;
      if (store.databases().size() == 2) {
        if (proof == null) proof = new CatchUp(observedView, hostGeneration.get(), null);
        expected = requireDirection(target, targetReply, proof, latest.epoch);
      }
      long epoch = Math.max(latest.epoch, targetReply.operationEpoch);
      if (epoch == Long.MAX_VALUE) throw new IOException("H2 recovery epoch exhausted");
      operation = new Operation(target, store.target(target).identity, store.getLocalDatabase(), epoch + 1,
          UUID.randomUUID().toString(), targetReply.generation, state.getDispatcher().getLocal(),
          locks.getLocalMember(), previous.stateView, previous.lockView, previous.databases.keySet());
      // 本地先落盘，远端任一准备结果未知也留有可自动查询的发起端记录。
      Reply prepared = participant.handle(H2RecoveryCommand.prepare(operation));
      if (prepared.status != Status.PREPARED) throw new IOException("Local H2 recovery prepare failed");
      Snapshot preparedAll = broadcast(H2RecoveryCommand.prepare(operation), previous, Status.PREPARED);
      if (proof != null) {
        requireCatchUp(proof);
        if (expected.length != 0 && !java.util.Arrays.equals(expected, H2RouteCheck.fingerprint(cluster.getDatabase(target), cluster.getDecoder())))
          throw new IOException("H2 target changed before protected restore");
        if (proof.baseline == null && expected.length != 0 && !matchesResidue(targetReply, expected)
            && !java.util.Arrays.equals(expected, H2RouteCheck.fingerprint(cluster.getLocalDatabase(), cluster.getDecoder())))
          throw new IOException("H2 source changed before equal-data repair");
      }
      Session session = new Session(this, operation, preparedAll, proof, expected);
      CURRENT.set(session);
      work.run();
      if (session.restored == null) throw new IOException("H2 synchronization did not confirm a restore");
      if (proof != null) requireCatchUp(proof);
      H2ActivationIntent.Snapshot committed = participant.decide(operation, session.restored);
      broadcast(H2RecoveryCommand.apply(target, operation.targetIdentity, committed), preparedAll, Status.DECIDED);
      H2ActivationIntent.Snapshot completed = participant.allApplied(target, operation.epoch, operation.id);
      broadcast(H2RecoveryCommand.apply(target, operation.targetIdentity, completed), preparedAll, Status.DECIDED);
      promotionBaseline = null;
      route.clear();
    } catch (Exception | Error failure) {
      if (operation != null) {
        try {
          H2ActivationIntent.Snapshot decision = participant.abort(target);
          // abort 保留已存在的 COMMIT。应用失败仍保留写保护，交给后续核对。
          if (decision.decision == H2ActivationIntent.Decision.ABORT || decision.decision == H2ActivationIntent.Decision.COMMIT) {
            Snapshot current = collect(target);
            broadcast(H2RecoveryCommand.apply(target, operation.targetIdentity, decision), current, Status.DECIDED);
          }
        } catch (Exception | Error cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
      }
      throw failure;
    } finally {
      CURRENT.remove();
      operationLock.unlock();
    }
  }

  /** 状态通道启动后、恢复活动库和健康选主前调用；发现未决先安装本地写保护。 */
  public void discover() throws Exception {
    operationLock.lockInterruptibly();
    try {
      if (stopped) throw new IOException("H2 recovery coordinator is stopped");
      if (discoverLegacyPair(viewKey())) return;
      for (String database : store.databases()) rememberSettled(database, reconcileTarget(database));
      observedView = viewKey();
      discovered = true;
    } finally { operationLock.unlock(); }
  }

  /** 复用已有调度线程；同步正在执行时不等待、不创建并行恢复任务。 */
  public void reconcile() throws Exception {
    if (stopped || !operationLock.tryLock()) return;
    try {
      String view = viewKey();
      long now = System.nanoTime();
      if (view.equals(observedView) && nextCheck != 0 && now - nextCheck < 0) return;
      nextCheck = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
      if (!view.equals(observedView)) {
        synchronized (hostGeneration) { hostGeneration.incrementAndGet(); }
        settled.clear();
        if (legacyView != null) discovered = false;
        legacyView = null;
        observedView = view;
      }
      if (usesLegacySync()) return;
      if (settled.isEmpty() && discoverLegacyPair(view)) return;
      for (String database : store.databases()) {
        H2ActivationIntent.Snapshot record = store.target(database).intent.snapshot();
        if (!Long.valueOf(record.epoch).equals(settled.get(database))) rememberSettled(database, reconcileTarget(database));
      }
      discovered = true;
    } finally { operationLock.unlock(); }
  }

  private String viewKey() {
    return state.getDispatcher().membershipSnapshot().getViewId() + "|" + locks.membershipSnapshot().getViewId();
  }

  /** 只凭同一双机视图内的实际旧格式回复选用旧流程，网络超时不能判定版本。 */
  private boolean discoverLegacyPair(String view) {
    legacyView = null;
    MembershipSnapshot members = state.getDispatcher().membershipSnapshot();
    if (members.getMembers().size() != 2 || locks.membershipSnapshot().getMembers().size() != 2
        || !store.allowsLegacySync()) return false;
    Member local = state.getDispatcher().getLocal();
    if (!members.getMembers().contains(local)) return false;
    for (Member peer : members.getMembers()) {
      if (peer.equals(local)) continue;
      NodeHealth reply = state.execute(new NodeHealthCommand<Z, D>(), peer);
      if (reply != null && !reply.reportsRecoveryEligibility() && view.equals(viewKey())) {
        legacyView = view;
        observedView = view;
        discovered = true;
        return true;
      }
    }
    return false;
  }

  public boolean usesLegacySync() {
    String view = legacyView;
    return !stopped && view != null && store.allowsLegacySync() && view.equals(viewKey());
  }

  private void rememberSettled(String database, Snapshot snapshot) throws IOException {
    H2ActivationIntent.Snapshot record = latest(snapshot);
    if (record.decision == H2ActivationIntent.Decision.PENDING) return;
    if (record.decision != H2ActivationIntent.Decision.NONE && !record.allApplied && !snapshot.databases.keySet().containsAll(record.databases)) return;
    for (Reply reply : snapshot.responses.values())
      if (reply.intent.epoch != record.epoch || reply.intent.decision != record.decision || !reply.intent.finished) return;
    settled.put(database, record.epoch);
  }

  public boolean isEligible(String database) { return discovered && !stopped && participant.isEligible(database); }
  /** 仅在确认提交分歧后调用。沿用恢复代次，旧消息不能撤销新恢复的资格。 */
  public long replicaEpoch(String id) throws IOException {
    return store.target(id).intent.snapshot().epoch;
  }

  public boolean excludeReplica(String id, long epoch) throws IOException {
    H2RecoveryStore.Target target = store.target(id);
    if (epoch < 0 || target.intent.snapshot().epoch != epoch) return false;
    target.disputedEpoch = epoch;
    return true;
  }

  public boolean isLocalEligible() { return isEligible(store.getLocalDatabase()); }

  /** 活动列表仅是提示，双机远端库须由主节点通知或本轮核验加入。 */
  public boolean allowsListedRoute(String id) {
    return store.databases().size() != 2 || store.getLocalDatabase().equals(id) || usesLegacySync()
        || cluster.getBalancer().contains(cluster.getDatabase(id));
  }

  /** 主端隔离期间拒绝迟到的普通激活通知，允许持锁核验线程和本轮恢复决定。 */
  public boolean blocksRemoteRoute(String id) {
    return route.isolated() && !store.getLocalDatabase().equals(id) && !operationLock.isHeldByCurrentThread()
        && state.getHealth().isHost() && !isApplying(id);
  }

  /** 自动任务仅在正常初装、已知失败重试或旧协议下继续原同步流程。 */
  public boolean allowAutomaticRestore(String id) throws InterruptedException {
    return allowAutomaticRestore(id, System.nanoTime());
  }

  boolean allowAutomaticRestore(String id, long now) throws InterruptedException {
    if (store.databases().size() != 2 || store.getLocalDatabase().equals(id) || usesLegacySync()) return true;
    if (!operationLock.tryLock()) return false;
    try {
      D db = cluster.getDatabase(id);
      catchUp = null;
      String view = observedView;
      long generation = hostGeneration.get();
      if (!currentHost(view, generation)) {
        route.resetSamples();
        return false;
      }
      byte[] observedBaseline = promotionBaseline;
      java.util.Set<D> observedRoutes = cluster.getBalancer().getDatabases();
      observingPeer = true;
      Member member = state.getMember(db.getIp());
      NodeHealth peer = member == null ? null : state.getHealth().getNodeHealth(member);
      boolean active = cluster.getBalancer().contains(db);
      if (peer == null || peer.getLocalDatabaseActive() == null || !currentHost(view, generation)) {
        route.resetSamples();
        return false;
      }
      boolean remote = peer.getLocalDatabaseActive();
      if (active && remote && peer.isRecoveryEligible() && isEligible(id) && !route.isolated()
          && H2RouteCheck.isStandby(peer)) {
        // 旧的双活观察不能清除并发摘库刚发布的追平证据。
        synchronized (hostGeneration) {
          if (generation != hostGeneration.get() || promotionBaseline != observedBaseline
              || cluster.getBalancer().getDatabases() != observedRoutes) return false;
          promotionBaseline = null;
          route.clear();
        }
        return false;
      }
      observingPeer = false;
      H2ActivationIntent.Snapshot record = store.target(id).intent.snapshot();
      if (active || remote || record.decision == H2ActivationIntent.Decision.COMMIT
          || (record.epoch == 0 && store.target(store.getLocalDatabase()).intent.snapshot().epoch > 0)) {
        route.isolate();
        if (active) cluster.deactivate(db, state.getLocalStateManager());
      }
      // ABORT 只能取消业务资格。重试仍须独立证明目标为空或仍匹配原基线。
      if (record.decision == H2ActivationIntent.Decision.ABORT) {
        route.isolate();
        if (!record.finished || !record.allApplied || !store.getLocalDatabase().equals(record.ownerDatabase)
            || remote || peer.getState() != net.sf.hajdbc.state.distributed.NodeState.ready) return false;
        if (emptyTarget(db)) return currentHost(view, generation);
        byte[] baseline = promotionBaseline;
        byte[] remoteData = H2RouteCheck.fingerprint(db, cluster.getDecoder());
        if (!java.util.Arrays.equals(baseline, remoteData)) {
          Reply target = collect(id).databases.get(id);
          return (matchesResidue(target, remoteData)
              || java.util.Arrays.equals(remoteData, H2RouteCheck.fingerprint(cluster.getLocalDatabase(), cluster.getDecoder())))
              && currentHost(view, generation);
        }
        if (!currentHost(view, generation)) return false;
        catchUp = new CatchUp(view, generation, baseline);
        return true;
      }
      if (!route.isolated()) {
        if (!record.finished || peer.getState() != net.sf.hajdbc.state.distributed.NodeState.ready) return false;
        if (record.epoch != 0 || !peer.isRecoveryEligible()) return false;
        // 首次建立的基线不证明目标为空。已有表时同样禁止凭主节点身份覆盖。
        if (emptyTarget(db)) return currentHost(view, generation);
        route.isolate();
      }
      if (!peer.isRecoveryEligible() || !isEligible(id) || !H2RouteCheck.isStandby(peer)) {
        route.resetSamples();
        return false;
      }
      if (route.confirm(view, generation, member, record.epoch, remote, now)) {
        verifyRoutes(db, member, view, generation);
        return catchUp != null;
      }
    } catch (IOException | java.sql.SQLException | RuntimeException failure) {
      route.resetSamples();
      H2RouteCheck.warn(id, failure);
    } finally {
      observingPeer = false;
      operationLock.unlock();
    }
    return false;
  }

  private boolean currentHost(String view, long generation) {
    net.sf.hajdbc.state.health.ClusterHealth health = state.getHealth();
    return generation == hostGeneration.get() && health != null && health.isHost() && view.equals(viewKey()) && isLocalEligible();
  }

  private boolean emptyTarget(D db) throws java.sql.SQLException {
    try (java.sql.Connection connection = db.connect(db.getConnectionSource(), db.decodePassword(cluster.getDecoder()))) {
      return !H2RestoreDatabaseChecks.hasUserTables(connection);
    }
  }

  /** 管理激活与自动同步共用方向校验。DROP 记录早于 SQL，不能证明目标已空。 */
  private byte[] requireDirection(String id, Reply target, CatchUp proof, long epoch) throws IOException, java.sql.SQLException {
    D db = cluster.getDatabase(id);
    if (store.getLocalDatabase().equals(id) || usesLegacySync() || target.restoreStage == null
        || !target.localState.equals(state.getMember(db.getIp())))
      throw new IOException("Unverified H2 restore target");
    requireCatchUp(proof);
    NodeHealth peer = state.getHealth().getNodeHealth(target.localState);
    if (peer == null || peer.getState() != net.sf.hajdbc.state.distributed.NodeState.ready
        || !Boolean.FALSE.equals(peer.getLocalDatabaseActive()) || cluster.getBalancer().contains(db))
      throw new IOException("H2 restore requires an inactive standby");
    byte[] expected = proof.baseline;
    if (expected == null) {
      if (emptyTarget(db)) expected = new byte[0];
      else {
        // 修复未收口的历史决定时，只有两库内容相同才可在无升主基线时重新同步。
        if (epoch == 0) throw new IOException("H2 target is not empty");
        expected = H2RouteCheck.fingerprint(db, cluster.getDecoder());
        if (!matchesResidue(target, expected)
            && !java.util.Arrays.equals(expected, H2RouteCheck.fingerprint(cluster.getLocalDatabase(), cluster.getDecoder())))
          throw new IOException("H2 target differs from the source");
      }
    }
    requireCatchUp(proof);
    return expected;
  }

  /** 只允许原发起库修复同一已撤销导入，目标变化后不得再使用之前的证据。 */
  private boolean matchesResidue(Reply target, byte[] data) {
    return target != null && target.failedImport != null && !target.running && target.intent.allApplied
        && target.intent.decision == H2ActivationIntent.Decision.ABORT && target.intent.epoch == target.operationEpoch
        && store.getLocalDatabase().equals(target.intent.ownerDatabase)
        && java.util.Base64.getEncoder().encodeToString(data).equals(target.failedImport);
  }

  private void requireCatchUp(CatchUp proof) throws IOException {
    if ((proof.baseline != null && promotionBaseline != proof.baseline) || !currentHost(proof.view, proof.generation)
        || !cluster.getBalancer().contains(cluster.getLocalDatabase()))
      throw new IOException("H2 catch-up lost its promotion baseline");
  }

  /** 已有数据的两库只做等值核验，任何失败均不执行 DROP 或恢复 SQL。 */
  private void verifyRoutes(D db, Member member, String view, long generation) throws IOException, java.sql.SQLException, InterruptedException {
    java.util.concurrent.locks.Lock lock = cluster.getLockManager().writeLock(null);
    if (!lock.tryLock(1, java.util.concurrent.TimeUnit.SECONDS)) return;
    try {
      String id = db.getId();
      D local = cluster.getLocalDatabase();
      if (!currentHost(view, generation) || !cluster.getBalancer().contains(local)) return;
      Snapshot snapshot = collect(id);
      Reply reply = snapshot.databases.get(id);
      if (reply == null || !member.equals(reply.localState) || snapshot.databases.size() != 2) return;
      H2ActivationIntent.Snapshot record = latest(snapshot);
      for (Reply result : snapshot.responses.values()) {
        if (result.running || !result.eligible || !result.intent.finished || result.intent.epoch != record.epoch
            || result.intent.decision != record.decision || (record.epoch > 0 && !result.intent.allApplied)) return;
      }
      byte[] remote = H2RouteCheck.fingerprint(db, cluster.getDecoder());
      boolean equal = java.util.Arrays.equals(remote, H2RouteCheck.fingerprint(local, cluster.getDecoder()));
      NodeHealth peer = state.getHealth().getNodeHealth(member);
      requireViews(snapshot.stateView, snapshot.lockView);
      if (!currentHost(view, generation) || !isEligible(id)
          || !H2RouteCheck.isStandby(peer) || !peer.isRecoveryEligible() || peer.getLocalDatabaseActive() == null) return;
      if (!equal) {
        byte[] baseline = promotionBaseline;
        if (peer.getLocalDatabaseActive() || peer.getState() != net.sf.hajdbc.state.distributed.NodeState.ready) return;
        if (java.util.Arrays.equals(remote, baseline)) catchUp = new CatchUp(view, generation, baseline);
        else route.reject(id);
        return;
      }
      try {
        cluster.activate(db, state);
        NodeHealth confirmed = state.getHealth().getNodeHealth(member);
        if (currentHost(view, generation) && H2RouteCheck.isStandby(confirmed)
            && confirmed.isRecoveryEligible() && Boolean.TRUE.equals(confirmed.getLocalDatabaseActive())
            && cluster.getBalancer().contains(db)) {
          promotionBaseline = null;
          route.clear();
        }
      } finally {
        // 对端可能已经激活而确认丢失。只有原主、原视图仍有效时才向两端撤销。
        if (route.isolated()) cluster.deactivate(db, currentHost(view, generation) ? state : state.getLocalStateManager());
      }
    } finally { lock.unlock(); }
  }
  public boolean isApplying(String database) { return !stopped && participant.isApplying(database); }
  public void stop() throws IOException { stopped = true; discovered = false; participant.stop(); }

  private Snapshot reconcileTarget(String database) throws Exception {
    Snapshot snapshot = collect(database);
    H2ActivationIntent.Snapshot record = latest(snapshot);
    if (record.decision == H2ActivationIntent.Decision.NONE) return snapshot;
    participant.installDiscovered(database, record);
    if (record.decision == H2ActivationIntent.Decision.PENDING && record.ownerDatabase.equals(store.getLocalDatabase())) {
      record = participant.abort(database);
      snapshot = collect(database);
    }
    if (record.decision == H2ActivationIntent.Decision.COMMIT || record.decision == H2ActivationIntent.Decision.ABORT) {
      snapshot = broadcast(H2RecoveryCommand.apply(database, store.target(database).identity, record), snapshot, Status.DECIDED);
      if (!record.allApplied && record.ownerDatabase.equals(store.getLocalDatabase())
          && snapshot.databases.keySet().containsAll(record.databases)) {
        record = participant.allApplied(database, record.epoch, record.operation);
        snapshot = broadcast(H2RecoveryCommand.apply(database, store.target(database).identity, record), snapshot, Status.DECIDED);
      }
    }
    return snapshot;
  }

  private Snapshot collect(String database) throws IOException {
    MembershipSnapshot stateView = state.getDispatcher().membershipSnapshot();
    MembershipSnapshot lockView = locks.membershipSnapshot();
    return validate(database, stateView, lockView, all(H2RecoveryCommand.probe(database, store.target(database).identity)), null);
  }

  private Snapshot broadcast(H2RecoveryCommand command, Snapshot expected, Status status) throws IOException {
    requireViews(expected.stateView, expected.lockView);
    Snapshot result = validate(command.target, expected.stateView, expected.lockView, all(command), status);
    for (Reply reply : result.responses.values()) {
      H2ActivationIntent.Snapshot record = reply.intent;
      if (command.operation != null) {
        Operation operation = command.operation;
        if (record.epoch != operation.epoch || !record.operation.equals(operation.id)
            || !record.owner.equals(operation.owner()) || !record.ownerDatabase.equals(operation.ownerDatabase)
            || !record.membership.equals(operation.membership()) || !record.participants.equals(operation.participants())
            || !record.databases.equals(operation.databases)
            || record.decision != H2ActivationIntent.Decision.PENDING
            || (command.digest != null && !command.digest.equals(record.digest)))
          throw new IOException("Stale H2 recovery acknowledgement");
      } else if (command.evidence != null) {
        H2ActivationIntent.Snapshot proof = command.evidence;
        if (record.epoch != proof.epoch || !record.operation.equals(proof.operation)
            || !record.owner.equals(proof.owner) || !record.ownerDatabase.equals(proof.ownerDatabase)
            || !record.membership.equals(proof.membership) || !record.participants.equals(proof.participants)
            || !record.databases.equals(proof.databases)
            || !record.digest.equals(proof.digest) || record.decision != proof.decision
            || record.restoredGeneration != proof.restoredGeneration || !record.finished || (proof.allApplied && !record.allApplied))
          throw new IOException("H2 decision was not applied by every member");
      }
    }
    requireViews(expected.stateView, expected.lockView);
    return result;
  }

  private Snapshot validate(String database, MembershipSnapshot stateView, MembershipSnapshot lockView,
      Map<Member, Reply> responses, Status status) throws IOException {
    if (responses == null || !responses.keySet().equals(stateView.getMembers())) throw new IOException("Incomplete H2 recovery replies");
    Map<String, Reply> databases = new HashMap<>(); Set<Member> lockMembers = new HashSet<>();
    for (Map.Entry<Member, Reply> entry : responses.entrySet()) {
      Reply reply = entry.getValue();
      if (reply == null || !reply.matchesViews(entry.getKey(), stateView, lockView)
          || !database.equals(reply.target) || !store.target(database).identity.equals(reply.targetIdentity)
          || reply.intent == null || (status != null && reply.status != status)
          || !store.databases().contains(reply.localDatabase) || databases.put(reply.localDatabase, reply) != null
          || !lockMembers.add(reply.localLock)) throw new IOException("Invalid H2 recovery member or result");
    }
    if (!lockMembers.equals(lockView.getMembers())) throw new IOException("H2 state and lock membership differ");
    requireViews(stateView, lockView);
    return new Snapshot(stateView, lockView, responses, databases);
  }

  private void requireViews(MembershipSnapshot stateView, MembershipSnapshot lockView) throws IOException {
    if (stopped || !stateView.equals(state.getDispatcher().membershipSnapshot()) || !lockView.equals(locks.membershipSnapshot()))
      throw new IOException("H2 recovery membership changed");
  }

  /** 同一代次可以有尚未收到绑定的空摘要，但不能存在两个相反的终局或不同操作。 */
  private static H2ActivationIntent.Snapshot latest(Snapshot snapshot) throws IOException {
    H2ActivationIntent.Snapshot latest = null;
    for (Reply reply : snapshot.responses.values()) {
      H2ActivationIntent.Snapshot value = reply.intent;
      if (latest == null || value.epoch > latest.epoch) latest = value;
    }
    for (Reply reply : snapshot.responses.values()) {
      H2ActivationIntent.Snapshot value = reply.intent;
      if (value.epoch != latest.epoch || value.epoch == 0) continue;
      if (!value.operation.equals(latest.operation) || !value.owner.equals(latest.owner)
          || !value.ownerDatabase.equals(latest.ownerDatabase) || !value.membership.equals(latest.membership)
          || !value.participants.equals(latest.participants)
          || !value.databases.equals(latest.databases)
          || (!value.digest.isEmpty() && !latest.digest.isEmpty() && !value.digest.equals(latest.digest)))
        throw new IOException("Conflicting H2 recovery records");
      boolean terminal = value.decision == H2ActivationIntent.Decision.COMMIT || value.decision == H2ActivationIntent.Decision.ABORT;
      boolean latestTerminal = latest.decision == H2ActivationIntent.Decision.COMMIT || latest.decision == H2ActivationIntent.Decision.ABORT;
      if (terminal && latestTerminal && (value.decision != latest.decision || value.restoredGeneration != latest.restoredGeneration))
        throw new IOException("Conflicting durable H2 recovery decisions");
      if ((terminal && !latestTerminal) || (terminal && latestTerminal && value.allApplied && !latest.allApplied)
          || (!latestTerminal && latest.digest.isEmpty() && !value.digest.isEmpty())) latest = value;
    }
    return latest;
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private Map<Member, Reply> all(H2RecoveryCommand command) {
    return (Map) state.executeAll((net.sf.hajdbc.distributed.Command) command);
  }

  @FunctionalInterface public interface Work { void run() throws Exception; }
  private static final class Snapshot {
    final MembershipSnapshot stateView, lockView;
    final Map<Member, Reply> responses; final Map<String, Reply> databases;
    Snapshot(MembershipSnapshot stateView, MembershipSnapshot lockView, Map<Member, Reply> responses, Map<String, Reply> databases) {
      this.stateView = stateView; this.lockView = lockView; this.responses = responses; this.databases = databases;
    }
  }

  /** 仅同步调用线程可见；不把 JDBC 连接或可执行任务发送给远端。 */
  public static final class Session {
    private final H2RecoveryCoordinator<?, ?> owner;
    private final Operation operation;
    private Snapshot prepared;
    private Reply restored;
    private boolean sourceChecked;
    private final CatchUp proof;
    private final byte[] expected;
    private Session(H2RecoveryCoordinator<?, ?> owner, Operation operation, Snapshot prepared, CatchUp proof, byte[] expected) {
      this.expected = expected;
      this.proof = proof;
      this.owner = owner; this.operation = operation; this.prepared = prepared;
    }
    public File dumpFile() throws IOException {
      Path zip = owner.store.inputPath(operation.target, operation.id);
      return new File(zip.toString().substring(0, zip.toString().length() - 4));
    }
    public void checkSource(String database) throws IOException {
      if (operation.target.equals(database)) throw new IOException("H2 restore cannot use its own target as source");
      if (!owner.store.getLocalDatabase().equals(database)) throw new IOException("H2 export must use the initiating node's local database");
      Snapshot source = owner.collect(database);
      Reply local = source.databases.get(database);
      if (local == null || !local.eligible || local.running) throw new IOException("H2 source is not eligible");
      sourceChecked = true;
    }
    public void restore(Database<?> target, File script) throws Exception {
      if (!operation.target.equals(target.getId()) || !sourceChecked || restored != null || !dumpFile().equals(script))
        throw new IOException("H2 restore is outside the current synchronization operation");
      File zip = new File(script.getPath() + ".zip");
      String digest = H2RecoveryParticipant.digest(zip.toPath());
      if (owner.participant.handle(H2RecoveryCommand.bind(operation, digest)).status != Status.INPUT_BOUND)
        throw new IOException("Local H2 input binding failed");
      prepared = owner.broadcast(H2RecoveryCommand.bind(operation, digest), prepared, Status.INPUT_BOUND);
      Reply targetReply = prepared.databases.get(operation.target);
      if (targetReply.inputPath == null) throw new IOException("Missing receiver-owned H2 input path");
      if (!owner.state.getSyncMgr().upload(targetReply.localState, zip, targetReply.inputPath)) throw new IOException("H2 restore upload failed");
      if (proof != null) owner.requireCatchUp(proof);
      Reply result = owner.state.getSyncMgr().executeOnce(targetReply.localState,
          H2RecoveryCommand.restore(operation, digest, targetReply.inputPath, expected));
      if (result == null || result.status != Status.RESTORED
          || !targetReply.localState.equals(result.localState) || !targetReply.localLock.equals(result.localLock))
        throw new IOException("H2 restore failed or its one-shot result is unknown");
      restored = result;
    }
  }
}
