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
  private final H2HandoffWrites writes;
  private final boolean handoffEnabled;
  private final H2RecoveryParticipant<Z, D> participant;
  private final DistributedStateManager<Z, D> state;
  private final DistributedLockManager locks;
  private final DatabaseCluster<Z, D> cluster;
  private final ReentrantLock operationLock = new ReentrantLock();
  private volatile boolean discovered;
  private volatile String legacyView;
  private volatile boolean stopped;
  private final Map<String, Long> settled = new HashMap<>();
  private String observedView = "";
  private long nextCheck;
  // 仅在本进程观测到整轮受保护同步后建立；重启不能重建连续双写证据。
  private long qualifiedRevision = -1;
  private Operation qualifiedRecovery;

  public H2RecoveryCoordinator(H2RecoveryStore store, H2RecoveryParticipant<Z, D> participant,
      DistributedStateManager<Z, D> state, DistributedLockManager locks) {
    this.store = store; this.participant = participant; this.state = state; this.locks = locks;
    this.cluster = state.getDatabaseCluster();
    this.handoffEnabled = Boolean.getBoolean("ha-jdbc.h2-planned-handoff");
    this.writes = H2HandoffWrites.forStore(store, handoffEnabled);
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
    synchronize(target, work, null);
  }

  /** 供当前主机发起对已摘下的备库的本轮同步。窗口在取得操作锁后再次核对。 */
  public String sourceWindowFor(String target) {
    synchronized (store) {
      if (writes == null || stopped || !discovered || !"SOURCE_OPEN".equals(store.handoffPhase())
          || store.getLocalDatabase().equals(target) || !store.databases().contains(target)) return null;
      return store.handoffSequence() + ":" + store.handoffOperation();
    }
  }

  public void synchronize(String target, Work work, String requiredWindow) throws Exception {
    synchronize(target, work, requiredWindow, false);
  }

  public String rejoiningTarget() {
    return !stopped && discovered && writes != null ? store.rejoiningTarget() : null;
  }

  public String rejoinedOwnerDatabase() {
    return !stopped && discovered ? store.rejoinedOwner() : null;
  }

  public void synchronizeRejoiningTarget(String target, Work work) throws Exception {
    synchronize(target, work, null, true);
  }

  private void synchronize(String target, Work work, String requiredWindow, boolean rejoin) throws Exception {
    operationLock.lockInterruptibly();
    Operation operation = null;
    H2HandoffReceipt grant = null;
    boolean barrier = false;
    try {
      if (stopped || !discovered || CURRENT.get() != null) throw new IOException("H2 recovery coordinator is not ready");
      if (requiredWindow != null && !requiredWindow.equals(sourceWindowFor(target)))
        throw new IOException("The source H2 handoff window has changed");
      if (target.equals(store.rejoiningTarget()) != rejoin)
        throw new IOException("Returning H2 database requires the current owner rejoin operation");
      if (rejoin) {
        if (writes == null || cluster.getClusterHealth() == null || !cluster.getClusterHealth().isHost())
          throw new IOException("Only the current H2 write owner can restore the retired database");
        grant = store.handoffReceipt();
        H2HandoffFenceEvidence.requireConfirmed(grant.operation, grant.encode());
        requireRejoinMembers(collect(target), grant);
        if (store.rejoinStarted(target) && store.target(target).intent.snapshot().decision == H2ActivationIntent.Decision.COMMIT)
          writes.restoreRejoinBarrier();
        else if (!writes.beginRejoin()) throw new IOException("H2 writes are still running");
        barrier = true;
      }
      Snapshot previous = reconcileTarget(target);
      H2ActivationIntent.Snapshot latest = latest(previous);
      if (!latest.allApplied && !previous.databases.keySet().containsAll(latest.databases))
        throw new IOException("Original participants must acknowledge the previous H2 decision before a new restore");
      for (Reply reply : previous.responses.values()) {
        if (reply.running || !reply.intent.finished || reply.intent.epoch != latest.epoch
            || reply.intent.decision != latest.decision) throw new IOException("Previous H2 recovery is unresolved");
      }
      if (rejoin && store.rejoinStarted(target)) {
        if (latest.decision == H2ActivationIntent.Decision.COMMIT && latest.allApplied) {
          closeRejoin(grant, previous, latest);
          return;
        }
        // 已证实双方终止才可换代；同一失败实例不由健康周期重复清库。
        if (latest.decision != H2ActivationIntent.Decision.ABORT || !latest.allApplied
            || latest.participants.contains(MembershipSnapshot.memberId(previous.databases.get(target).localState)))
          throw new IOException("A resolved abort and a new H2 returning member are required for a fresh restore");
        for (Reply vote : previous.responses.values()) {
          if (!vote.intent.allApplied || !latest.operation.equals(vote.intent.operation))
            throw new IOException("Both H2 members must acknowledge the aborted recovery");
        }
      }
      Reply targetReply = previous.databases.get(target);
      if (targetReply == null || !previous.databases.containsKey(store.getLocalDatabase())) throw new IOException("H2 source or target member is unavailable");
      boolean handoffWindow = writes != null && "SOURCE_OPEN".equals(store.handoffPhase());
      String expectedWindow = handoffWindow ? store.handoffSequence() + ":" + store.handoffOperation() : null;
      if (requiredWindow != null && !requiredWindow.equals(expectedWindow))
        throw new IOException("The source H2 handoff window changed during recovery discovery");
      if (handoffWindow && !expectedWindow.equals(targetReply.standbyWindow))
        throw new IOException("H2 standby must acknowledge the same handoff window before recovery");
      long epoch = Math.max(latest.epoch, targetReply.operationEpoch);
      if (epoch == Long.MAX_VALUE) throw new IOException("H2 recovery epoch exhausted");
      operation = new Operation(target, store.target(target).identity, store.getLocalDatabase(), epoch + 1,
          UUID.randomUUID().toString(), targetReply.generation, state.getDispatcher().getLocal(),
          locks.getLocalMember(), previous.stateView, previous.lockView, previous.databases.keySet());
      // 本地先落盘，远端任一准备结果未知也留有可自动查询的发起端记录。
      Reply prepared = participant.handle(H2RecoveryCommand.prepare(operation));
      if (prepared.status != Status.PREPARED) throw new IOException("Local H2 recovery prepare failed");
      Snapshot preparedAll = broadcast(H2RecoveryCommand.prepare(operation), previous, Status.PREPARED);
      long writeBaseline = handoffWindow ? writes.recoveryBaseline() : -1;
      Session session = new Session(this, operation, preparedAll);
      CURRENT.set(session);
      work.run();
      if (session.restored == null) throw new IOException("H2 synchronization did not confirm a restore");
      H2ActivationIntent.Snapshot committed = participant.decide(operation, session.restored);
      broadcast(H2RecoveryCommand.apply(target, operation.targetIdentity, committed), preparedAll, Status.DECIDED);
      H2ActivationIntent.Snapshot completed = participant.allApplied(target, operation.epoch, operation.id);
      Snapshot confirmed = broadcast(H2RecoveryCommand.apply(target, operation.targetIdentity, completed), preparedAll, Status.DECIDED);
      if (rejoin) closeRejoin(grant, confirmed, completed);
      if (handoffWindow && operation.databases.equals(store.databases())) {
        final String window = store.handoffOperation();
        final long sequence = store.handoffSequence();
        if (expectedWindow.equals(confirmed.databases.get(target).standbyWindow)
            && writes.qualify(writeBaseline, () -> revokeQualification(sequence, window, target))) {
          qualifiedRecovery = operation;
          qualifiedRevision = writeBaseline;
        } else {
          revokeQualification(sequence, window, target);
        }
      }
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
      try {
        if (barrier && ("OWNER_CLOSED".equals(store.handoffPhase())
            || ("ACCEPTED".equals(store.handoffPhase()) && (!store.rejoinStarted(target) || abortedRejoinCompleted(target)))))
          writes.endRejoin();
      } finally { operationLock.unlock(); }
    }
  }

  private boolean abortedRejoinCompleted(String database) throws IOException {
    H2ActivationIntent.Snapshot record = store.target(database).intent.snapshot();
    return record.decision == H2ActivationIntent.Decision.ABORT && record.finished && record.allApplied;
  }

  private void requireRejoinMembers(Snapshot view, H2HandoffReceipt grant) throws IOException {
    Reply returning = view.databases.get(grant.source);
    Reply owner = view.databases.get(grant.target);
    if (view.databases.size() != 2 || returning == null || owner == null || !owner.localState.equals(state.getDispatcher().getLocal())
        || !grant.encode().equals(returning.handoffReceipt) || !grant.encode().equals(owner.handoffReceipt)
        || grant.owner.equals(MembershipSnapshot.memberId(returning.localState))
        || !("RELINQUISHED".equals(returning.handoffPhase) || "REJOIN_CONFIRMED".equals(returning.handoffPhase)
            || "STANDBY_CLOSED".equals(returning.handoffPhase)))
      throw new IOException("Returning H2 member, receipt or owner does not match");
  }

  @SuppressWarnings({"rawtypes","unchecked"})
  private Reply rejoinRequest(H2RecoveryCommand command, Snapshot view, Member peer) throws IOException {
    requireViews(view.stateView, view.lockView);
    Reply reply = (Reply) state.execute((net.sf.hajdbc.distributed.Command)command, peer);
    if (reply == null || reply.status != Status.DECIDED || !reply.matchesViews(peer, view.stateView, view.lockView)
        || !command.target.equals(reply.localDatabase) || !command.targetIdentity.equals(reply.targetIdentity)
        || !command.handoffReceipt.equals(reply.handoffReceipt) || reply.rejoinProof == null)
      throw new IOException("Missing or stale H2 rejoin acknowledgement");
    requireViews(view.stateView, view.lockView);
    return reply;
  }

  private void closeRejoin(H2HandoffReceipt grant, Snapshot view, H2ActivationIntent.Snapshot proof) throws Exception {
    if (cluster.getClusterHealth() == null || !cluster.getClusterHealth().isHost())
      throw new IOException("H2 rejoin owner changed before route closure");
    requireRejoinMembers(view, grant);
    H2HandoffFenceEvidence.requireConfirmed(grant.operation, grant.encode());
    Member peer = view.databases.get(grant.source).localState;
    // 固定此轮实际投票的两个成员。进程重启后可用原持久 COMMIT 续做，无须重发恢复 SQL。
    Reply owner = view.databases.get(grant.target);
    Operation vote = new Operation(grant.source, grant.sourceIdentity, grant.target, proof.epoch, proof.operation,
        0, owner.localState, owner.localLock, view.stateView, view.lockView, view.databases.keySet());
    Reply confirmed = rejoinRequest(H2RecoveryCommand.rejoin(H2RecoveryCommand.Action.CONFIRM_REJOIN,
        vote, grant.encode(), null, proof), view, peer);
    String decision = store.closeOwner(grant.sequence, grant.operation, confirmed.rejoinProof);
    Reply closed = rejoinRequest(H2RecoveryCommand.rejoin(H2RecoveryCommand.Action.CLOSE_REJOIN,
        vote, grant.encode(), decision, proof), view, peer);
    if (!"STANDBY_CLOSED".equals(closed.handoffPhase) || !confirmed.rejoinProof.equals(closed.rejoinProof))
      throw new IOException("H2 standby has not completed this rejoin");
    requireViews(view.stateView, view.lockView);
    if (!cluster.getClusterHealth().isHost()) throw new IOException("H2 rejoin owner no longer holds host role");
    participant.finishRejoiningOwner(grant, confirmed.rejoinProof, proof);
    writes.finishOwnerRejoin(store, grant.operation);
  }

  /** 状态通道启动后、恢复活动库和健康选主前调用；发现未决先安装本地写保护。 */
  public void discover() throws Exception {
    operationLock.lockInterruptibly();
    try {
      if (stopped) throw new IOException("H2 recovery coordinator is stopped");
      if (discoverLegacyPair(viewKey())) return;
      String returning = store.rejoiningTarget();
      if (writes != null && returning != null && store.rejoinStarted(returning) && !abortedRejoinCompleted(returning))
        writes.restoreRejoinBarrier();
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
  public boolean isLocalEligible() { return isEligible(store.getLocalDatabase()); }
  public boolean allowsOrdinaryElection() { return !stopped && store.allowsOrdinaryElection(); }
  public void onOrdinaryRole(boolean host) {
    if (!stopped && writes != null) writes.onOrdinaryRole(store, host);
  }
  public String getHandoffStatus() { return stopped ? "UNAVAILABLE" : store.handoffStatus(); }
  public H2HandoffWrites.ConnectionWrites connectionWrites() { return writes == null ? null : writes.connection(); }
  H2HandoffWrites handoffWrites() { return writes; }
  public boolean tracksHandoffWrites() { return writes != null; }
  public boolean requiresHandoffRouteStamp() {
    return store.handoffSequence() > 0 || !"IDLE".equals(store.handoffPhase());
  }
  /** 标识该数据库当前恢复代次，使迟到的摘库操作能与重新入群后的实例区分。 */
  public String getHandoffRouteStamp(String database) {
    if (writes == null && !requiresHandoffRouteStamp()) return null;
    try {
      H2RecoveryStore.Target target = store.target(database);
      H2ActivationIntent.Snapshot intent = target.intent.snapshot();
      return target.identity + ":" + intent.epoch + ":" + intent.operation;
    } catch (IOException failure) {
      throw new IllegalStateException("H2 route identity unavailable", failure);
    }
  }
  public void beforeUntrackedJdbcAccess() throws java.sql.SQLException {
    if (writes != null) writes.beforeUntrackedAccess(store);
  }
  /** Manager 的已识别初始化 DDL 必须在开窗前执行结束。 */
  public AutoCloseable beginStartupDdl() throws java.sql.SQLException {
    if (writes == null) throw new java.sql.SQLException("H2 handoff write tracker unavailable");
    return writes.beginStartupDdl(store);
  }
  private void revokeQualification(long sequence, String window, String target) throws IOException {
    store.revokeSource(sequence, window);
    // 即使前面的逐库策略给出了成功，也不能让已撤权的备库留在读路由里。
    // 写跟踪锁内只剔除路由；普通 deactivate 会回调监听器，可能与角色锁形成反向等待。
    cluster.getBalancer().remove(cluster.getDatabase(target));
  }

  public boolean allowsHandoffRoute(String database) { return store.allowsActivation(database); }

  private void checkHandoffEnabled() throws IOException {
    if (!handoffEnabled || stopped || !discovered || writes == null || usesLegacySync())
      throw new IOException("Planned handoff requires a running enabled two-member H2 cluster");
  }

  public void prepareHandoffStandby(long sequence, String operation) throws IOException {
    checkHandoffEnabled();
    writes.openWindow(store, sequence, operation, false);
  }

  public boolean isPreparedStandby(long sequence, String operation) {
    synchronized (store) {
      return !stopped && "STANDBY_PENDING".equals(store.handoffPhase())
          && sequence == store.handoffSequence() && operation != null && operation.equals(store.handoffOperation());
    }
  }

  public String relinquishedReceipt(long sequence, String operation) throws IOException {
    synchronized (store) {
      if (stopped || !"RELINQUISHED".equals(store.handoffPhase())) return null;
      H2HandoffReceipt receipt = store.handoffReceipt();
      if (receipt.sequence != sequence || !receipt.operation.equals(operation)) throw new IOException("Stale H2 handoff request");
      return receipt.encode();
    }
  }

  public void prepareHandoffSource(long sequence, String operation) throws IOException {
    checkHandoffEnabled();
    if (!operationLock.tryLock()) throw new IOException("H2 recovery is busy");
    try {
      boolean existing = sequence == store.handoffSequence() && operation != null && operation.equals(store.handoffOperation());
      writes.openWindow(store, sequence, operation, true);
      if (!existing) { qualifiedRevision = -1; qualifiedRecovery = null; }
    } finally { operationLock.unlock(); }
  }

  public String sealHandoff(long sequence, String operation) throws IOException {
    checkHandoffEnabled();
    if (!operationLock.tryLock()) throw new IOException("H2 recovery is busy");
    try {
      if (operation == null || sequence != store.handoffSequence() || !operation.equals(store.handoffOperation()))
        throw new IOException("H2 handoff window does not match");
      if ("RELINQUISHED".equals(store.handoffPhase())) return store.handoffReceipt().encode();
      Operation sync = qualifiedRecovery;
      if (sync == null || qualifiedRevision < 0) throw new IOException("Fresh two-member H2 synchronization required");
      requireViews(sync.stateView, sync.lockView);
      H2ActivationIntent.Snapshot proof = store.sourceRecovery(operation);
      if (proof.epoch != sync.epoch || !proof.operation.equals(sync.id)) throw new IOException("H2 recovery qualification changed");
      if (!cluster.getBalancer().contains(cluster.getDatabase(sync.target))
          || !cluster.getBalancer().contains(cluster.getDatabase(store.getLocalDatabase())))
        throw new IOException("H2 handoff requires both active write participants");
      H2HandoffReceipt receipt = H2HandoffReceipt.issue(cluster.getId(), store.getLocalDatabase(),
          store.target(store.getLocalDatabase()).identity, sync.target, sync.targetIdentity, sequence, operation, proof);
      writes.beginSourceDrain(store, operation, qualifiedRevision);
      if (!writes.trySeal(qualifiedRevision)) throw new IOException("H2 handoff is draining or qualification was revoked");
      requireViews(sync.stateView, sync.lockView);
      store.relinquish(receipt);
      return receipt.encode();
    } finally { operationLock.unlock(); }
  }

  public void cancelHandoffSource(long sequence, String operation) throws IOException {
    checkHandoffEnabled();
    if (!operationLock.tryLock()) throw new IOException("H2 recovery is busy");
    try {
      String local = store.getLocalDatabase();
      if (!cluster.getBalancer().contains(cluster.getDatabase(local)) || !isLocalEligible())
        throw new IOException("Local H2 source is not eligible to continue serving");
      if (!(cluster instanceof net.sf.hajdbc.sql.DatabaseClusterImpl)) throw new IOException("H2 source routing unavailable");
      writes.cancelSource(store, sequence, operation,
          () -> ((net.sf.hajdbc.sql.DatabaseClusterImpl<?, ?>) cluster).retainCancelledHandoffSource(operation, local));
      qualifiedRecovery = null;
      qualifiedRevision = -1;
    } finally { operationLock.unlock(); }
  }

  public String acceptHandoff(String encoded) throws IOException {
    checkHandoffEnabled();
    if (!operationLock.tryLock()) throw new IOException("H2 recovery is busy");
    try {
      H2HandoffReceipt receipt = H2HandoffReceipt.parse(encoded);
      H2HandoffFenceEvidence.requireConfirmed(receipt.operation, encoded);
      store.accept(receipt);
      return receipt.operation;
    } finally { operationLock.unlock(); }
  }

  /** 只确认已完成操作的原始交权凭据；不会重新接受、改变路由或写入恢复记录。 */
  public boolean confirmsPublishedReceipt(String operation, String encoded) throws IOException {
    if (!handoffEnabled || stopped || !discovered || operation == null || encoded == null) return false;
    synchronized (store) {
      String phase = store.handoffPhase();
      if (!("ACCEPTED".equals(phase) || "OWNER_CLOSING".equals(phase) || "OWNER_CLOSED".equals(phase))
          || !operation.equals(store.handoffOperation()) || !encoded.equals(store.durableReceipt())) return false;
      H2HandoffFenceEvidence.requireConfirmed(operation, encoded);
      return true;
    }
  }

  public boolean hasAcceptedLocalHandoff() {
    return !stopped && discovered && store.rejoiningTarget() != null;
  }

  public boolean isAcceptedLocalHandoff(String operation) {
    if (!hasAcceptedLocalHandoff() || operation == null || !operation.equals(store.handoffOperation())) return false;
    try {
      H2HandoffReceipt receipt = store.handoffReceipt();
      H2HandoffFenceEvidence.requireConfirmed(operation, receipt.encode());
      store.accept(receipt);
      return true;
    } catch (IOException failure) { return false; }
  }
  public void enableAcceptedHandoffWrites(String operation) throws IOException {
    checkHandoffEnabled();
    if (!isAcceptedLocalHandoff(operation) || cluster.getBalancer().size() != 1
        || !cluster.getBalancer().contains(cluster.getDatabase(store.getLocalDatabase())))
      throw new IOException("H2 handoff requires the accepted local database as its only route");
    writes.allowAcceptedLocalWrites(store, operation);
  }
  public boolean isApplying(String database) { return !stopped && store.allowsHandoffApply(database) && participant.isApplying(database); }
  public void stop() throws IOException { stopped = true; discovered = false; if (writes != null) writes.stop(); participant.stop(); }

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
    if (command.evidence != null && command.evidence.decision == H2ActivationIntent.Decision.COMMIT
        && "ACCEPTED".equals(store.handoffPhase()) && !store.getLocalDatabase().equals(command.target)
        && store.getLocalDatabase().equals(command.evidence.ownerDatabase)) {
      // 受限旧主 A 必须先确认已应用新恢复，才可在 B 上把 A 加回路由。
      // 后面的广播仍逐项核对双端，重复 APPLY 不重新执行恢复 SQL。
      Reply peer = expected.databases.get(command.target);
      if (peer == null) throw new IOException("Rejoining H2 target member is unavailable");
      @SuppressWarnings({"unchecked","rawtypes"})
      Reply applied = (Reply) state.execute((net.sf.hajdbc.distributed.Command)command, peer.localState);
      if (applied == null || applied.status != Status.DECIDED
          || !applied.matchesViews(peer.localState, expected.stateView, expected.lockView)
          || !command.target.equals(applied.localDatabase) || !command.targetIdentity.equals(applied.targetIdentity)
          || applied.intent == null || !applied.intent.finished
          || applied.intent.decision != H2ActivationIntent.Decision.COMMIT
          || applied.intent.epoch != command.evidence.epoch || !applied.intent.operation.equals(command.evidence.operation)
          || !applied.intent.digest.equals(command.evidence.digest)
          || applied.intent.restoredGeneration != command.evidence.restoredGeneration
          || (command.evidence.allApplied && !applied.intent.allApplied))
        throw new IOException("Rejoining H2 target has not applied the current recovery");
      requireViews(expected.stateView, expected.lockView);
    }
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
    private Session(H2RecoveryCoordinator<?, ?> owner, Operation operation, Snapshot prepared) {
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
      Reply result = owner.state.getSyncMgr().executeOnce(targetReply.localState,
          H2RecoveryCommand.restore(operation, digest, targetReply.inputPath));
      if (result == null || result.status != Status.RESTORED
          || !targetReply.localState.equals(result.localState) || !targetReply.localLock.equals(result.localLock))
        throw new IOException("H2 restore failed or its one-shot result is unknown");
      restored = result;
    }
  }
}
