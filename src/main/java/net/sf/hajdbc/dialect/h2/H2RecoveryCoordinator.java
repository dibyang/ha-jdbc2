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
import net.sf.hajdbc.state.DatabaseEvent;
import net.sf.hajdbc.state.distributed.DeactivationCommand;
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
  private volatile boolean discovered;
  private volatile boolean stopped;
  private final Map<String, Long> settled = new HashMap<>();
  private volatile String legacyView;
  private volatile String observedView = "";
  private final H2RouteCheck route = new H2RouteCheck();
  private final java.util.concurrent.atomic.AtomicLong hostGeneration = new java.util.concurrent.atomic.AtomicLong();

  private final java.util.concurrent.atomic.AtomicReference<CatchUp> catchUp = new java.util.concurrent.atomic.AtomicReference<>();

  /** 任主变化使尚未开始的追平失效。保留原方法签名。 */
  public void hostChanged(boolean promoted) {
    suspendHost();
  }

  public boolean removeReplica(String id) {
    return removeReplica(id, null);
  }

  public boolean removeReplica(String id, java.util.Set<?> expected) {
    D db = cluster.getDatabase(id);
    return expected == null ? cluster.getBalancer().remove(db)
        : cluster.getBalancer().removeIfUnchanged(db, expected);
  }

  public void suspendHost() {
    hostGeneration.incrementAndGet();
  }

  /** 只记录本轮核对时的备库内容，防止核对后、清库前出现新写入。 */
  private static final class CatchUp {
    final String view;
    final long generation;
    byte[] targetData;
    java.sql.Connection sample;
    CatchUp(String view, long generation) {
      this.view = view;
      this.generation = generation;
    }
    void close() {
      if (sample != null) {
        try { sample.close(); }
        catch (java.sql.SQLException failure) { H2RouteCheck.warn("standby session close", failure); }
      }
    }
  }

  /** 自动激活被跳过或中断时释放未交给同步流程的采样连接。 */
  public void discardAutomaticRestore() {
    CatchUp unused = catchUp.getAndSet(null);
    if (unused != null) unused.close();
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
    CatchUp proof = automatic ? catchUp.getAndSet(null) : null;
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
      byte[] expected = null;
      if (store.databases().size() == 2) {
        if (proof == null) {
          if (automatic) throw new IOException("Missing H2 automatic catch-up approval");
          proof = new CatchUp(observedView, hostGeneration.get());
        }
        expected = requireDirection(target, targetReply, proof);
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
      // HA 写锁挡不住 H2 直连。由接收端在数据库独占下复查，不能在此重新采样替换。
      if (proof != null) requireCatchUp(proof);
      Session session = new Session(this, operation, preparedAll, proof, expected);
      CURRENT.set(session);
      work.run();
      if (session.restored == null) throw new IOException("H2 synchronization did not confirm a restore");
      if (proof != null) requireCatchUp(proof);
      H2ActivationIntent.Snapshot committed = participant.decide(operation, session.restored);
      broadcast(H2RecoveryCommand.apply(target, operation.targetIdentity, committed), preparedAll, Status.DECIDED);
      H2ActivationIntent.Snapshot completed = participant.allApplied(target, operation.epoch, operation.id);
      broadcast(H2RecoveryCommand.apply(target, operation.targetIdentity, completed), preparedAll, Status.DECIDED);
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
      if (proof != null) proof.close();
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
        hostGeneration.incrementAndGet();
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

  /** Only the current pair's committed restore can identify a previously unknown host. */
  public boolean restoredFrom(Member host, String source) {
    if (store.databases().size() != 2 || !isLocalEligible()) return false;
    try {
      H2ActivationIntent.Snapshot record = store.target(store.getLocalDatabase()).intent.snapshot();
      return record.finished && record.decision == H2ActivationIntent.Decision.COMMIT
          && record.ownerDatabase.equals(source) && record.owner.equals(MembershipSnapshot.memberId(host))
          && record.participants.contains(MembershipSnapshot.memberId(state.getDispatcher().getLocal()))
          && record.membership.equals(viewKey()) && isLocalEligible();
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  public boolean hasLocalRestoreSession() {
    return !stopped && store.hasLocalRestoreSession();
  }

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

  /** 双机按当前选主方向追平，旧协议仍走原流程。 */
  public boolean allowAutomaticRestore(String id) throws InterruptedException {
    return allowAutomaticRestore(id, System.nanoTime());
  }

  boolean allowAutomaticRestore(String id, long now) throws InterruptedException {
    if (store.databases().size() != 2 || store.getLocalDatabase().equals(id) || usesLegacySync()) return true;
    if (!operationLock.tryLock()) return false;
    try {
      D db = cluster.getDatabase(id);
      discardAutomaticRestore();
      String view = observedView;
      long generation = hostGeneration.get();
      if (!currentHost(view, generation)) {
        route.resetSamples();
        return false;
      }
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
        route.resetSamples();
        return false;
      }
      H2ActivationIntent.Snapshot record = store.target(id).intent.snapshot();
      boolean disputed = store.target(id).disputedEpoch == record.epoch;
      if (active || remote || disputed || !peer.isRecoveryEligible() || record.decision == H2ActivationIntent.Decision.COMMIT
          || (record.epoch == 0 && store.target(store.getLocalDatabase()).intent.snapshot().epoch > 0)) {
        route.isolate();
        if (active) cluster.deactivate(db, state.getLocalStateManager());
      }
      // 上轮失败已收口后，当前主库可以重新同步未激活的备库。
      if (record.decision == H2ActivationIntent.Decision.ABORT) {
        route.isolate();
        if (!record.finished || !record.allApplied || remote
            || peer.getState() != net.sf.hajdbc.state.distributed.NodeState.ready) return false;
        catchUp.set(new CatchUp(view, generation));
        return currentHost(view, generation);
      }
      if (!route.isolated()) {
        if (!record.finished || peer.getState() != net.sf.hajdbc.state.distributed.NodeState.ready) return false;
        if (record.epoch != 0) return false;
        if (!isEligible(id) || emptyTarget(db)) {
          catchUp.set(new CatchUp(view, generation));
          return currentHost(view, generation);
        }
        route.isolate();
      }
      if (!H2RouteCheck.isStandby(peer)) {
        route.resetSamples();
        return false;
      }
      if (route.confirm(view, generation, member, record.epoch, remote, now)) {
        verifyRoutes(db, member, view, generation, remote);
        return catchUp.get() != null;
      }
    } catch (IOException | java.sql.SQLException | RuntimeException failure) {
      discardAutomaticRestore();
      route.resetSamples();
      H2RouteCheck.warn(id, failure);
    } finally {
      operationLock.unlock();
    }
    return false;
  }

  private boolean currentHost(String view, long generation) {
    net.sf.hajdbc.state.health.ClusterHealth health = state.getHealth();
    return generation == hostGeneration.get() && health != null && health.isHost()
        && state.getDispatcher().getLocal().equals(health.getHost()) && view.equals(viewKey()) && isLocalEligible();
  }

  private boolean emptyTarget(D db) throws java.sql.SQLException {
    try (java.sql.Connection connection = db.connect(db.getConnectionSource(), db.decodePassword(cluster.getDecoder()))) {
      return !H2RestoreDatabaseChecks.hasUserTables(connection);
    }
  }

  /** 管理激活与自动同步共用方向校验，不要求目标匹配历史数据。 */
  private byte[] requireDirection(String id, Reply target, CatchUp proof) throws IOException, java.sql.SQLException {
    D db = cluster.getDatabase(id);
    if (store.getLocalDatabase().equals(id) || usesLegacySync() || target.restoreStage == null
        || !target.localState.equals(state.getMember(db.getIp())))
      throw new IOException("Unverified H2 restore target");
    requireCatchUp(proof);
    NodeHealth peer = state.getHealth().getNodeHealth(target.localState);
    if (peer == null || peer.getState() != net.sf.hajdbc.state.distributed.NodeState.ready
        || !Boolean.FALSE.equals(peer.getLocalDatabaseActive()) || cluster.getBalancer().contains(db))
      throw new IOException("H2 restore requires an inactive standby");
    if (proof.targetData == null) {
      if (emptyTarget(db)) proof.targetData = new byte[0];
      else sampleTarget(db, target, proof);
    }
    requireCatchUp(proof);
    return proof.targetData;
  }

  /** 保持同一 H2 实例存活直到独占复查。老版本只能核对完整数据指纹。 */
  private void sampleTarget(D db, Reply reply, CatchUp proof) throws java.sql.SQLException {
    if (route.isolated() && reply.supportsStandbyMarker) {
      proof.sample = db.connect(db.getConnectionSource(), db.decodePassword(cluster.getDecoder()));
      proof.targetData = H2RouteCheck.standbyMarker(proof.sample, null);
    } else {
      proof.targetData = H2RouteCheck.fingerprint(db, cluster.getDecoder());
    }
  }

  private void requireCatchUp(CatchUp proof) throws IOException {
    if (!currentHost(proof.view, proof.generation) || !cluster.getBalancer().contains(cluster.getLocalDatabase()))
      throw new IOException("H2 catch-up lost its elected source");
  }

  /** 已隔离且两端都摘除的备库只允许受保护恢复。对端仍活动时才比较内容以恢复路由。 */
  private void verifyRoutes(D db, Member member, String view, long generation, boolean remoteActive) throws IOException, java.sql.SQLException, InterruptedException {
    java.util.concurrent.locks.Lock lock = cluster.getLockManager().writeLock(null);
    if (!lock.tryLock(1, java.util.concurrent.TimeUnit.SECONDS)) return;
    long disputedEpoch;
    try {
      String id = db.getId();
      D local = cluster.getLocalDatabase();
      if (!currentHost(view, generation) || !cluster.getBalancer().contains(local)) return;
      Snapshot snapshot = collect(id);
      Reply reply = snapshot.databases.get(id);
      if (reply == null || !member.equals(reply.localState) || snapshot.databases.size() != 2) return;
      H2ActivationIntent.Snapshot record = latest(snapshot);
      boolean disputed = store.target(id).disputedEpoch == record.epoch;
      // 主端重启可能丢失分歧标记。只有两端均摘除、上轮已收口的新接收端可重新恢复。
      // 这里不授予读写资格，后续仍须通过新代次 PREPARE、独占复核及 COMMIT。
      boolean restoreOnly = !remoteActive && reply.supportsStandbyMarker
          && (record.decision == H2ActivationIntent.Decision.NONE
              || (record.decision == H2ActivationIntent.Decision.COMMIT && reply.operationEpoch == record.epoch
                  && reply.generation == record.restoredGeneration));
      for (Reply result : snapshot.responses.values()) {
        if (result.running || (!result.eligible && !disputed && !(restoreOnly && result == reply))
            || !result.intent.finished || result.intent.epoch != record.epoch
            || result.intent.decision != record.decision || (record.epoch > 0 && !result.intent.allApplied)) return;
      }
      if (!remoteActive) {
        if (!route.isolated() || cluster.getBalancer().contains(db)) return;
        NodeHealth standby = state.getHealth().getNodeHealth(member);
        if (standby == null || (!restoreOnly && !disputed && !standby.isRecoveryEligible()) || !Boolean.FALSE.equals(standby.getLocalDatabaseActive())
            || standby.getState() != net.sf.hajdbc.state.distributed.NodeState.ready) return;
        requireViews(snapshot.stateView, snapshot.lockView);
        CatchUp proof = new CatchUp(view, generation);
        try {
          sampleTarget(db, reply, proof);
          requireCatchUp(proof);
          catchUp.set(proof);
        } finally {
          if (catchUp.get() != proof) proof.close();
        }
        return;
      }
      // 已确认提交分歧的备库只能重新恢复，不能凭指纹相同直接回到路由。
      boolean equal = !disputed && java.util.Arrays.equals(H2RouteCheck.fingerprint(db, cluster.getDecoder()),
          H2RouteCheck.fingerprint(local, cluster.getDecoder()));
      NodeHealth peer = state.getHealth().getNodeHealth(member);
      requireViews(snapshot.stateView, snapshot.lockView);
      if (!currentHost(view, generation) || !cluster.getBalancer().contains(local) || cluster.getBalancer().contains(db)
          || !H2RouteCheck.isStandby(peer) || !Boolean.TRUE.equals(peer.getLocalDatabaseActive())) return;
      if (equal) {
        if (isEligible(id) && peer.isRecoveryEligible()) rejoinEqualReplica(db, member, view, generation);
        return;
      }
      if (!reply.supportsStandbyMarker) return;
      synchronized (state) {
        if (!currentHost(view, generation) || !excludeReplica(id, record.epoch)) return;
        disputedEpoch = record.epoch;
      }
    } finally { lock.unlock(); }
    // 锁外补发。接收端复核主库、路由和代次。不论是否回执，都等下一轮确认已摘除。
    if (currentHost(view, generation) && member.equals(state.getMember(db.getIp()))) {
      state.execute(new DeactivationCommand<Z, D>(new DatabaseEvent(db), store.getLocalDatabase(), disputedEpoch), member);
    }
  }

  private void rejoinEqualReplica(D db, Member member, String view, long generation) {
    try {
      cluster.activate(db, state);
      NodeHealth confirmed = state.getHealth().getNodeHealth(member);
      if (currentHost(view, generation) && H2RouteCheck.isStandby(confirmed)
          && confirmed.isRecoveryEligible() && Boolean.TRUE.equals(confirmed.getLocalDatabaseActive())
          && cluster.getBalancer().contains(db)) {
        route.clear();
      }
    } finally {
      // 对端可能已经激活而确认丢失。只有原主、原视图仍有效时才向两端撤销。
      if (route.isolated()) cluster.deactivate(db, currentHost(view, generation) ? state : state.getLocalStateManager());
    }
  }
  public boolean isApplying(String database) { return !stopped && participant.isApplying(database); }
  public void stop() throws IOException { stopped = true; discovered = false; discardAutomaticRestore(); participant.stop(); }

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
