package net.sf.hajdbc.dialect.h2;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** 两个独立 JVM、真实状态/锁 TCP_NIO2 通道、真实 H2 文件库；不替代完整业务集群选举验收。 */
public class H2RecoveryJGroupsProcessTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();
  private final List<Node> processes = new ArrayList<>();
  private String[] ports;
  private int sequence;
  private org.h2.tools.Server server;

  @After public void cleanup() throws Exception {
    Throwable failure = null;
    for (Node node : processes) {
      try {
        try { node.writer.close(); } catch (Exception ignored) { }
        if (!node.process.waitFor(3, TimeUnit.SECONDS)) node.process.destroy();
        if (!node.process.waitFor(3, TimeUnit.SECONDS)) node.process.destroyForcibly();
        assertTrue("Test child JVM leaked: " + node.log, node.process.waitFor(5, TimeUnit.SECONDS));
        Path evidence = java.nio.file.Paths.get("build", "reports", "h2-jgroups-process"); Files.createDirectories(evidence);
        Files.copy(node.log, evidence.resolve(node.log.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      } catch (Exception | AssertionError cleanup) {
        if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
      }
    }
    if (server != null) server.stop();
    if (failure instanceof Exception) throw (Exception) failure;
    if (failure instanceof AssertionError) throw (AssertionError) failure;
  }

  @Test(timeout = 180000) public void realChannelsRestoreAndRestartCannotReopenAFailedTarget() throws Exception {
    ports = freePorts(6);
    // JDBC 服务与恢复客户端分离，真实覆盖客户端崩溃而 H2 服务仍运行的部署。
    server = org.h2.tools.Server.createTcpServer("-tcpPort", "0", "-ifNotExists").start();
    ports[4] = ports[5] = Integer.toString(server.getPort());
    Node source = start("source"), target = start("target");
    awaitMembers(source); awaitMembers(target);
    assertEquals("OK", command(source, "DISCOVER")); assertEquals("OK", command(target, "DISCOVER"));
    assertEquals("ERROR:IOException:H2 target is not empty", command(source, "SYNC"));
    assertEquals("OK", command(target, "EMPTY_FIXTURE"));
    assertEquals("OK", command(source, "SYNC")); assertRows(42);
    assertTrue(command(source, "STATUS").contains("eligible=true"));
    assertTrue(command(target, "STATUS").contains("eligible=true"));
    assertTrue(command(source, "FAIL_IMPORT").startsWith("ERROR:"));
    assertTrue(command(target, "STATUS").contains("eligible=false"));
    // 真正结束目标 JVM，再用同一文件与恢复目录启动；不重置代次或基线。
    target.process.destroyForcibly(); assertTrue(target.process.waitFor(8, TimeUnit.SECONDS));
    Node restarted = start("target"); awaitMembers(restarted); awaitMembers(source);
    assertEquals("OK", command(restarted, "DISCOVER"));
    assertTrue(command(restarted, "STATUS").contains("eligible=false"));
    assertEquals("OK", command(source, "DISCOVER"));
    // 在失败残留上插入独立数据，即使恢复日志、操作号和源库均未改变也必须拒绝清库。
    try (Connection connection = DriverManager.getConnection(
        H2RecoveryProcessHelper.url(temporary.getRoot().toPath(), "target", ports[5]), "sa", "");
        java.sql.Statement statement = connection.createStatement()) {
      statement.executeUpdate("INSERT INTO BUSINESS_DATA VALUES(99)");
      assertEquals("ERROR:IOException:H2 target differs from the source", command(source, "SYNC"));
      assertTrue(command(restarted, "ROWS").contains("99,"));
      assertTrue(command(restarted, "STATUS").contains("eligible=false"));
      assertEquals(1, statement.executeUpdate("DELETE FROM BUSINESS_DATA WHERE ID=99"));
    }
    assertEquals("OK", command(source, "SYNC")); assertRows(42);
    assertTrue(command(restarted, "STATUS").contains("eligible=true"));
    assertEquals("OK", command(source, "STOP")); assertEquals("OK", command(restarted, "STOP"));
    assertTrue(source.process.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, source.process.exitValue());
    assertTrue(restarted.process.waitFor(10, TimeUnit.SECONDS)); assertEquals(0, restarted.process.exitValue());
  }

  @Test(timeout = 180000) public void mixedPendingAndCommittedHistoryCanRestartBothRealChannelsAndRepairAutomatically() throws Exception {
    ports = freePorts(6);
    server = org.h2.tools.Server.createTcpServer("-tcpPort", "0", "-ifNotExists").start();
    ports[4] = ports[5] = Integer.toString(server.getPort());
    Node source = start("source"), target = start("target");
    awaitMembers(source); awaitMembers(target);
    assertEquals("OK", command(source, "DISCOVER")); assertEquals("OK", command(target, "DISCOVER"));
    assertEquals("OK", command(target, "EMPTY_FIXTURE"));
    assertEquals("OK", command(source, "SYNC")); assertRows(42);
    stopNormally(source); stopNormally(target);
    // 仅在两个测试进程均退出后，使用正式持久 API 构造旧发起者遗留的 PENDING。
    // 排序靠前的 source 是 PENDING，排序靠后的 target 保留刚才真实同步的 COMMIT。
    installMixedHistory(source); installMixedHistory(target);
    Node restartedSource = start("source"), restartedTarget = start("target");
    awaitMembers(restartedSource); awaitMembers(restartedTarget);
    assertTrue(command(restartedSource, "STATUS").contains("sourceEligible=false"));
    assertTrue(command(restartedTarget, "STATUS").contains("sourceEligible=false"));
    assertEquals("OK", command(restartedSource, "DISCOVER"));
    assertEquals("OK", command(restartedTarget, "DISCOVER"));
    assertTrue(command(restartedSource, "STATUS").contains("sourceEligible=false"));
    assertEquals("OK", command(restartedTarget, "SYNC_SOURCE"));
    assertTrue(command(restartedSource, "STATUS").contains("sourceEligible=true"));
    assertTrue(command(restartedTarget, "STATUS").contains("sourceEligible=true"));
    assertEquals("42,", command(restartedSource, "ROWS"));
    assertEquals("42,", command(restartedTarget, "ROWS"));
    stopNormally(restartedSource); stopNormally(restartedTarget);
  }

  private void stopNormally(Node node) throws Exception {
    assertEquals("OK", command(node, "STOP"));
    assertTrue(node.process.waitFor(10, TimeUnit.SECONDS));
    assertEquals(0, node.process.exitValue());
  }

  private void installMixedHistory(Node node) throws Exception {
    Path recovery = node.directory.resolve("recovery");
    java.util.List<Path> stores = new ArrayList<>();
    try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(recovery, "*.store")) {
      for (Path path : stream) stores.add(path);
    }
    assertEquals(1, stores.size());
    java.util.Properties catalog = new java.util.Properties();
    try (java.io.InputStream input = Files.newInputStream(stores.get(0).resolve("catalog"))) { catalog.load(input); }
    java.util.Map<String, String> identities = new java.util.LinkedHashMap<>();
    for (String key : catalog.stringPropertyNames()) if (key.endsWith(".id")) {
      String prefix = key.substring(0, key.length() - 3);
      identities.put(catalog.getProperty(key), catalog.getProperty(prefix + ".identity"));
    }
    try (H2RecoveryStore store = new H2RecoveryStore(stores.get(0), "recovery-process-test", node.directory.getFileName().toString(), identities)) {
      assertEquals(H2ActivationIntent.Decision.COMMIT, store.target("target").intent.snapshot().decision);
      H2ActivationIntent intent = store.target("source").intent;
      intent.prepare(1, "restart-source", "previous-source", "source", "previous-view", "",
          new java.util.HashSet<>(java.util.Arrays.asList("previous-source", "previous-target")),
          new java.util.HashSet<>(java.util.Arrays.asList("source", "target")));
    }
  }

  private Node start(String id) throws Exception {
    Path root = temporary.getRoot().toPath(), local = root.resolve(id); Files.createDirectories(local); Files.deleteIfExists(local.resolve("ready"));
    String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
    List<String> args = new ArrayList<>(); args.add(java.nio.file.Paths.get(System.getProperty("java.home"), "bin", executable).toString());
    args.add("-cp"); args.add(System.getProperty("java.class.path")); args.add(H2RecoveryProcessHelper.class.getName());
    args.add(root.toString()); args.add(id); java.util.Collections.addAll(args, ports);
    args.add("127.0.0.1"); args.add("127.0.0.1"); args.add("external-h2");
    Path log = root.resolve(id + "-" + processes.size() + ".log");
    Process process = new ProcessBuilder(args).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    Node node = new Node(process, local, log); processes.add(node); awaitFile(node, local.resolve("ready"), 25000); return node;
  }
  private void awaitMembers(Node node) throws Exception {
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    do { if (command(node, "STATUS").contains("state=2,lock=2")) return; Thread.sleep(50); } while (System.nanoTime() < end);
    fail("Two real JGroups views did not converge; log=" + node.log);
  }
  private String command(Node node, String command) throws Exception {
    String request = Integer.toString(++sequence); node.writer.write(request + " " + command + "\n"); node.writer.flush();
    Path response = node.directory.resolve(request); awaitFile(node, response, 25000);
    return new String(Files.readAllBytes(response), StandardCharsets.UTF_8);
  }
  private static void awaitFile(Node node, Path file, long millis) throws Exception {
    long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    while (!Files.exists(file)) {
      if (!node.process.isAlive()) fail("Test child exited: " + node.log);
      if (System.nanoTime() >= end) fail("Test child timed out: " + node.log + " response=" + file.getFileName());
      Thread.sleep(20);
    }
  }
  private void assertRows(int id) throws Exception {
    try (Connection connection = DriverManager.getConnection(H2RecoveryProcessHelper.url(temporary.getRoot().toPath(), "target", ports[5]), "sa", "");
        java.sql.Statement statement = connection.createStatement(); java.sql.ResultSet rows = statement.executeQuery("SELECT ID FROM BUSINESS_DATA")) {
      assertTrue(rows.next()); assertEquals(id, rows.getInt(1)); assertFalse(rows.next());
    }
  }
  private static String[] freePorts(int count) throws Exception {
    List<ServerSocket> reserved = new ArrayList<>(); String[] result = new String[count];
    try { for (int index = 0; index < count; index++) { ServerSocket socket = new ServerSocket(0); reserved.add(socket); result[index] = Integer.toString(socket.getLocalPort()); } }
    finally { for (ServerSocket socket : reserved) socket.close(); } return result;
  }
  private static final class Node {
    final Process process; final Path directory, log; final BufferedWriter writer;
    Node(Process process, Path directory, Path log) {
      this.process = process; this.directory = directory; this.log = log;
      this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
    }
  }
}
