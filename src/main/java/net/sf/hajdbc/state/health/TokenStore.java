package net.sf.hajdbc.state.health;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/** 本地进度和单主标记同读同写。文件任务超时后，迟到的任务仍须串行检查磁盘进度。 */
public class TokenStore {
  static final Logger LOG = LoggerFactory.getLogger(TokenStore.class);
  public static final String ONLYHOST_TRUE = "1";
  public static final String ONLYHOST_FALSE = "0";
  public static final String NEWLINE = "\n";
  static final TimeoutUtil timeoutUtil = new TimeoutUtil("TokenStore");

  protected volatile Path path;
  private boolean local;
  private final Object publishLock = new Object();
  private boolean retired;

  // shutdown 不会等待超时的文件任务。只在最后的原子替换处与停止互斥。
  void retire() {
    synchronized (publishLock) { retired = true; }
  }
  private volatile Snapshot last = new Snapshot(0, false);

  static final class Snapshot {
    final long token;
    final boolean onlyHost;

    Snapshot(long token, boolean onlyHost) {
      this.token = token;
      this.onlyHost = onlyHost;
    }

    byte[] bytes() {
      return (token + NEWLINE + (onlyHost ? ONLYHOST_TRUE : ONLYHOST_FALSE) + NEWLINE)
          .getBytes(StandardCharsets.US_ASCII);
    }
  }

  public TokenStore(Path path) {
    this(path, false);
  }

  public TokenStore(Path path, boolean local) {
    this.local = local;
    setPath(path);
  }

  /** 保留旧版首次创建空文件的约定，不在文件任务内嵌套提交另一个任务。 */
  public void setPath(Path path) {
    this.path = path;
    timeoutUtil.call(() -> {
      Path parent = path.getParent();
      if (parent != null && (local || path.toString().startsWith(MountPathHolder.H.getMountPath())))
        Files.createDirectories(parent);
      if (!Files.exists(path)) path.toFile().createNewFile();
      return null;
    });
  }

  public Path getPath() { return path; }
  public void setLocal(boolean local) { this.local = local; }
  public boolean isLocal() { return local; }

  public boolean exists() {
    return timeoutUtil.call(() -> Files.exists(path), false);
  }

  /** 共享仲裁须两行完整。旧本地文件可只有进度，首次创建可为空。 */
  static Snapshot read(Path file, boolean strict) throws IOException {
    List<String> lines = Files.readAllLines(file, StandardCharsets.US_ASCII);
    if (!strict && lines.isEmpty()) return new Snapshot(0, false);
    if (lines.size() != 2 && (strict || lines.size() != 1)) throw new IllegalArgumentException("Incomplete token");
    String flag = lines.size() == 2 ? lines.get(1) : ONLYHOST_FALSE;
    if (!ONLYHOST_TRUE.equals(flag) && !ONLYHOST_FALSE.equals(flag)) throw new IllegalArgumentException("Invalid host flag");
    long token = Long.parseLong(lines.get(0));
    if (token < 0) throw new IllegalArgumentException("Negative token");
    return new Snapshot(token, ONLYHOST_TRUE.equals(flag));
  }

  /** 只有成功读到的本轮进度可用于选主或递增。 */
  Snapshot current() {
    return timeoutUtil.call(() -> change(null, null, false));
  }

  private synchronized Snapshot change(Long next, Boolean onlyHost, boolean force) throws IOException {
    Path file = path;
    Snapshot disk = read(file, false);
    if (local && disk.token < last.token) throw new IOException("Local token regressed");
    long value = next == null || (local && next < disk.token) ? disk.token : next;
    boolean flag = onlyHost == null ? disk.onlyHost : onlyHost;
    if (force || value != disk.token || flag != disk.onlyHost) {
      Snapshot updated = new Snapshot(value, flag);
      if (Thread.currentThread().isInterrupted()) return null;
      if (local) {
        // 超时/写入失败不能把原文件截断为零，临时文件与本地 token 同目录。
        Path temp = Files.createTempFile(file.toAbsolutePath().getParent(), ".ha-token-", ".tmp");
        try {
          Files.write(temp, updated.bytes());
          synchronized (publishLock) {
            if (retired || Thread.currentThread().isInterrupted()) return null;
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
          }
        } finally {
          Files.deleteIfExists(temp);
        }
      } else {
        Files.write(file, updated.bytes());
      }
      disk = updated;
    }
    last = disk;
    return disk;
  }

  public boolean isOnlyHost() {
    Snapshot snapshot = current();
    return snapshot != null && snapshot.onlyHost;
  }

  public void setOnlyHost(boolean onlyHost) {
    timeoutUtil.call(() -> change(null, onlyHost, false));
  }

  /** 升主前必须确认原子替换成功，超时或文件不可读时不能发布主角色。 */
  boolean confirmOnlyHost() {
    Snapshot saved = timeoutUtil.call(() -> change(null, true, false));
    return saved != null && saved.onlyHost;
  }

  public void update(long token) {
    advance(token);
  }

  boolean advance(long token) {
    Snapshot result = timeoutUtil.call(() -> change(token, null, false));
    return result != null && result.token == token;
  }

  public long getToken() {
    Snapshot snapshot = current();
    return snapshot != null ? snapshot.token : last.token;
  }

  public void save() {
    timeoutUtil.call(() -> change(null, null, true));
  }
}
