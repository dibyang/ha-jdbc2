package net.sf.hajdbc.dialect.h2;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import net.sf.hajdbc.Database;
import net.sf.hajdbc.codec.Decoder;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.logging.Level;
import net.sf.hajdbc.logging.Logger;
import net.sf.hajdbc.logging.LoggerFactory;
import net.sf.hajdbc.state.distributed.NodeState;
import net.sf.hajdbc.state.health.NodeHealth;

/** 双机只有一个远端目标。由恢复协调器串行调用，采样中断不能取消已建立的隔离。 */
final class H2RouteCheck {
  private static final Logger LOG = LoggerFactory.getLogger(H2RouteCheck.class);
  private volatile boolean isolated;
  private String view;
  private Member member;
  private long epoch;
  private long hostGeneration;
  private boolean remote;
  private int samples;
  private long first;
  private boolean rejected;

  boolean isolated() { return isolated; }
  void isolate() { isolated = true; }
  void clear() { isolated = false; resetSamples(); }
  void resetSamples() { samples = 0; }

  static boolean isStandby(NodeHealth peer) {
    return peer != null && (peer.getState() == NodeState.ready || peer.getState() == NodeState.backup);
  }

  /** 同一视图、恢复代次和目标状态连续三轮，至少跨过一次恢复核对周期。 */
  boolean confirm(String current, long host, Member peer, long generation, boolean active, long now) {
    if (!current.equals(view) || hostGeneration != host || !peer.equals(member) || generation != epoch || active != remote) {
      hostGeneration = host;
      view = current;
      member = peer;
      epoch = generation;
      remote = active;
      samples = 0;
      rejected = false;
    }
    if (rejected) return false;
    if (samples == 0) first = now;
    if (samples < 3) samples++;
    return samples == 3 && now - first >= TimeUnit.SECONDS.toNanos(5);
  }

  static void baseline(String id, String status) {
    LOG.log(Level.INFO, "H2 removal baseline for {0}: {1}", id, status);
  }

  void reject(String id) {
    rejected = true;
    LOG.log(Level.WARN, "H2 data differs; keep database isolated without automatic overwrite: {0}", id);
  }

  static void warn(String id, Exception failure) {
    LOG.log(Level.WARN, "H2 route verification failed for {0}: {1}", id, failure.getClass().getName());
  }

  /** 按固定长度的逐行摘要比较结构和数据，不保留脚本。空库不能提供接管基线。 */
  static <Z> byte[] fingerprint(Database<Z> db, Decoder decoder) throws SQLException {
    try (Connection connection = db.connect(db.getConnectionSource(), db.decodePassword(decoder))) {
      return fingerprint(connection);
    }
  }

  static byte[] fingerprint(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      // 与恢复语句使用同一超时，限制数据库端全量 SCRIPT 的执行时间。
      statement.setQueryTimeout(60);
      try (ResultSet rows = statement.executeQuery("SCRIPT SIMPLE NOPASSWORDS")) {
        return digestRows(rows);
      }
    }
  }

  private static byte[] digestRows(ResultSet x) throws SQLException {
    MessageDigest digest, line;
    try {
      digest = MessageDigest.getInstance("SHA-256");
      line = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) { throw new SQLException(e); }
    // 无主键表的物理行序可能不同。仅排序连续的插入行摘要，不去重，不改变 DDL 顺序。
    java.util.List<byte[]> inserts = new java.util.ArrayList<>();
    boolean table = false;
    while (x.next()) {
      String sql = x.getString(1);
      byte[] row = line.digest(sql.getBytes(StandardCharsets.UTF_8));
      if (sql.startsWith("INSERT INTO ")) {
        if (inserts.size() >= 1000000) throw new SQLException("H2 comparison exceeds row limit");
        inserts.add(row);
      } else {
        flush(inserts, digest);
        digest.update(row);
      }
      if (sql.startsWith("CREATE CACHED TABLE ") || sql.startsWith("CREATE MEMORY TABLE ")) table = true;
    }
    if (!table) throw new SQLException("Missing H2 table baseline");
    flush(inserts, digest);
    return digest.digest();
  }

  private static void flush(java.util.List<byte[]> inserts, MessageDigest digest) {
    if (inserts.isEmpty()) return;
    inserts.sort((x, y) -> {
      for (int i = 0; i < x.length; i++) if (x[i] != y[i]) return x[i] - y[i];
      return 0;
    });
    for (byte[] row : inserts) digest.update(row);
    inserts.clear();
  }
}
