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
  private static final int MAX_SORTED_ROWS = 1_000_000;
  private volatile boolean isolated;
  private String view;
  private Member member;
  private long epoch;
  private long hostGeneration;
  private boolean remote;
  private int samples;
  private long first;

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
    }
    if (samples == 0) first = now;
    if (samples < 3) samples++;
    return samples == 3 && now - first >= TimeUnit.SECONDS.toNanos(5);
  }

  static void warn(String id, Exception failure) {
    LOG.log(Level.WARN, "H2 route verification failed for {0}: {1}", id, failure.getClass().getName());
  }

  /** 同一备库在采样至独占之间的变化检测。会话编号加摘要，区别于旧的 32 字节数据指纹。 */
  static final int MARKER_SIZE = Integer.BYTES + 32;

  static byte[] standbyMarker(Connection connection, byte[] expected) throws SQLException {
    return standbyMarker(connection, expected, false);
  }

  static byte[] standbyMarker(Connection connection, byte[] expected, boolean disconnectOldSessions) throws SQLException {
    MessageDigest digest;
    try { digest = MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException e) { throw new SQLException(e); }
    try (Statement statement = connection.createStatement()) {
      statement.setQueryTimeout(60);
      requireQuietStandby(statement);
      // LAST_MODIFICATION 在重新开库时会重置，必须能看到原采样会话及其启动时间。
      String session = expected == null ? "SESSION_ID()" : Integer.toString(java.nio.ByteBuffer.wrap(expected).getInt());
      int id;
      try (ResultSet rows = statement.executeQuery("SELECT SESSION_ID, SESSION_START"
          + " FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID=" + session)) {
        if (!rows.next()) throw new SQLException("H2 standby session lost");
        id = rows.getInt(1);
        digest.update(rows.getString(2).getBytes(StandardCharsets.UTF_8));
      }
      if (disconnectOldSessions) disconnectStandbySessions(statement);
      try (ResultSet rows = statement.executeQuery("SELECT TABLE_SCHEMA, TABLE_NAME, LAST_MODIFICATION"
          + " FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_TYPE='BASE TABLE' AND TABLE_SCHEMA <> 'INFORMATION_SCHEMA'"
          + " ORDER BY TABLE_SCHEMA, TABLE_NAME")) {
        while (rows.next()) {
          for (int i = 1; i <= 3; i++) {
            String value = rows.getString(i);
            if (value == null) throw new SQLException("Missing H2 table modification marker");
            digest.update(value.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
          }
        }
      }
      // 结构和序列变化不一定更新表的计数。NODATA 不导出业务行。
      try (ResultSet rows = statement.executeQuery("SCRIPT NODATA NOPASSWORDS NOSETTINGS")) {
        while (rows.next()) digest.update(rows.getString(1).getBytes(StandardCharsets.UTF_8));
      }
      return java.nio.ByteBuffer.allocate(MARKER_SIZE).putInt(id).put(digest.digest()).array();
    }
  }

  // EXCLUSIVE 1 下排队的写不一定出现在 EXECUTING_STATEMENT 中。保持原独占，清库前驱逐旧会话。
  static void disconnectStandbySessions(Statement statement) throws SQLException {
    statement.execute("SET EXCLUSIVE 2");
    try (ResultSet rows = statement.executeQuery("SELECT 1 FROM INFORMATION_SCHEMA.SESSIONS WHERE SESSION_ID <> SESSION_ID()"
        + " UNION ALL SELECT 1 FROM INFORMATION_SCHEMA.IN_DOUBT")) {
      if (rows.next()) throw new SQLException("H2 standby still has sessions or prepared transactions");
    }
  }

  /** EXCLUSIVE 1 不等待已进入执行的语句。首次写行之前和 PREPARED 状态均可能没有未提交标志。 */
  static void requireQuietStandby(Statement statement) throws SQLException {
    try (ResultSet rows = statement.executeQuery("SELECT 1 FROM INFORMATION_SCHEMA.SESSIONS"
        + " WHERE SESSION_ID <> SESSION_ID() AND (EXECUTING_STATEMENT IS NOT NULL OR CONTAINS_UNCOMMITTED)"
        + " UNION ALL SELECT 1 FROM INFORMATION_SCHEMA.IN_DOUBT")) {
      if (rows.next()) throw new SQLException("H2 standby has pending statements or transactions");
    }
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
    // 小表保留原有排序规则。超出内存排序上限时，改为按脚本原序计算整段指纹。
    // 行序不同可能触发受保护同步，但不能截断、去重或把未读完的数据判为相同。
    java.util.List<byte[]> inserts = new java.util.ArrayList<>();
    boolean streaming = false;
    boolean table = false;
    while (x.next()) {
      String sql = x.getString(1);
      byte[] row = line.digest(sql.getBytes(StandardCharsets.UTF_8));
      if (sql.startsWith("INSERT INTO ")) {
        if (inserts.size() == MAX_SORTED_ROWS) {
          for (byte[] pending : inserts) digest.update(pending);
          inserts.clear();
          streaming = true;
        }
        if (streaming) digest.update(row);
        else inserts.add(row);
      } else {
        flush(inserts, digest);
        streaming = false;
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
