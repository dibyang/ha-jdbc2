package net.sf.hajdbc.state.health;


import net.sf.hajdbc.state.health.observer.Observer;
import net.sf.hajdbc.util.HaJdbcPaths;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

public class Arbiter {
  private final LocalTokenStore local;
  private TokenStore arbiter;
  private final Observer observer = new Observer();
  private final ArbiterConfig config = new ArbiterConfig();
  //private final String clusterId;
  private final String tokenName;


  public Arbiter(String clusterId) {
    //this.clusterId = clusterId;
    tokenName = clusterId+".token";
    local = new LocalTokenStore(tokenName);
  }


  private Path getArbiterPath() {
    return Paths.get(config.getArbiterPath(),tokenName);
  }


  public LocalTokenStore getLocalTokenStore() {
    return local;
  }

  public TokenStore getArbiter() {
    return storeAt(getArbiterPath());
  }

  public void setLocalIp(String local) {
    config.setLocalIp(local);
  }

  public void setIps(List<String> ips){
    config.setIps(ips);
  }

  private synchronized TokenStore storeAt(Path path) {
    if (arbiter == null || !arbiter.getPath().equals(path)) arbiter = new TokenStore(path);
    return arbiter;
  }

  public void update(long token){
    local.update(token);
    getArbiter().update(token);
  }

  private Path mountedToken() throws java.io.IOException {
    Path mount = MountPathHolder.findLeoFs(HaJdbcPaths.mountsFile());
    return mount == null ? null : mount.resolve(".sconf").resolve(tokenName);
  }

  /** 双机只采信本轮共享文件。-1 既不是有效仲裁，也不能被误认作新建空库的 0。 */
  long sharedToken() {
    return TokenStore.timeoutUtil.call(() -> {
      Path path = mountedToken();
      if (path == null) return -1L;
      long value = TokenStore.read(path, true).token;
      return path.equals(mountedToken()) ? value : -1L;
    }, -1L);
  }

  private final java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean(true);

  /** 先写本地，再发布实际已落盘的主机进度。 */
  boolean updateShared(long token) {
    if (!local.advance(token)) return false;
    pending.set(true);
    return true;
  }

  /** 复用主机健康轮；挂载或读取暂时失败不消耗补写机会。 */
  void retryShared(java.util.function.BooleanSupplier host) {
    if (!pending.compareAndSet(true, false)) return;
    TokenStore.Snapshot current = local.current();
    if (current == null || (current.token > 0 && !TokenStore.timeoutUtil.call(() -> publish(current.token, host), false)))
      pending.set(true);
  }

  private synchronized boolean publish(long token, java.util.function.BooleanSupplier host) throws java.io.IOException {
    Path file = mountedToken();
    if (file == null) return false;
    try {
      if (TokenStore.read(file, true).token >= token) return true;
    } catch (java.nio.file.NoSuchFileException missing) {
      Files.createDirectories(file.getParent());
    } catch (IllegalArgumentException incomplete) {
      // 无效记录不能参与选主，允许已当选的主机修复。
    }
    if (Thread.currentThread().isInterrupted() || !file.equals(mountedToken()) || !host.getAsBoolean()) return false;
    Files.write(file, new TokenStore.Snapshot(token, false).bytes());
    return true;
  }

  public boolean existsArbiter(){
    return getArbiter().exists();
  }

  /**
   * Return observable or not
   * @param needDown 是否是下线检测，false表示上线检测
   * @return observable or not
   */
  public boolean isObservable(boolean needDown){
    if(observer.isObservable(needDown, config.getLocalIp(), config.getIps())){
      return true;
    }
    return false;
  }

  public List<String> getIps() {
    return config.getIps();
  }

}
