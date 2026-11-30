package net.sf.hajdbc.dialect.h2;

import java.sql.SQLException;
import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.SortedMap;
import java.util.concurrent.atomic.AtomicBoolean;
import net.sf.hajdbc.Database;
import net.sf.hajdbc.invocation.InvocationStrategy;
import net.sf.hajdbc.invocation.Invoker;
import net.sf.hajdbc.invocation.PhysicalInvocationScope;
import net.sf.hajdbc.sql.ProxyFactory;

/** 双机交接时记录写调用及跨语句事务，不持有业务连接引用。 */
public final class H2HandoffWrites {
  private final Set<String> required;
  private int activeCalls;
  private int startupDdlCalls;
  private int transactions;
  private long failureRevision;
  private boolean draining;
  private boolean sealed;
  private boolean rejoining;
  private boolean stopped;
  private String singleWriter;
  private boolean escapedHandle;
  private Revocation revocation;

  interface Revocation { void revoke() throws IOException; }

  H2HandoffWrites(Set<String> databases) { required = new HashSet<>(databases); }

  static H2HandoffWrites forStore(H2RecoveryStore store, boolean enabled) {
    String phase = store.handoffPhase();
    boolean fenced = store.isSourceDraining() || "STANDBY_PENDING".equals(phase)
        || "STANDBY_REVOKED".equals(phase) || "ACCEPTED".equals(phase) || "OWNER_CLOSING".equals(phase);
    if (!fenced && (!enabled || store.databases().size() != 2)) return null;
    H2HandoffWrites tracker = new H2HandoffWrites(store.databases());
    // 重启丢失了原进程的事务与逐库写结果，不能继续以原资格签发交权。
    tracker.sealed = fenced;
    return tracker;
  }

  synchronized long revision() { return failureRevision; }

  /** 交接已关窗的旧主随普通 HA 角色开闭本机写入口。重启仍从封写开始。 */
  synchronized void onOrdinaryRole(H2RecoveryStore store, boolean host) {
    if ("STANDBY_CLOSED".equals(store.handoffPhase())) sealed = !host;
  }

  synchronized void openWindow(H2RecoveryStore store, long sequence, String operation, boolean source) throws IOException {
    if (escapedHandle) throw new IOException("H2 native JDBC access prevents a verifiable handoff in this process");
    if (startupDdlCalls != 0 || transactions != 0) throw new IOException("H2 has outstanding DDL or local transactions");
    if (source) {
      store.armSource(sequence, operation);
    } else {
      if (activeCalls != 0) throw new IOException("H2 standby has outstanding local JDBC writes");
      // 本机 HA 代理入口与开窗共用锁。A 的物理双写和恢复 SQL 由 H2 执行，不经过 B 代理。
      try {
        store.armStandby(sequence, operation);
        sealed = true;
      } finally {
        if ("UNCERTAIN".equals(store.handoffPhase())) sealed = true;
      }
    }
  }

  /** H2 DDL 可能隐式提交。仅在交接窗口之外准入，同步登记至 prepare 或 executeUpdate 完全返回。 */
  synchronized AutoCloseable beginStartupDdl(H2RecoveryStore store) throws SQLException {
    String phase = store.handoffPhase();
    if (stopped || draining || sealed || rejoining
        || !("IDLE".equals(phase) || "OWNER_CLOSED".equals(phase) || "STANDBY_CLOSED".equals(phase)))
      throw new SQLException("Startup DDL unavailable during H2 planned handoff");
    AutoCloseable end = () -> { synchronized (H2HandoffWrites.this) { startupDdlCalls--; } };
    startupDdlCalls++;
    return end;
  }

  /** 仅供角色发布链在核准外部隔离、单本地路由并成功发布本轮 host 后调用。 */
  synchronized void allowAcceptedLocalWrites(H2RecoveryStore store, String operation) throws IOException {
    synchronized (store) {
      if (!"ACCEPTED".equals(store.handoffPhase()) || operation == null || !operation.equals(store.handoffOperation()))
        throw new IOException("No matching accepted H2 handoff for local writes");
      draining = false;
      sealed = false;
      singleWriter = store.getLocalDatabase();
    }
  }

  synchronized void beforeUntrackedAccess(H2RecoveryStore store) throws SQLException {
    if (draining || sealed || !"IDLE".equals(store.handoffPhase()))
      throw new SQLException("Untracked JDBC access is unavailable during H2 planned handoff");
    escapedHandle = true;
  }

  /** 不在持有恢复写锁时等待旧事务。由健康轮在事务自然结束后再尝试。 */
  synchronized boolean beginRejoin() {
    if (stopped || sealed || draining || escapedHandle || activeCalls != 0 || transactions != 0) return false;
    rejoining = true;
    return true;
  }

  synchronized void endRejoin() {
    rejoining = false;
    notifyAll();
  }

  /** 启动发现已决定但尚未完成的重入时，在注册任何业务路由之前恢复屏障。 */
  synchronized void restoreRejoinBarrier() { rejoining = true; }

  /** 仅在 B 持久完成关窗、双端路由均已核对后解除重启时恢复的写屏障。 */
  synchronized void finishOwnerRejoin(H2RecoveryStore store, String operation) throws IOException {
    if (!"OWNER_CLOSED".equals(store.handoffPhase()) || operation == null || !operation.equals(store.handoffOperation()))
      throw new IOException("H2 owner rejoin is not complete");
    singleWriter = null;
    sealed = false;
    draining = false;
    endRejoin();
  }

  synchronized void stop() {
    stopped = true;
    notifyAll();
  }

  synchronized long recoveryBaseline() {
    // 两端已持恢复写锁，等待锁的自动提交调用可在恢复后执行；其失败仍推进 revision。
    // 显式事务可能包含上一个锁周期中的写入，不能跨恢复作为双写资格。
    return transactions == 0 && !draining && !sealed ? failureRevision : -1;
  }

  synchronized boolean qualify(long baseline, Revocation onFailure) {
    if (baseline < 0 || baseline == Long.MAX_VALUE || baseline != failureRevision || draining || sealed) return false;
    revocation = onFailure;
    return true;
  }

  /** 由持久封写决定的持有者调用。关闭新写入口，已有显式事务仍可提交或回滚。 */
  synchronized boolean beginDrain(long qualifiedRevision) {
    if (sealed || failureRevision == Long.MAX_VALUE || failureRevision != qualifiedRevision) return false;
    draining = true;
    return true;
  }

  synchronized void beginSourceDrain(H2RecoveryStore store, String operation, long qualifiedRevision) throws IOException {
    if (!beginDrain(qualifiedRevision)) throw new IOException("H2 write qualification has expired");
    // 持锁直至刷盘；结果不确定时也不重新放行新写入。
    try {
      store.beginSourceDrain(operation);
    } catch (IOException | RuntimeException | Error failure) {
      failureRevision = Long.MAX_VALUE;
      throw failure;
    }
  }

  synchronized boolean trySeal(long qualifiedRevision) {
    if (!draining || sealed || activeCalls != 0 || transactions != 0 || failureRevision == Long.MAX_VALUE
        || failureRevision != qualifiedRevision) return false;
    sealed = true;
    return true;
  }

  /** 持久撤销和摘除备库都成功后，才向新调用重新开放 A 的本地写。 */
  synchronized void cancelSource(H2RecoveryStore store, long sequence, String operation, Runnable isolatePeer) throws IOException {
    try {
      store.revokeSource(sequence, operation);
    } finally {
      if ("UNCERTAIN".equals(store.handoffPhase())) sealed = true;
    }
    sealed = true;
    isolatePeer.run();
    revocation = null;
    draining = false;
    sealed = false;
  }

  private void uncertain() throws IOException {
    if (failureRevision != Long.MAX_VALUE) failureRevision++;
    if (revocation != null) {
      try {
        revocation.revoke();
        revocation = null;
      } catch (IOException | RuntimeException | Error failure) {
        sealed = true;
        throw failure;
      }
    }
  }

  public ConnectionWrites connection() { return new ConnectionWrites(); }

  public interface Finish<D, R, V, E extends Exception> {
    V finish(InvocationStrategy original, SortedMap<D, R> results) throws E;
  }

  /** 结果比对可能剔除不一致的副本；登记必须覆盖比对及事务完成通知。 */
  public abstract static class TrackedStrategy implements InvocationStrategy {
    public abstract <Z, D extends Database<Z>, T, R, V, E extends Exception> V invokeAndFinish(
        ProxyFactory<Z, D, T, E> factory, Invoker<Z, D, T, R, E> invoker,
        Finish<D, R, V, E> finish) throws E;

    @Override public final <Z, D extends Database<Z>, T, R, E extends Exception> SortedMap<D, R> invoke(
        ProxyFactory<Z, D, T, E> factory, Invoker<Z, D, T, R, E> invoker) throws E {
      return invokeAndFinish(factory, invoker, (original, results) -> results);
    }
  }

  public final class ConnectionWrites {
    private boolean openTransaction;
    private boolean singleOwnerTransaction;

    public InvocationStrategy track(InvocationStrategy delegate, boolean manualWrite, boolean terminal) {
      return new TrackedStrategy() {
        @Override public <Z, D extends Database<Z>, T, R, V, E extends Exception> V invokeAndFinish(
            ProxyFactory<Z, D, T, E> factory, Invoker<Z, D, T, R, E> invoker,
            Finish<D, R, V, E> finish) throws E {
          synchronized (H2HandoffWrites.this) {
            while (rejoining && !stopped) {
              try { H2HandoffWrites.this.wait(); }
              catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw factory.getExceptionFactory().createException(new SQLException("Interrupted waiting for H2 standby rejoin", interrupted));
              }
            }
            if (stopped || sealed || (draining && !(terminal && openTransaction))) {
              throw factory.getExceptionFactory().createException(new SQLException("H2 write authority is closing or sealed"));
            }
            activeCalls++;
            if (manualWrite && !openTransaction) {
              openTransaction = true;
              singleOwnerTransaction = singleWriter != null;
              transactions++;
            }
          }
          boolean complete = false;
          boolean ownerOnly = false;
          try {
            Set<String> completed = Collections.synchronizedSet(new HashSet<String>());
            final String owner = singleWriter;
            AtomicBoolean onlyOwnerAttempted = owner == null ? null : new AtomicBoolean(true);
            SortedMap<D, R> result;
            try (PhysicalInvocationScope ignored = PhysicalInvocationScope.open()) {
              result = delegate.invoke(factory, (database, object) -> {
                if (onlyOwnerAttempted != null && !owner.equals(database.getId())) onlyOwnerAttempted.set(false);
                R value = invoker.invoke(database, object);
                completed.add(database.getId());
                return value;
              });
            }
            V value = finish.finish(delegate, result);
            complete = required.equals(completed) && result.size() == required.size();
            ownerOnly = onlyOwnerAttempted != null && onlyOwnerAttempted.get() && completed.size() == 1 && completed.contains(owner)
                && result.size() == 1 && owner.equals(result.firstKey().getId());
            return value;
          } finally {
            synchronized (H2HandoffWrites.this) {
              activeCalls--;
              if (!complete) {
                try { uncertain(); }
                catch (IOException failure) { throw factory.getExceptionFactory().createException(failure); }
              }
              if (!ownerOnly) singleOwnerTransaction = false;
              if (terminal && (complete || singleOwnerTransaction) && openTransaction) {
                openTransaction = false;
                transactions--;
              }
            }
          }
        }
      };
    }

    public void close() {
      synchronized (H2HandoffWrites.this) {
        if (openTransaction) {
          try { uncertain(); }
          catch (IOException failure) { throw new IllegalStateException("Failed to revoke H2 handoff qualification", failure); }
          openTransaction = false;
          transactions--;
        }
      }
    }
  }
}
