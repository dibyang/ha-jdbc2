package net.sf.hajdbc.dialect.h2;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * 隔离 Linux 双 JVM 回归：两个预建 netns 各装有独立 IP，互通且没有其他测试服务。
 * 运行者显式提供 HA_JDBC_TEST_HANDOFF_NETNS_A/B、HA_JDBC_TEST_HANDOFF_IP_A/B
 * 和 HA_JDBC_TEST_HANDOFF_ROOT_DIR。夹具仅在这些 namespace 中启动子进程。
 * 确认文件模拟受信编排；角色回调使用测试监听器，真实 Manager/VIP 另行联调。
 */
public class H2PlannedHandoffProcessTest {
  @Rule public final TemporaryFolder temporary = new TemporaryFolder();
  private final List<Node> children = new ArrayList<>();
  private final String operation = UUID.randomUUID().toString();
  private int sequence;
  private Path fenceDirectory;

  @Test(timeout = 240000) public void twoJvmManagementHandoffRejectsPrematureAcceptanceAndPreservesConfirmedWrites() throws Exception {
    String namespaceA = System.getenv("HA_JDBC_TEST_HANDOFF_NETNS_A");
    String namespaceB = System.getenv("HA_JDBC_TEST_HANDOFF_NETNS_B");
    Assume.assumeTrue("Requires explicitly provisioned isolated network namespaces", namespaceA != null || namespaceB != null);
    assertTrue("Distinct dedicated network namespaces required", safeNamespace(namespaceA) && safeNamespace(namespaceB) && !namespaceA.equals(namespaceB));
    String ipA = address("HA_JDBC_TEST_HANDOFF_IP_A"), ipB = address("HA_JDBC_TEST_HANDOFF_IP_B");
    assertNotEquals(ipA, ipB);
    String base = System.getenv("HA_JDBC_TEST_HANDOFF_ROOT_DIR");
    assertNotNull("A trusted root-owned fence directory must be supplied", base);
    fenceDirectory = Files.createTempDirectory(Paths.get(base), "handoff-test-",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx--x--x")));
    Node first = start("source", namespaceA, ipA, ipB, false);
    Node second = start("target", namespaceB, ipA, ipB, false);
    waitForFile(first, first.directory.resolve("ready"), 65);
    waitForFile(second, second.directory.resolve("ready"), 65);
    await(first, "MEMBERS", "state=2,lock=2"::equals);
    await(second, "MEMBERS", "state=2,lock=2"::equals);
    Node oldHost = elected(first, second);
    Node standby = oldHost == first ? second : first;
    String oldMember = command(oldHost, "MEMBER_ID");
    String donorRows = command(oldHost, "ROWS");
    assertTrue("Unexpected initial donor data", donorRows.equals("9,") || donorRows.equals("42,"));
    ok(oldHost, "SYNC");
    await(standby, "STATUS", value -> value.startsWith("state=backup,"));
    assertEquals(donorRows, command(standby, "ROWS"));
    int initialNotices = Integer.parseInt(command(standby, "HOST_NOTICES"));

    String key = " 1 " + operation;
    ok(standby, "prepareH2HandoffStandby" + key);
    ok(standby, "prepareH2HandoffStandby" + key);
    reject(standby, "HA_WRITE 9199");
    ok(oldHost, "prepareH2HandoffSource" + key);
    reject(oldHost, "sealH2Handoff" + key);
    ok(oldHost, "SYNC");
    // 开窗后普通选主受限；恢复过程可将本机状态暂置 ready，放行依据是恢复与双库路由。
    await(standby, "STATUS", value -> !value.startsWith("state=host,")
        && value.contains("active=[source, target]") && value.endsWith("eligible=true"));
    reject(standby, "HA_WRITE 9199");
    ok(oldHost, "HA_WRITE 9101");
    assertEquals(donorRows + "9101,", command(oldHost, "ROWS"));
    assertEquals(donorRows + "9101,", command(standby, "ROWS"));

    String receipt = command(oldHost, "sealH2Handoff" + key);
    assertEquals(operation, H2HandoffReceipt.parse(receipt).operation);
    assertEquals(receipt, command(oldHost, "sealH2Handoff" + key));
    reject(oldHost, "HA_WRITE 9102");
    reject(standby, "acceptH2Handoff " + receipt);
    reject(standby, "HA_WRITE 9199");
    assertFalse(command(standby, "STATUS").startsWith("state=host,"));
    assertEquals(initialNotices, Integer.parseInt(command(standby, "HOST_NOTICES")));

    // 只结束此测试持有的旧主 JVM（含 H2 服务），随后从备机网络检查旧 H2 已关闭。
    send(oldHost, "CRASH");
    assertTrue(oldHost.process.waitFor(10, TimeUnit.SECONDS));
    assertEquals(23, oldHost.process.exitValue());
    assertEquals("REFUSED", command(standby, "PEER_H2"));
    reject(standby, "acceptH2Handoff " + receipt);
    assertFalse(command(standby, "STATUS").startsWith("state=host,"));
    publishConfirmation(receipt);
    ok(standby, "acceptH2Handoff " + receipt);
    await(standby, "HOST_NOTICES", value -> Integer.parseInt(value) == initialNotices + 1);
    assertTrue(command(standby, "STATUS").startsWith("state=host,active=[" + standby.id + "],eligible=true"));
    ok(standby, "acceptH2Handoff " + receipt);
    reject(standby, "prepareH2HandoffStandby 1 " + UUID.randomUUID());
    ok(standby, "HA_WRITE 9103");
    assertEquals(donorRows + "9101,9103,", command(standby, "ROWS"));
    assertEquals(initialNotices + 1, Integer.parseInt(command(standby, "HOST_NOTICES")));

    // 旧实例已经退出；仅在同一隔离 veth 内为新进程恢复 H2/JGroups，保留原目录与编排证明。
    // 从这里起编排只观察集群与读写结果；重新同步、双方关窗和备库入列均须自动发生。
    // 原进程与旧 H2 端口已确认退出。成员摘除由两个真实通道独立推进；
    // 此处直接启动新实例，生产门禁必须等精确的新视图，不能依赖测试先观察到单成员瞬间。
    Node returning = start(oldHost.id, oldHost == first ? namespaceA : namespaceB, ipA, ipB, true);
    waitForFile(returning, returning.directory.resolve("ready-rejoin"), 65);
    assertEquals(donorRows + "9101,", new String(Files.readAllBytes(returning.directory.resolve("rejoin-before.rows")), StandardCharsets.US_ASCII));
    assertNotEquals(oldMember, command(returning, "MEMBER_ID"));
    reject(returning, "HA_WRITE 9199");
    await(standby, "HANDOFF_STATUS", ("OWNER_CLOSED:" + operation)::equals, 65);
    await(returning, "HANDOFF_STATUS", ("STANDBY_CLOSED:" + operation)::equals);
    await(standby, "STATUS", "state=host,active=[source, target],eligible=true"::equals);
    await(returning, "STATUS", "state=backup,active=[source, target],eligible=true"::equals);
    assertEquals(donorRows + "9101,9103,", command(returning, "ROWS"));
    reject(returning, "HA_WRITE 9199");
    ok(standby, "HA_WRITE 9104");
    assertEquals(donorRows + "9101,9103,9104,", command(standby, "ROWS"));
    assertEquals(donorRows + "9101,9103,9104,", command(returning, "ROWS"));
    assertEquals(initialNotices + 1, Integer.parseInt(command(standby, "HOST_NOTICES")));
    assertEquals("0", command(returning, "HOST_NOTICES"));
    ok(returning, "STOP");
    assertTrue(returning.process.waitFor(15, TimeUnit.SECONDS));
    assertEquals(0, returning.process.exitValue());
    ok(standby, "STOP");
    assertTrue(standby.process.waitFor(15, TimeUnit.SECONDS));
    assertEquals(0, standby.process.exitValue());
  }

  private void publishConfirmation(String receipt) throws Exception {
    Path pending = fenceDirectory.resolve("pending");
    Files.createFile(pending, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--")));
    try (java.nio.channels.FileChannel file = java.nio.channels.FileChannel.open(pending, java.nio.file.StandardOpenOption.WRITE)) {
      java.nio.ByteBuffer content = java.nio.ByteBuffer.wrap(receipt.getBytes(StandardCharsets.US_ASCII));
      while (content.hasRemaining()) file.write(content);
      file.force(true);
    }
    Files.move(pending, fenceDirectory.resolve(operation + ".fenced"), StandardCopyOption.ATOMIC_MOVE);
    H2RecoveryFiles.forceDirectory(fenceDirectory);
  }

  private static boolean safeNamespace(String value) {
    return value != null && value.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}");
  }

  private static String address(String setting) {
    String value = System.getenv(setting);
    assertTrue(setting, value != null && value.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"));
    for (String octet : value.split("\\.")) assertTrue(setting, Integer.parseInt(octet) <= 255);
    return value;
  }

  private static String absoluteClasspath() {
    List<String> paths = new ArrayList<>();
    for (String entry : System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
      paths.add(new File(entry).getAbsolutePath());
    return String.join(File.pathSeparator, paths);
  }

  private Node start(String id, String namespace, String ipA, String ipB, boolean rejoin) throws Exception {
    Path root = temporary.getRoot().toPath().toAbsolutePath();
    Path local = root.resolve(id);
    if (!rejoin) Files.createDirectory(local);
    String logName = id + (rejoin ? "-rejoin.log" : ".log");
    Path log = local.resolve(logName);
    ProcessBuilder builder = new ProcessBuilder("ip", "netns", "exec", namespace,
        Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
        "-Dha-jdbc.h2-planned-handoff=true", "-D" + H2HandoffFenceEvidence.DIRECTORY_PROPERTY + "=" + fenceDirectory,
        "-cp", absoluteClasspath(), H2RecoveryClusterProcessHelper.class.getName(), root.toString(), id, ipA, ipB,
        rejoin ? "handoff-rejoin" : "handoff");
    Process process = builder.directory(local.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    Node node = new Node(id, local, log, process);
    children.add(node);
    return node;
  }

  private Node elected(Node first, Node second) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
    do {
      boolean firstHost = command(first, "STATUS").startsWith("state=host,");
      boolean secondHost = command(second, "STATUS").startsWith("state=host,");
      assertFalse("Both JVMs report host", firstHost && secondHost);
      if (firstHost || secondHost) return firstHost ? first : second;
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Initial host election timed out");
  }

  private void await(Node node, String action, Predicate<String> expected) throws Exception {
    await(node, action, expected, 25);
  }

  private void await(Node node, String action, Predicate<String> expected, int seconds) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    String value;
    do {
      value = command(node, action);
      if (expected.test(value)) return;
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new AssertionError(node.id + ": " + action + " last value=" + value);
  }

  private Path send(Node node, String action) throws Exception {
    String id = Integer.toString(++sequence);
    node.writer.write(id + " " + action + "\n");
    node.writer.flush();
    return node.directory.resolve(id);
  }

  private String command(Node node, String action) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (true) {
      Path result = send(node, action);
      waitForFile(node, result, 25);
      String value = new String(Files.readAllBytes(result), StandardCharsets.UTF_8);
      if (!"BUSY".equals(value) || System.nanoTime() >= deadline) return value;
      // 只续做同一操作遇到的已知互斥冲突；凭据、资格和业务错误交给断言裁决。
      Thread.sleep(100);
    }
  }

  private static void waitForFile(Node node, Path path, int seconds) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    while (!Files.isRegularFile(path)) {
      if (!node.process.isAlive() || System.nanoTime() >= deadline)
        throw new AssertionError("Child exited or timed out: " + node.id + " response=" + path.getFileName());
      Thread.sleep(20);
    }
  }

  private void ok(Node node, String action) throws Exception { assertEquals("OK", command(node, action)); }
  private void reject(Node node, String action) throws Exception { assertTrue(command(node, action).startsWith("ERROR:")); }

  @After public void cleanup() throws Exception {
    Throwable failure = null;
    for (Node node : children) {
      try {
        try { node.writer.close(); } catch (IOException ignored) { }
        if (!node.process.waitFor(3, TimeUnit.SECONDS)) node.process.destroy();
        if (!node.process.waitFor(3, TimeUnit.SECONDS)) node.process.destroyForcibly();
        assertTrue("Leaked test JVM: " + node.id, node.process.waitFor(5, TimeUnit.SECONDS));
        Path evidence = Paths.get("build", "reports", "h2-planned-handoff", operation);
        Files.createDirectories(evidence);
        Files.copy(node.log, evidence.resolve(node.log.getFileName()));
      } catch (Exception | AssertionError e) {
        if (failure == null) failure = e; else failure.addSuppressed(e);
      }
    }
    if (fenceDirectory != null) {
      Files.deleteIfExists(fenceDirectory.resolve("pending"));
      Files.deleteIfExists(fenceDirectory.resolve(operation + ".fenced"));
      Files.deleteIfExists(fenceDirectory);
    }
    if (failure instanceof Exception) throw (Exception) failure;
    if (failure instanceof AssertionError) throw (AssertionError) failure;
  }

  private static final class Node {
    final String id;
    final Path directory;
    final Path log;
    final Process process;
    final BufferedWriter writer;

    Node(String id, Path directory, Path log, Process process) {
      this.id = id;
      this.directory = directory;
      this.log = log;
      this.process = process;
      writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
    }
  }
}
