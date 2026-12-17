package net.sf.hajdbc.state.health;

import java.io.Serializable;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

import net.sf.hajdbc.state.distributed.NodeState;

public class NodeHealth implements Serializable {
  private static final long serialVersionUID = 1L;

  private NodeState state = NodeState.offline;
  private final Set<String> activeDBs = new CopyOnWriteArraySet<>();
  private volatile long local;
  private volatile long arbiter;
  private volatile boolean lastOnlyHost = false;
  // 旧成员未发送该可选字段时维持原候选语义；新恢复协议在混合版本上拒绝开始破坏性恢复。
  private Boolean recoveryEligible;
  // 旧版本未发送此字段时为 null，不能据此判断目标已停用。
  private Boolean localDatabaseActive;
  public Boolean getLocalDatabaseActive() { return localDatabaseActive; }
  public void setLocalDatabaseActive(boolean active) { localDatabaseActive = active; }
  public boolean reportsRecoveryEligibility() { return recoveryEligible != null; }
  public boolean isRecoveryEligible() { return !Boolean.FALSE.equals(recoveryEligible); }
  public void setRecoveryEligible(boolean eligible) { recoveryEligible = eligible; }

  public Set<String> getActiveDBs() {
    return activeDBs;
  }

  public NodeState getState() {
    return state;
  }

  public void setState(NodeState state) {
    this.state = state;
  }

  public boolean isValidArbiter() {
    return arbiter>0;
  }

  public boolean isValidLocal() {
    return isValidArbiter()&&(local>=arbiter);
  }

  public boolean isEmpty() {
    return local==0&&arbiter==0;
  }

  public long getLocal() {
    return local;
  }

  public void setLocal(long local) {
    this.local = local;
  }

  public long getArbiter() {
    return arbiter;
  }

  public void setArbiter(long arbiter) {
    this.arbiter = arbiter;
  }

  public boolean isLastOnlyHost() {
    return lastOnlyHost;
  }

  public void setLastOnlyHost(boolean lastOnlyHost) {
    this.lastOnlyHost = lastOnlyHost;
  }
}
