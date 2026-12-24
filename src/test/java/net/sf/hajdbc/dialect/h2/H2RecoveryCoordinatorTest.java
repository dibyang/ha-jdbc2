package net.sf.hajdbc.dialect.h2;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.sf.hajdbc.Database;
import net.sf.hajdbc.DatabaseCluster;
import net.sf.hajdbc.DatabaseClusterConfiguration;
import net.sf.hajdbc.MockDatabase;
import net.sf.hajdbc.balancer.simple.SimpleBalancerFactory;
import net.sf.hajdbc.cache.DatabaseMetaDataCacheFactory;
import net.sf.hajdbc.cache.DatabaseMetaDataCache;
import net.sf.hajdbc.sql.DatabaseClusterImpl;
import net.sf.hajdbc.codec.Decoder;
import net.sf.hajdbc.distributed.CommandDispatcher;
import net.sf.hajdbc.distributed.CommandDispatcherFactory;
import net.sf.hajdbc.distributed.Member;
import net.sf.hajdbc.distributed.MembershipSnapshot;
import net.sf.hajdbc.distributed.jgroups.AddressMember;
import net.sf.hajdbc.lock.distributed.DistributedLockManager;
import net.sf.hajdbc.lock.semaphore.SemaphoreLockManager;
import net.sf.hajdbc.state.StateManager;
import net.sf.hajdbc.state.distributed.DistributedStateManager;
import net.sf.hajdbc.state.distributed.NodeState;
import net.sf.hajdbc.state.health.ClusterHealth;
import net.sf.hajdbc.state.health.NodeHealth;
import net.sf.hajdbc.state.health.NodeHealthCommand;
import net.sf.hajdbc.state.sync.H2RecoveryCommand;
import net.sf.hajdbc.state.sync.SyncMgr;
import net.sf.hajdbc.sync.DumpRestoreSynchronizationStrategy;
import net.sf.hajdbc.sync.SynchronizationContext;
import org.h2.tools.Server;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** 两份独立记录、两套真实写锁与 H2 TCP 库；消息逐次序列化，传输时序可精确控制。 */
@SuppressWarnings({"rawtypes", "unchecked"})
public class H2RecoveryCoordinatorTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();
  private static final String SHA = String.join("", java.util.Collections.nCopies(64, "a"));
  private final Map<String, String> identities = new LinkedHashMap<>();
  private final Map<Member, Node> nodes = new LinkedHashMap<>();
  private final AtomicInteger restoreCalls = new AtomicInteger();
  private Node source, target;
  private Database sourceDb, targetDb;
  private Decoder decoder;
  private Server server;
  private String sourceUrl, targetUrl, oldRoots;
  private MembershipSnapshot stateView, lockView;
  private boolean missingPrepareReply, missingDecisionReply, unsupported, asynchronousRestore, skipTargetBind, failAfterRestore;
  private java.util.concurrent.ExecutorService executor;
  private java.util.concurrent.Future<H2RecoveryCommand.Reply> physical;
  private H2RecoveryCommand lastRestore;
  private boolean changeTargetDuringDump;
  private static volatile boolean pause;
  private static volatile CountDownLatch entered, proceed;

  @Before public void setup() throws Exception {
    oldRoots = System.getProperty("ha-jdbc.sync.allowed-roots");
    System.setProperty("ha-jdbc.sync.allowed-roots", temporary.getRoot().getPath());
    identities.put("source", SHA); identities.put("target", SHA); identities.put("offline", SHA);
    source = new Node("source"); target = new Node("target");
    nodes.put(source.member, source); nodes.put(target.member, target);
    stateView = new MembershipSnapshot(source.member, 1, nodes.keySet());
    lockView = new MembershipSnapshot(source.lockMember, 1, Arrays.asList(source.lockMember, target.lockMember));
    source.start(); target.start();
    server = Server.createTcpServer("-tcpPort", "0", "-ifNotExists").start();
    sourceUrl = url("source-db"); targetUrl = url("target-db");
    sourceDb = database("source", sourceUrl); targetDb = database("target", targetUrl);
    decoder = mock(Decoder.class);
    for (Node node : nodes.values()) {
      when(node.cluster.getDatabase("source")).thenReturn(sourceDb);
      when(node.cluster.getDatabase("target")).thenReturn(targetDb);
      when(node.cluster.getDecoder()).thenReturn(decoder);
      when(node.cluster.getDistributedManager()).thenReturn(node.state);
      when(node.state.getExtContext(H2RecoveryCoordinator.class.getName())).thenReturn(node.coordinator);
    }
    when(sourceDb.decodePassword(decoder)).thenReturn(""); when(targetDb.decodePassword(decoder)).thenReturn("");
    entered = new CountDownLatch(1); proceed = new CountDownLatch(1); pause = false;
    execute(sourceUrl, "CREATE ALIAS RECOVERY_GATE FOR \"" + getClass().getName() + ".gate\"",
        "CREATE TABLE BUSINESS_DATA(ID INT CHECK (RECOVERY_GATE() = 1))", "INSERT INTO BUSINESS_DATA VALUES(42)");
    execute(targetUrl, "CREATE TABLE OLD_DATA(ID INT)", "INSERT INTO OLD_DATA VALUES(9)");
    source.coordinator.discover(); target.coordinator.discover();
  }

  @After public void cleanup() throws Exception {
    pause = false; if (proceed != null) proceed.countDown();
    if (executor != null) { executor.shutdownNow(); assertTrue("Physical test task leaked", executor.awaitTermination(15, TimeUnit.SECONDS)); }
    try {
      if (source != null && source.store != null) source.store.close();
      if (target != null && target.store != null) target.store.close();
    } finally {
      if (server != null) server.stop();
      if (oldRoots == null) System.clearProperty("ha-jdbc.sync.allowed-roots");
      else System.setProperty("ha-jdbc.sync.allowed-roots", oldRoots);
    }
  }

  private String url(String name) { return "jdbc:h2:tcp://localhost:" + server.getPort() + "/"
      + new File(temporary.getRoot(), name).getAbsolutePath().replace('\\', '/'); }
  private Database database(String id, String url) {
    Database database = mock(Database.class); when(database.getId()).thenReturn(id);
    when(database.getLocation()).thenReturn(url); when(database.getUser()).thenReturn("sa"); return database;
  }
  private static void execute(String url, String... sql) throws Exception {
    try (Connection connection = DriverManager.getConnection(url, "sa", ""); Statement statement = connection.createStatement()) {
      for (String text : sql) statement.execute(text);
    }
  }
  private void synchronize() throws Exception {
    synchronize(false);
  }
  private void synchronize(boolean automatic) throws Exception {
    source.coordinator.synchronize("target", () -> {
      SynchronizationContext context = mock(SynchronizationContext.class);
      when(context.getDatabaseCluster()).thenReturn(source.cluster);
      when(context.getSourceDatabase()).thenReturn(sourceDb); when(context.getTargetDatabase()).thenReturn(targetDb);
      H2Dialect dialect = new H2Dialect() {
        @Override public void dump(SynchronizationContext context, Database database, Decoder decoder, File file, boolean dataOnly) throws Exception {
          super.dump(context, database, decoder, file, dataOnly);
          if (changeTargetDuringDump) {
            // 两端恢复写锁均已生效，但直接访问 H2 的连接仍可写入。
            assertFalse(source.raw.readLock(null).tryLock());
            assertFalse(target.raw.readLock(null).tryLock());
            execute(targetUrl, "INSERT INTO BUSINESS_DATA VALUES (99)");
          }
          if (asynchronousRestore) {
            Files.write(file.toPath(), "\nCALL RECOVERY_GATE();\n".getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
            net.sf.hajdbc.util.ZipUtils.compressFile(file.getPath(), file.getPath() + ".zip");
          }
        }
      };
      when(context.getDecoder()).thenReturn(decoder); when(context.getDialect()).thenReturn(dialect);
      new DumpRestoreSynchronizationStrategy().synchronize(context);
      if (failAfterRestore) throw new IOException("Post-restore callback rejected the operation");
    }, automatic);
    assertNull(H2RecoveryCoordinator.current(source.cluster));
  }
  private void expectFailure() throws Exception { try { synchronize(); fail("Unsafe restore succeeded"); } catch (Exception expected) { } }

  @Test(timeout = 30000) public void realStrategyPreparesBothMembersAndOnlyCommitMakesTargetEligible() throws Exception {
    assertFalse(target.coordinator.isEligible("target")); synchronize();
    assertEquals(1, restoreCalls.get());
    for (Node node : nodes.values()) {
      H2ActivationIntent.Snapshot record = node.store.target("target").intent.snapshot();
      assertEquals(H2ActivationIntent.Decision.COMMIT, record.decision); assertTrue(record.finished); assertTrue(record.allApplied);
      assertEquals(new java.util.HashSet<>(Arrays.asList("source", "target")), record.databases);
      verify(node.cluster, times(1)).activate(targetDb, node.localState);
      assertTrue(node.raw.readLock(null).tryLock()); node.raw.readLock(null).unlock();
    }
    assertTrue(target.coordinator.isEligible("target")); assertEquals(1, target.store.target("target").journal.getGeneration());
    assertRows(targetUrl, 42);
  }

  @Test(timeout = 30000) public void supersededHostCannotPublishLatePromotion() throws Exception {
    synchronize();
    when(target.state.getLocal()).thenReturn(target.member);
    when(target.cluster.getLocalDatabase()).thenReturn(targetDb);
    when(target.cluster.getId()).thenReturn("cluster");
    when(target.cluster.getDatabaseByIp(any())).thenReturn(sourceDb);
    when(target.cluster.getBalancer()).thenReturn(mock(net.sf.hajdbc.balancer.Balancer.class));
    CountDownLatch selected = new CountDownLatch(1), resume = new CountDownLatch(1);
    net.sf.hajdbc.state.health.ClusterHealthImpl health =
        new net.sf.hajdbc.state.health.ClusterHealthImpl(target.state) {
          @Override public void setState(NodeState state) {
            if (state == NodeState.host) {
              selected.countDown();
              try { assertTrue(resume.await(5, java.util.concurrent.TimeUnit.SECONDS)); }
              catch (InterruptedException e) { throw new AssertionError(e); }
            }
            super.setState(state);
          }
        };
    java.util.concurrent.FutureTask<Void> late = new java.util.concurrent.FutureTask<>(() -> {
      health.host(target.member, 0);
      return null;
    });
    Thread worker = new Thread(late, "test-h2-superseded");
    try {
      worker.start();
      assertTrue(selected.await(5, java.util.concurrent.TimeUnit.SECONDS));
      health.host(source.member, 0);
      resume.countDown();
      late.get(5, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(source.member, health.getHost());
      assertEquals(NodeState.ready, health.getState());
      verify(target.cluster, never()).changeState(any(), eq(NodeState.host));
      verify(target.cluster, never()).activate(targetDb, target.state);
    } finally {
      resume.countDown();
      worker.join(5000);
      health.stop();
    }
  }

  @Test(timeout = 30000) public void exclusionBeforeRolePublicationCancelsPromotion() throws Exception {
    synchronize();
    when(target.state.getLocal()).thenReturn(target.member);
    when(target.cluster.getLocalDatabase()).thenReturn(targetDb);
    when(target.cluster.getId()).thenReturn("cluster");
    net.sf.hajdbc.state.health.ClusterHealthImpl health =
        new net.sf.hajdbc.state.health.ClusterHealthImpl(target.state);
    java.util.concurrent.FutureTask<Void> promotion = new java.util.concurrent.FutureTask<>(() -> {
      health.host(target.member, 0);
      return null;
    });
    Thread worker = new Thread(promotion, "test-h2-role-publication");
    try {
      synchronized (target.state) {
        worker.start();
        java.lang.management.ThreadMXBean threads = java.lang.management.ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (true) {
          java.lang.management.ThreadInfo info = threads.getThreadInfo(worker.getId());
          if (info != null && info.getLockOwnerId() == Thread.currentThread().getId()
              && info.getThreadState() == Thread.State.BLOCKED) break;
          assertTrue(!promotion.isDone() && System.nanoTime() < deadline);
          Thread.yield();
        }
        assertTrue(target.coordinator.excludeReplica("target", target.coordinator.replicaEpoch("target")));
      }
      promotion.get(5, java.util.concurrent.TimeUnit.SECONDS);
      assertEquals(NodeState.ready, health.getState());
      assertNull(health.getHost());
      verify(target.cluster, never()).changeState(any(), eq(NodeState.host));
    } finally {
      worker.join(5000);
      health.stop();
    }
  }

  @Test(timeout = 30000) public void disputedReplicaNeedsNewRecoveryAndIgnoresLateRemoval() throws Exception {
    synchronize();
    long epoch = target.coordinator.replicaEpoch("target");
    assertTrue(target.coordinator.excludeReplica("target", epoch));
    assertFalse(target.coordinator.isLocalEligible());
    assertTrue(source.coordinator.isLocalEligible());
    synchronize();
    assertTrue(target.coordinator.isLocalEligible());
    assertFalse(target.coordinator.excludeReplica("target", epoch));
    assertTrue(target.coordinator.isLocalEligible());
  }

  @Test(timeout = 30000) public void unrelatedConfiguredOfflineNodeDoesNotBlockAutomaticRestore() throws Exception {
    assertEquals(3, source.store.databases().size()); assertEquals(2, nodes.size());
    synchronize(); assertEquals(1, restoreCalls.get()); assertTrue(target.coordinator.isEligible("target"));
    assertFalse(source.store.target("target").intent.snapshot().databases.contains("offline"));
  }

  @Test(timeout = 35000) public void completedParticipantCanLeaveWithoutBlockingTheNextOperation() throws Exception {
    Node third = new Node("offline");
    nodes.put(third.member, third);
    stateView = new MembershipSnapshot(source.member, 2, nodes.keySet());
    lockView = new MembershipSnapshot(source.lockMember, 2, Arrays.asList(source.lockMember, target.lockMember, third.lockMember));
    third.start();
    try {
      synchronize(); assertTrue(source.store.target("target").intent.snapshot().allApplied);
      assertEquals(3, third.store.target("target").intent.snapshot().databases.size());
      nodes.remove(third.member);
      stateView = new MembershipSnapshot(source.member, 3, nodes.keySet());
      lockView = new MembershipSnapshot(source.lockMember, 3, Arrays.asList(source.lockMember, target.lockMember));
      synchronize(); assertEquals(2, restoreCalls.get()); assertTrue(target.coordinator.isEligible("target"));
      nodes.put(third.member, third);
      stateView = new MembershipSnapshot(source.member, 4, nodes.keySet());
      lockView = new MembershipSnapshot(source.lockMember, 4, Arrays.asList(source.lockMember, target.lockMember, third.lockMember));
      third.coordinator.discover();
      assertEquals(2, third.store.target("target").intent.snapshot().epoch);
      assertTrue(third.store.target("target").intent.snapshot().allApplied);
      assertEquals("Rejoining a completed member must not run SQL again", 2, restoreCalls.get());
    } finally {
      nodes.remove(third.member); third.store.close();
    }
  }

  @Test(timeout = 30000) public void unknownCompletedRestoreDoesNotResendSqlAndNextOperationCanRecoverAutomatically() throws Exception {
    missingDecisionReply = true; expectFailure(); assertEquals(1, restoreCalls.get());
    for (Node node : nodes.values()) assertEquals(H2ActivationIntent.Decision.COMMIT, node.store.target("target").intent.snapshot().decision);
    missingDecisionReply = false; source.coordinator.reconcile();
    assertEquals(1, restoreCalls.get()); assertTrue(target.coordinator.isEligible("target"));
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)"); synchronize();
    assertEquals(2, restoreCalls.get()); assertEquals(2, target.store.target("target").journal.getGeneration()); assertRows(targetUrl, 42, 43);
  }

  @Test(timeout = 45000) public void timeoutWhileSqlStillRunsCannotStartAnotherDropAndAutomaticallyRecoversAfterAbort() throws Exception {
    pause = true; asynchronousRestore = true; executor = java.util.concurrent.Executors.newSingleThreadExecutor();
    expectFailure(); assertTrue(entered.await(5, TimeUnit.SECONDS)); assertEquals(1, restoreCalls.get());
    assertFalse(physical.isDone()); assertTrue(target.store.target("target").journal.isRunning());
    expectFailure(); assertEquals("No second RESTORE while the old SQL is running", 1, restoreCalls.get());
    assertFalse(target.raw.readLock(null).tryLock());
    pause = false; proceed.countDown(); physical.get(10, TimeUnit.SECONDS);
    source.coordinator.reconcile();
    assertEquals(H2ActivationIntent.Decision.ABORT, target.store.target("target").intent.snapshot().decision);
    assertFalse(target.coordinator.isEligible("target")); assertEquals(1, restoreCalls.get());
    asynchronousRestore = false; synchronize();
    assertEquals(2, restoreCalls.get()); assertTrue(target.coordinator.isEligible("target")); assertRows(targetUrl, 42);
  }

  @Test(timeout = 30000) public void missingPrepareAcknowledgementAbortsWithoutExportOrDrop() throws Exception {
    missingPrepareReply = true; expectFailure(); assertEquals(0, restoreCalls.get());
    for (Node node : nodes.values()) {
      assertEquals(H2ActivationIntent.Decision.ABORT, node.store.target("target").intent.snapshot().decision);
      assertTrue(node.raw.readLock(null).tryLock()); node.raw.readLock(null).unlock();
    }
    verify(source.cluster, never()).activate(any(), any());
    try (java.util.stream.Stream<Path> files = Files.list(source.store.inputPath("target", "unused").getParent())) { assertEquals(0, files.count()); }
    missingPrepareReply = false; synchronize(); assertEquals(1, restoreCalls.get());
  }

  @Test(timeout = 30000) public void lateRestoreAndOldCommitCannotAffectANewerSuccessfulOperation() throws Exception {
    synchronize(); H2RecoveryCommand oldRestore = lastRestore;
    H2ActivationIntent.Snapshot oldCommit = source.store.target("target").intent.snapshot();
    synchronize();
    assertEquals(H2RecoveryCommand.Status.FAILED, target.participant.handle(oldRestore).status);
    assertEquals(H2RecoveryCommand.Status.FAILED, target.participant.handle(H2RecoveryCommand.apply("target", SHA, oldCommit)).status);
    assertEquals(2, target.store.target("target").journal.getGeneration());
    assertTrue(target.coordinator.isEligible("target")); assertEquals(2, restoreCalls.get());
  }

  @Test(timeout = 20000) public void unsupportedMemberCannotReachPrepareOrDestructiveSql() throws Exception {
    unsupported = true; expectFailure(); assertEquals(0, restoreCalls.get());
    assertEquals(H2ActivationIntent.Decision.NONE, source.store.target("target").intent.snapshot().decision);
    assertEquals(H2ActivationIntent.Decision.NONE, target.store.target("target").intent.snapshot().decision);
  }

  @Test(timeout = 30000) public void partialInputBindingAbortsTheUnboundParticipantWithoutDropping() throws Exception {
    skipTargetBind = true; expectFailure(); assertEquals(0, restoreCalls.get());
    H2ActivationIntent.Snapshot left = source.store.target("target").intent.snapshot(), right = target.store.target("target").intent.snapshot();
    assertEquals(H2ActivationIntent.Decision.ABORT, left.decision); assertEquals(left.decision, right.decision);
    assertEquals(64, left.digest.length()); assertEquals(left.digest, right.digest); assertTrue(right.finished);
    skipTargetBind = false; synchronize(); assertEquals(1, restoreCalls.get()); assertRows(targetUrl, 42);
  }

  @Test(timeout = 90000) public void repeatedFailuresKeepTheFirstPreDropBackupUntilAnAutomaticCommitSucceeds() throws Exception {
    failAfterRestore = true;
    Path first = null;
    for (int attempt = 0; attempt < 12; attempt++) {
      expectFailure();
      Path pinned = java.nio.file.Paths.get(target.store.target("target").journal.getPinnedBackup());
      if (first == null) first = pinned;
      assertEquals(first, pinned); assertTrue(Files.exists(first));
      assertTrue(new String(Files.readAllBytes(first), java.nio.charset.StandardCharsets.UTF_8).contains("OLD_DATA"));
      assertFalse(target.coordinator.isEligible("target"));
    }
    assertEquals(12, restoreCalls.get());
    failAfterRestore = false; synchronize(); assertTrue(target.coordinator.isEligible("target"));
    assertEquals("", target.store.target("target").journal.getPinnedBackup());
    assertTrue(Files.exists(first)); assertRows(targetUrl, 42);
  }

  private static void assertRows(String url, int... expected) throws Exception {
    try (Connection connection = DriverManager.getConnection(url, "sa", ""); Statement statement = connection.createStatement();
        java.sql.ResultSet rows = statement.executeQuery("SELECT ID FROM BUSINESS_DATA ORDER BY ID")) {
      for (int id : expected) { assertTrue(rows.next()); assertEquals(id, rows.getInt(1)); } assertFalse(rows.next());
    }
  }

  @Test public void onlyAnOldHealthReplyInTheCurrentViewAllowsLegacyRestore() throws Exception {
    net.sf.hajdbc.state.health.NodeHealth oldReply = new net.sf.hajdbc.state.health.NodeHealth();
    net.sf.hajdbc.state.health.NodeHealth modernReply = new net.sf.hajdbc.state.health.NodeHealth();
    modernReply.setRecoveryEligible(false);
    when(source.state.execute(isA(net.sf.hajdbc.state.health.NodeHealthCommand.class), eq(target.member)))
        .thenReturn(oldReply, null, modernReply);
    source.coordinator.discover();
    assertTrue(source.coordinator.usesLegacySync());
    stateView = new MembershipSnapshot(source.member, 2, nodes.keySet());
    assertFalse(source.coordinator.usesLegacySync());
    source.coordinator.discover();
    assertFalse(source.coordinator.usesLegacySync());
    source.coordinator.discover();
    assertFalse(source.coordinator.usesLegacySync());
    synchronize();
    when(source.state.execute(isA(net.sf.hajdbc.state.health.NodeHealthCommand.class), eq(target.member)))
        .thenReturn(oldReply);
    source.coordinator.discover();
    assertFalse(source.coordinator.usesLegacySync());
  }

  private Path pairDirectory;

  private boolean migratingPair;
  private void startPair() throws Exception {
    pairDirectory = temporary.newFolder().toPath();
    identities.remove("offline");
    for (Node node : nodes.values()) {
      node.coordinator.stop();
      node.store.close();
      reset(node.state, node.cluster);
      node.start();
    }
    source.coordinator.discover();
    target.coordinator.discover();
  }

  /** 重启保留真实 COMMIT，先让备端发现失败，再让主端收到空初始状态。 */
  @Test(timeout = 30000) public void restartCannotRetainUnconfirmedRemoteRoute() throws Exception {
    startPair();
    configureRoutes(false);
    execute(targetUrl, "DROP TABLE OLD_DATA");
    synchronize();
    for (Node node : nodes.values()) {
      node.coordinator.stop();
      node.store.close();
    }
    nodes.clear();
    source = new Node("source");
    target = new Node("target");
    nodes.put(source.member, source);
    nodes.put(target.member, target);
    stateView = new MembershipSnapshot(source.member, 2, nodes.keySet());
    lockView = new MembershipSnapshot(target.lockMember, 2, java.util.Collections.singleton(target.lockMember));
    DatabaseClusterImpl replica = target.restartRoutes();
    DatabaseClusterImpl host = source.restartRoutes();
    try { target.coordinator.discover(); fail("Mismatched views"); }
    catch (IOException expected) { assertEquals("Invalid H2 recovery member or result", expected.getMessage()); }
    replay(replica, target, java.util.Collections.singleton("target"));
    assertTrue(replica.getActiveDatabases().isEmpty());
    lockView = new MembershipSnapshot(source.lockMember, 3, Arrays.asList(source.lockMember, target.lockMember));
    source.coordinator.discover();
    replay(host, source, java.util.Collections.emptySet());
    target.coordinator.reconcile();
    for (DatabaseClusterImpl cluster : Arrays.asList(host, replica)) {
      cluster.activate(cluster.getDatabase("source"), mock(StateManager.class));
    }
    for (int i = 0; i < 3; i++) {
      source.coordinator.reconcile();
      target.coordinator.reconcile();
    }
    assertEquals(java.util.Collections.singleton("source"), replica.getActiveDatabases());
    assertEquals(replica.getActiveDatabases(), host.getActiveDatabases());
    assertEquals(1, restoreCalls.get());
  }

  private int targetConnections;
  private Connection sampleConnection;

  private NodeHealth createDisagreement() throws Exception {
    startPair();
    configureRoutes(false);
    execute(targetUrl, "DROP TABLE OLD_DATA");
    synchronize();
    targetConnections = 0;
    return configureRoutes(true);
  }

  private NodeHealth configureRoutes(boolean initiallyActive) throws Exception {
    ClusterHealth health = mock(ClusterHealth.class);
    when(source.state.getHealth()).thenReturn(health);
    when(health.isHost()).thenReturn(true);
    when(health.getHost()).thenReturn(source.member);
    when(targetDb.getIp()).thenReturn("replica");
    when(source.state.getMember("replica")).thenReturn(target.member);
    NodeHealth peer = new NodeHealth();
    peer.setState(NodeState.ready);
    peer.setRecoveryEligible(true);
    peer.setLocalDatabaseActive(false);
    when(health.getNodeHealth(target.member)).thenReturn(peer);
    when(source.cluster.getLocalDatabase()).thenReturn(sourceDb);
    net.sf.hajdbc.balancer.Balancer balancer = mock(net.sf.hajdbc.balancer.Balancer.class);
    when(source.cluster.getBalancer()).thenReturn(balancer);
    when(balancer.contains(sourceDb)).thenReturn(true);
    java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(initiallyActive);
    when(balancer.contains(targetDb)).thenAnswer(call -> active.get());
    when(balancer.remove(targetDb)).thenAnswer(call -> active.getAndSet(false));
    when(source.cluster.deactivate(targetDb, source.localState)).thenAnswer(call -> active.getAndSet(false));
    when(source.cluster.deactivate(targetDb, source.state)).thenAnswer(call -> {
      peer.setLocalDatabaseActive(false);
      return active.getAndSet(false);
    });
    when(source.cluster.activate(targetDb, source.state)).thenAnswer(call -> {
      peer.setLocalDatabaseActive(true);
      return !active.getAndSet(true);
    });
    when(sourceDb.connect(any(), anyString())).thenAnswer(call -> DriverManager.getConnection(sourceUrl, "sa", ""));
    org.mockito.Mockito.doAnswer(call -> {
      targetConnections++;
      return sampleConnection = DriverManager.getConnection(targetUrl, "sa", "");
    }).when(targetDb).connect(any(), anyString());
    return peer;
  }

  @Test public void electedHostReplacesExistingInitialStandbyData() throws Exception {
    startPair();
    configureRoutes(false);
    assertTrue(source.coordinator.allowAutomaticRestore("target"));
    assertEquals(0, restoreCalls.get());
    synchronize(true);
    assertRows(sourceUrl, 42);
    assertRows(targetUrl, 42);
    assertEquals(1, restoreCalls.get());
  }

  @Test public void managementCannotRestoreFromStandbyOrIntoHost() throws Exception {
    startPair();
    NodeHealth peer = configureRoutes(false);
    execute(targetUrl, "DROP TABLE OLD_DATA");
    peer.setState(NodeState.host);
    expectFailure();
    peer.setState(NodeState.ready);
    when(source.state.getHealth().isHost()).thenReturn(false);
    expectFailure();
    assertEquals(0, restoreCalls.get());
  }

  @Test public void restartedAbortedImportRetriesOnlyThroughNewProtectedRestore() throws Exception {
    retryAbortedImport(true);
  }

  @Test public void missingHostReplyBeforeDropPreservesStandbyDataAndIsolation() throws Exception {
    retryAbortedImport(false);
  }

  private void retryAbortedImport(boolean hostStillConfirmed) throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    assertTrue(samplePair());
    // 在 DROP 日志持久化后、SQL 执行前断开，再让目标产生独立数据。
    SyncMgr sync = source.state.getSyncMgr();
    org.mockito.Mockito.doAnswer(call -> {
      H2RecoveryCommand command = (H2RecoveryCommand) call.getArguments()[1];
      H2RestoreJournal journal = target.store.target("target").journal;
      H2RestoreJournal.Ticket ticket = journal.begin(command.operation.epoch, command.operation.id,
          journal.getGeneration(), command.operation.id, command.digest);
      journal.progress(ticket, "DROP");
      journal.finish(ticket, false);
      return null;
    }).when(sync).executeOnce(any(), any());
    try { synchronize(true); fail("Lost restore result"); } catch (Exception expected) { }
    execute(targetUrl, "INSERT INTO BUSINESS_DATA VALUES(99)");
    for (Node node : nodes.values()) {
      node.coordinator.stop();
      node.store.close();
      reset(node.state, node.cluster);
      node.start();
    }
    source.coordinator.discover();
    target.coordinator.discover();
    configureRoutes(false).setRecoveryEligible(false);
    // 带失败记录重启跳过选举。只有当前发起者仍为活动主库才能重新恢复。
    ClusterHealth standby = target.state.getHealth();
    when(standby.getHost()).thenReturn(null);
    NodeHealth serving = new NodeHealth();
    serving.setState(NodeState.host);
    serving.setRecoveryEligible(true);
    serving.setLocalDatabaseActive(true);
    assertFalse("A failed record is not a live startup session", target.coordinator.hasLocalRestoreSession());
    assertFalse(new NodeHealthCommand().isOutOfBand());
    AtomicInteger probes = new AtomicInteger();
    when(target.state.execute(isA(NodeHealthCommand.class), eq(source.member))).thenAnswer(call -> {
      NodeHealthCommand probe = (NodeHealthCommand) call.getArguments()[0];
      assertTrue(probe.isOutOfBand());
      assertFalse(((NodeHealthCommand) net.sf.hajdbc.util.Objects.deserialize(
          net.sf.hajdbc.util.Objects.serialize(probe))).isOutOfBand());
      if (probes.incrementAndGet() == 2) {
        assertTrue(target.coordinator.hasLocalRestoreSession());
        assertFalse(source.coordinator.hasLocalRestoreSession());
        if (!hostStillConfirmed) return null;
      }
      return serving;
    });
    assertEquals("DROP", target.store.target("target").journal.getStage());
    assertTrue(source.store.target("target").intent.snapshot().allApplied);
    assertRows(targetUrl, 42, 99);
    assertFalse(target.coordinator.isLocalEligible());
    assertTrue(source.coordinator.allowAutomaticRestore("target"));
    if (hostStillConfirmed) synchronize(true);
    else {
      try { synchronize(true); fail("Missing host confirmation must prevent DROP"); }
      catch (Exception expected) { }
    }
    assertEquals("Check at prepare and again before DROP", 2, probes.get());
    assertFalse(target.coordinator.hasLocalRestoreSession());
    assertRows(targetUrl, 42, hostStillConfirmed ? 43 : 99);
    assertEquals(hostStillConfirmed, target.coordinator.isLocalEligible());
    assertEquals(hostStillConfirmed, target.coordinator.restoredFrom(source.member, "source"));
    assertFalse(target.coordinator.restoredFrom(target.member, "source"));
    assertFalse(target.coordinator.restoredFrom(source.member, "other"));
    if (hostStillConfirmed) {
      MembershipSnapshot original = stateView;
      stateView = new MembershipSnapshot(source.member, 2, nodes.keySet());
      assertFalse(target.coordinator.restoredFrom(source.member, "source"));
      stateView = original;
      assertTrue(target.coordinator.excludeReplica("target", target.coordinator.replicaEpoch("target")));
      assertFalse(target.coordinator.restoredFrom(source.member, "source"));
    }
  }

  @Test public void abortedCatchUpCanRetryAfterDecisionSettles() throws Exception {
    NodeHealth peer = createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    assertTrue(samplePair());
    skipTargetBind = true;
    try { synchronize(true); fail("Missing input binding"); } catch (Exception expected) { }
    skipTargetBind = false;
    source.coordinator.reconcile();
    peer.setRecoveryEligible(false);
    assertTrue(source.coordinator.allowAutomaticRestore("target"));
    synchronize(true);
    assertRows(targetUrl, 42, 43);
    assertEquals(2, restoreCalls.get());
  }

  @Test public void emptyInitialTargetCanStillUseProtectedRestore() throws Exception {
    startPair();
    execute(targetUrl, "DROP TABLE OLD_DATA");
    configureRoutes(false);
    assertTrue(source.coordinator.allowAutomaticRestore("target", 0));
    synchronize();
    assertRows(targetUrl, 42);
    assertEquals(1, restoreCalls.get());
  }

  @Test public void inactiveStandbyNeverRejoinsByAssumingEquality() throws Exception {
    NodeHealth peer = createDisagreement();
    doAnswer(call -> { throw new AssertionError("Do not fingerprint the source"); })
        .when(sourceDb).connect(any(), anyString());
    assertTrue(samplePair());
    assertFalse(source.cluster.getBalancer().contains(targetDb));
    assertFalse(peer.getLocalDatabaseActive());
    assertEquals(1, restoreCalls.get());
    synchronize(true);
    assertEquals(2, restoreCalls.get());
    assertTrue(target.coordinator.isLocalEligible());
    assertRows(targetUrl, 42);
  }

  @Test public void disputedStandbyRecoversOnlyThroughNewAutomaticRestore() throws Exception {
    NodeHealth peer = createDisagreement();
    source.coordinator.removeReplica("target");
    long epoch = source.coordinator.replicaEpoch("target");
    assertTrue(source.coordinator.excludeReplica("target", epoch));
    assertTrue(target.coordinator.excludeReplica("target", epoch));
    peer.setRecoveryEligible(false);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    assertFalse(target.coordinator.isLocalEligible());
    assertTrue(samplePair());
    assertFalse(target.coordinator.isLocalEligible());
    synchronize(true);
    assertTrue(target.coordinator.isLocalEligible());
    assertFalse(target.coordinator.excludeReplica("target", epoch));
    assertRows(targetUrl, 42, 43);
  }

  @Test public void lostDeactivationMustRemoveDivergedRemoteBeforeCatchUp() throws Exception {
    NodeHealth peer = createDisagreement();
    source.coordinator.removeReplica("target");
    peer.setState(NodeState.backup);
    peer.setLocalDatabaseActive(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    assertFalse(samplePair());
    verify(source.state).execute(isA(net.sf.hajdbc.state.distributed.DeactivationCommand.class), eq(target.member));
    assertFalse(source.cluster.getBalancer().contains(targetDb));
    assertEquals(1, restoreCalls.get());
    assertRows(targetUrl, 42);
    // 首次请求丢失。回执成功也不能替代新的非活动确认。
    when(source.state.execute(isA(net.sf.hajdbc.state.distributed.DeactivationCommand.class), eq(target.member)))
        .thenReturn(true);
    assertFalse(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(9)));
    verify(source.state, times(2)).execute(isA(net.sf.hajdbc.state.distributed.DeactivationCommand.class), eq(target.member));
    peer.setState(NodeState.host);
    assertFalse(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(12)));
    // 选举结果已变，但旧主的角色切换回调还未完成。
    peer.setState(NodeState.backup);
    when(source.state.getHealth().getHost()).thenReturn(target.member);
    assertFalse(samplePair());
    verify(source.state, times(2)).execute(isA(net.sf.hajdbc.state.distributed.DeactivationCommand.class), eq(target.member));
    assertRows(targetUrl, 42);
  }

  @Test public void onlyReplicaRemembersDisputeAfterSourceRestart() throws Exception {
    NodeHealth peer = createDisagreement();
    source.coordinator.removeReplica("target");
    assertTrue(target.coordinator.excludeReplica("target", target.coordinator.replicaEpoch("target")));
    peer.setRecoveryEligible(false);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    assertFalse(target.coordinator.isLocalEligible());
    assertTrue(samplePair());
    assertFalse(target.coordinator.isLocalEligible());
    synchronize(true);
    assertRows(targetUrl, 42, 43);
    assertTrue(target.coordinator.isLocalEligible());
  }

  @Test public void remoteActiveEqualPairRejoinsWithoutASecondRestore() throws Exception {
    NodeHealth peer = createDisagreement();
    source.coordinator.removeReplica("target");
    peer.setLocalDatabaseActive(true);
    assertFalse(samplePair());
    assertTrue(peer.getLocalDatabaseActive());
    assertTrue(source.cluster.getBalancer().contains(targetDb));
    assertFalse(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(9)));
    verify(source.cluster, times(1)).activate(targetDb, source.state);
    assertEquals(1, restoreCalls.get());
  }

  @Test public void lostStandbySessionRejectsRestoreEvenWhenTableCountersReset() throws Exception {
    createDisagreement();
    assertTrue(samplePair());
    sampleConnection.close();
    execute(targetUrl, "UPDATE BUSINESS_DATA SET ID=99");
    assertChangedStandbyRejected();
    assertRows(targetUrl, 99);
  }

  @Test public void pendingDirectWriteBlocksSampleAndSkippedActivationReleasesIt() throws Exception {
    createDisagreement();
    try (Connection writer = DriverManager.getConnection(targetUrl, "sa", "");
         Statement statement = writer.createStatement()) {
      writer.setAutoCommit(false);
      statement.executeUpdate("UPDATE BUSINESS_DATA SET ID=9");
      assertFalse(samplePair());
      assertTrue(sampleConnection.isClosed());
      writer.rollback();
    }
    assertTrue(samplePair());
    source.coordinator.discardAutomaticRestore();
    assertTrue(sampleConnection.isClosed());
    assertEquals(1, restoreCalls.get());
  }

  @Test public void differentRowsNeverJoinBeforeSuccessfulRestore() throws Exception {
    createDisagreement();
    execute(targetUrl, "UPDATE BUSINESS_DATA SET ID=43");
    assertTrue(samplePair());
    assertFalse(source.cluster.getBalancer().contains(targetDb));
    assertEquals(1, targetConnections);
    assertRows(sourceUrl, 42);
    assertRows(targetUrl, 43);
    synchronize(true);
    assertEquals("Only sample the remote standby once", 1, targetConnections);
    assertTrue(sampleConnection.isClosed());
    assertRows(targetUrl, 42);
    assertEquals(2, restoreCalls.get());
  }

  @Test public void millionRowHostCanCatchUpStandbyThroughProtectedRestore() throws Exception {
    createDisagreement();
    execute(sourceUrl, "CREATE TABLE UTILITY_LOGS AS SELECT X AS ID FROM SYSTEM_RANGE(1, 1000047)");
    assertTrue(samplePair());
    assertFalse(source.cluster.getBalancer().contains(targetDb));
    synchronize(true);
    assertEquals(2, restoreCalls.get());
    assertTrue(target.coordinator.isLocalEligible());
    for (String url : Arrays.asList(sourceUrl, targetUrl)) {
      try (Connection connection = DriverManager.getConnection(url, "sa", "");
           Statement statement = connection.createStatement();
           java.sql.ResultSet rows = statement.executeQuery(
               "SELECT COUNT(*), SUM(ID), MAX(ID) FROM UTILITY_LOGS")) {
        assertTrue(rows.next());
        assertEquals(1000047, rows.getInt(1));
        assertEquals(1000047L * 1000048L / 2, rows.getLong(2));
        assertEquals(1000047, rows.getInt(3));
      }
    }
  }

  private boolean samplePair() throws Exception {
    assertFalse(source.coordinator.allowAutomaticRestore("target", 0));
    assertFalse(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(3)));
    return source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(6));
  }

  @Test public void promotedBackupCanCatchUpItsUnchangedPredecessor() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(samplePair());
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (44)");
    synchronize(true);
    assertRows(targetUrl, 42, 43, 44);
    assertEquals(2, restoreCalls.get());
    assertTrue(target.coordinator.isEligible("target"));
  }

  @Test public void electedHostWinsWhenBothSidesHaveIndependentWrites() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    execute(targetUrl, "INSERT INTO BUSINESS_DATA VALUES (99)");
    assertTrue(samplePair());
    assertRows(targetUrl, 42, 99);
    synchronize(true);
    assertRows(sourceUrl, 42, 43);
    assertRows(targetUrl, 42, 43);
    assertEquals(2, restoreCalls.get());
  }

  @Test public void exclusiveRestoreRechecksTargetAfterDumpBeforeDrop() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(samplePair());
    changeTargetDuringDump = true;
    assertChangedStandbyRejected();
    assertRows(targetUrl, 42, 99);
    changeTargetDuringDump = false;
    assertFalse(source.coordinator.allowAutomaticRestore("target"));
    source.coordinator.reconcile();
    assertTrue(source.store.target("target").intent.snapshot().allApplied);
    assertTrue(source.coordinator.allowAutomaticRestore("target"));
    synchronize(true);
    assertRows(targetUrl, 42, 43);
  }

  @Test public void sameHostCanResampleAfterTemporaryViewGap() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    source.coordinator.suspendHost();
    source.coordinator.hostChanged(true);
    assertTrue(samplePair());
    synchronize(true);
    assertRows(targetUrl, 42, 43);
  }

  @Test public void peerReadInProgressDoesNotBlockRemoval() throws Exception {
    NodeHealth peer = createDisagreement();
    CountDownLatch reading = new CountDownLatch(1), release = new CountDownLatch(1);
    ClusterHealth health = source.state.getHealth();
    when(health.getNodeHealth(target.member)).thenAnswer(call -> {
      reading.countDown();
      assertTrue(release.await(10, TimeUnit.SECONDS));
      return null;
    }).thenReturn(peer);
    java.util.concurrent.FutureTask<Boolean> sample = new java.util.concurrent.FutureTask<>(
        () -> source.coordinator.allowAutomaticRestore("target", 0));
    Thread worker = new Thread(sample, "peer-read-before-removal");
    worker.start();
    try {
      assertTrue(reading.await(5, TimeUnit.SECONDS));
      assertTrue(source.coordinator.removeReplica("target"));
      execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    } finally {
      release.countDown();
      worker.join(5000);
    }
    assertFalse(worker.isAlive());
    assertFalse(sample.get(1, TimeUnit.SECONDS));
    assertTrue(samplePair());
    synchronize(true);
    assertRows(targetUrl, 42, 43);
  }

  @Test public void staleHealthyObservationCannotPreventCatchUp() throws Exception {
    NodeHealth peer = createDisagreement();
    peer.setLocalDatabaseActive(true);
    CountDownLatch sampled = new CountDownLatch(1), published = new CountDownLatch(1);
    NodeHealth delayed = org.mockito.Mockito.spy(peer);
    org.mockito.Mockito.doAnswer(call -> {
      sampled.countDown();
      assertTrue(published.await(5, TimeUnit.SECONDS));
      return true;
    }).when(delayed).isRecoveryEligible();
    when(source.state.getHealth().getNodeHealth(target.member)).thenReturn(delayed, peer);
    java.util.concurrent.FutureTask<Boolean> check = new java.util.concurrent.FutureTask<>(
        () -> source.coordinator.allowAutomaticRestore("target", 0));
    Thread worker = new Thread(check, "delayed-healthy-observation");
    net.sf.hajdbc.balancer.Balancer routes = source.cluster.getBalancer();
    org.mockito.Mockito.doAnswer(call -> {
      worker.start();
      assertTrue(sampled.await(5, TimeUnit.SECONDS));
      return source.cluster.deactivate(targetDb, source.localState);
    }).when(routes).remove(targetDb);
    try {
      assertTrue(source.coordinator.removeReplica("target"));
    } finally {
      published.countDown();
      worker.join(5000);
    }
    assertFalse(worker.isAlive());
    assertFalse(check.get(1, TimeUnit.SECONDS));
    peer.setLocalDatabaseActive(false);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(samplePair());
    synchronize(true);
    assertRows(targetUrl, 42, 43);
  }

  @Test public void rejectedRemovalDoesNotBlockLaterCatchUp() throws Exception {
    createDisagreement();
    assertFalse(source.coordinator.removeReplica("target", java.util.Collections.emptySet()));
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    execute(targetUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(source.coordinator.removeReplica("target"));
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (44)");
    assertTrue(samplePair());
    synchronize(true);
    assertRows(targetUrl, 42, 43, 44);
  }

  private void reopenPair() throws Exception {
    for (Node node : nodes.values()) {
      node.coordinator.stop();
      node.store.close();
    }
    nodes.clear();
    source = new Node("source");
    target = new Node("target");
    nodes.put(source.member, source);
    nodes.put(target.member, target);
    stateView = new MembershipSnapshot(source.member, 2, nodes.keySet());
    lockView = new MembershipSnapshot(source.lockMember, 2, Arrays.asList(source.lockMember, target.lockMember));
    source.start();
    target.start();
  }

  /** 模拟备端独立重启，仅观察本地资格，不能把收到角色通知等同于通过仲裁。 */
  @Test(timeout = 30000) public void disconnectedRestartDoesNotCopyDataAfterCommitSplit() throws Exception {
    createDisagreement();
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    target.coordinator.stop();
    target.store.close();
    nodes.remove(target.member);
    nodes.remove(source.member);
    try {
      target = new Node("target");
      nodes.put(target.member, target);
      stateView = new MembershipSnapshot(target.member, 2, nodes.keySet());
      lockView = new MembershipSnapshot(target.lockMember, 2, java.util.Collections.singleton(target.lockMember));
      target.start();
      target.coordinator.discover();
      System.out.println("OBS disconnectedRestart peerEligible=" + target.coordinator.isLocalEligible());
      assertRows(sourceUrl, 42, 43);
      assertRows(targetUrl, 42);
      assertEquals(1, restoreCalls.get());
    } finally {
      nodes.put(source.member, source);
    }
  }

  @Test(timeout = 30000) public void restartedHostCatchesUpStandbyWithoutPreRestartBaseline() throws Exception {
    createDisagreement();
    assertTrue(source.coordinator.removeReplica("target"));
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(samplePair());
    reopenPair();
    target.coordinator.discover();
    source.coordinator.discover();
    NodeHealth peer = configureRoutes(false);
    assertTrue(samplePair());
    assertFalse(source.cluster.getBalancer().contains(targetDb));
    assertFalse(peer.getLocalDatabaseActive());
    assertRows(targetUrl, 42);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (44)");
    synchronize(true);
    assertRows(sourceUrl, 42, 43, 44);
    assertRows(targetUrl, 42, 43, 44);
    assertEquals(2, restoreCalls.get());
  }

  @Test(timeout = 30000) public void targetOnlyPrepareAfterLostReplyIsReconciledWithoutRestore() throws Exception {
    createDisagreement();
    String id = java.util.UUID.randomUUID().toString();
    H2RecoveryCommand.Operation op = new H2RecoveryCommand.Operation("target", SHA, "source", 2L, id,
        target.store.target("target").journal.getGeneration(), source.member, source.lockMember,
        stateView, lockView, identities.keySet());
    // 模拟仅 B 持久准备，A 未收到回复、未写本地 intent 即退出。
    assertEquals(H2RecoveryCommand.Status.PREPARED, target.participant.handle(H2RecoveryCommand.prepare(op)).status);
    assertEquals(H2ActivationIntent.Decision.COMMIT, source.store.target("target").intent.snapshot().decision);
    assertEquals(H2ActivationIntent.Decision.PENDING, target.store.target("target").intent.snapshot().decision);
    assertFalse(target.coordinator.isLocalEligible());
    reopenPair();
    assertFalse(target.coordinator.isLocalEligible());
    target.coordinator.discover();
    source.coordinator.discover();
    source.coordinator.reconcile();
    for (Node node : nodes.values()) {
      H2ActivationIntent.Snapshot decision = node.store.target("target").intent.snapshot();
      assertEquals(id, decision.operation);
      assertEquals(H2ActivationIntent.Decision.ABORT, decision.decision);
    }
    assertFalse(target.coordinator.isLocalEligible());
    assertEquals(1, restoreCalls.get());
    assertRows(sourceUrl, 42);
    assertRows(targetUrl, 42);
  }

  @Test public void lastDualWriteAndLaterHostWriteBothSurviveCatchUp() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    execute(targetUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(source.coordinator.removeReplica("target"));
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (44)");
    assertTrue(samplePair());
    synchronize(true);
    assertRows(targetUrl, 42, 43, 44);
  }

  @Test public void viewChangeDuringRemovalAllowsNewSamples() throws Exception {
    removalAcrossViewChange(false);
  }

  @Test public void demotedSourceCannotCatchUpDuringRemoval() throws Exception {
    removalAcrossViewChange(true);
  }

  private void removalAcrossViewChange(boolean demoted) throws Exception {
    createDisagreement();
    net.sf.hajdbc.balancer.Balancer routes = source.cluster.getBalancer();
    doAnswer(call -> {
      stateView = new MembershipSnapshot(source.member, 2, nodes.keySet());
      source.coordinator.reconcile();
      if (demoted) {
        source.coordinator.hostChanged(false);
        when(source.state.getHealth().isHost()).thenReturn(false);
      }
      return source.cluster.deactivate(targetDb, source.localState);
    }).when(routes).remove(targetDb);
    assertTrue(source.coordinator.removeReplica("target"));
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertEquals(!demoted, samplePair());
    if (!demoted) synchronize(true);
    if (demoted) assertRows(targetUrl, 42);
    else assertRows(targetUrl, 42, 43);
  }

  @Test public void sameHostCanRecoverFormerReplicaDespiteUnorderedRows() throws Exception {
    createDisagreement();
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (41)");
    execute(targetUrl, "DELETE FROM BUSINESS_DATA", "INSERT INTO BUSINESS_DATA VALUES (41), (42)");
    assertTrue(source.coordinator.removeReplica("target"));
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(samplePair());
    synchronize(true);
    assertRows(targetUrl, 41, 42, 43);
  }

  @Test public void additionalDuplicateInTargetIsRemovedByRestore() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(targetUrl, "INSERT INTO BUSINESS_DATA VALUES (42)");
    assertTrue(samplePair());
    assertRows(targetUrl, 42, 42);
    synchronize(true);
    assertRows(targetUrl, 42);
  }

  @Test(timeout = 30000) public void removalDoesNotUpgradeAnExistingReadLock() throws Exception {
    createDisagreement();
    java.util.concurrent.locks.Lock transaction = source.raw.readLock(null);
    transaction.lock();
    try {
      assertTrue(source.coordinator.removeReplica("target"));
    } finally { transaction.unlock(); }
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    assertTrue(samplePair());
    assertRows(targetUrl, 42);
    synchronize(true);
    assertRows(targetUrl, 42, 43);
    assertTrue(source.raw.writeLock(null).tryLock());
    source.raw.writeLock(null).unlock();
  }

  @Test public void removalNeverReadsTheDatabaseOrTakesASnapshot() throws Exception {
    createDisagreement();
    doAnswer(call -> { throw new AssertionError("Unexpected database access during removal"); })
        .when(sourceDb).connect(any(), anyString());
    assertTrue(source.coordinator.removeReplica("target"));
    assertEquals(0, targetConnections);
  }

  @Test public void changedTargetRequiresFreshSamplingBeforeRestore() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(samplePair());
    execute(targetUrl, "INSERT INTO BUSINESS_DATA VALUES (99)");
    assertChangedStandbyRejected();
    assertRows(targetUrl, 42, 99);
    source.coordinator.reconcile();
    assertTrue(source.coordinator.allowAutomaticRestore("target"));
    synchronize(true);
    assertRows(targetUrl, 42, 43);
  }

  @Test public void changedTailBeyondMillionRowsStillBlocksRestore() throws Exception {
    createDisagreement();
    execute(targetUrl, "CREATE TABLE UTILITY_LOGS AS SELECT X AS ID FROM SYSTEM_RANGE(1, 1000047)");
    assertTrue(samplePair());
    // 保持行数不变，只改原上限之后的最后一行。
    execute(targetUrl, "UPDATE UTILITY_LOGS SET ID=2000047 WHERE ID=1000047");
    assertChangedStandbyRejected();
    try (Connection connection = DriverManager.getConnection(targetUrl, "sa", "");
         Statement statement = connection.createStatement();
         java.sql.ResultSet rows = statement.executeQuery("SELECT COUNT(*), MAX(ID) FROM UTILITY_LOGS")) {
      assertTrue(rows.next());
      assertEquals(1000047, rows.getInt(1));
      assertEquals(2000047, rows.getInt(2));
    }
  }

  /** 恢复请求已到达，独占校验必须在备份和 DROP 之前终止，不能把发送请求当作清库。 */
  private void assertChangedStandbyRejected() throws Exception {
    try { synchronize(true); fail("Changed standby must not be overwritten"); }
    catch (java.sql.SQLException expected) { assertTrue(expected.getCause() instanceof IOException); }
    assertEquals(2, restoreCalls.get());
    assertEquals(1, targetConnections);
    H2RestoreJournal journal = target.store.target("target").journal;
    assertEquals("EXCLUSIVE", journal.getStage());
    assertEquals(H2RestoreJournal.State.FAILED, journal.getState());
    assertFalse(target.coordinator.isEligible("target"));
    assertFalse(source.cluster.getBalancer().contains(targetDb));
  }

  @Test public void roleChangeDiscardsApprovedCatchUp() throws Exception {
    createDisagreement();
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES (43)");
    assertTrue(samplePair());
    source.coordinator.hostChanged(false);
    when(source.state.getHealth().isHost()).thenReturn(false);
    try { synchronize(true); fail("Stale host"); } catch (IOException expected) { }
    assertFalse(samplePair());
    assertRows(targetUrl, 42);
    assertEquals(1, restoreCalls.get());
  }

  @Test public void missingReplyAndHostChangeDiscardEarlierSamples() throws Exception {
    NodeHealth peer = createDisagreement();
    ClusterHealth health = source.state.getHealth();
    when(health.getNodeHealth(target.member)).thenReturn(peer, null, peer);
    for (int i = 0; i < 4; i++)
      assertFalse(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(i * 3)));
    source.coordinator.hostChanged(false);
    for (int i = 4; i < 6; i++)
      assertFalse(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(i * 3)));
    assertEquals(0, targetConnections);
    assertTrue(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(18)));
    assertFalse(peer.getLocalDatabaseActive());
    assertEquals(1, restoreCalls.get());
    source.coordinator.discardAutomaticRestore();
  }

  @Test public void reverseMismatchAndLostConfirmationCannotReleaseTheRoute() throws Exception {
    NodeHealth peer = createDisagreement();
    source.cluster.deactivate(targetDb, source.localState);
    peer.setLocalDatabaseActive(true);
    ClusterHealth health = source.state.getHealth();
    when(health.getNodeHealth(target.member)).thenReturn(peer, peer, peer, peer, null);
    for (int i = 0; i < 3; i++)
      assertFalse(source.coordinator.allowAutomaticRestore("target", TimeUnit.SECONDS.toNanos(i * 3)));
    verify(source.cluster).activate(targetDb, source.state);
    verify(source.cluster).deactivate(targetDb, source.state);
    assertFalse(peer.getLocalDatabaseActive());
    assertFalse(source.cluster.getBalancer().contains(targetDb));
    assertTrue(source.coordinator.blocksRemoteRoute("target"));
    assertTrue(source.raw.readLock(null).tryLock());
    source.raw.readLock(null).unlock();
    assertEquals(1, restoreCalls.get());
  }

  @Test public void legacyPairKeepsOriginalAutomaticActivationAndUnknownDoesNotDowngrade() throws Exception {
    startPair();
    when(source.state.execute(isA(net.sf.hajdbc.state.health.NodeHealthCommand.class), eq(target.member)))
        .thenReturn(new NodeHealth());
    source.coordinator.discover();
    assertTrue(source.coordinator.usesLegacySync());
    assertTrue(source.coordinator.allowAutomaticRestore("target"));
    stateView = new MembershipSnapshot(source.member, 4, nodes.keySet());
    assertFalse(source.coordinator.usesLegacySync());
    assertFalse(source.coordinator.allowAutomaticRestore("target"));
  }

  @Test public void promotionBeforeLegacyHostLeavesCanCatchUpAfterUpgrade() throws Exception {
    migratingPair = true;
    startPair();
    configureRoutes(false);
    // 模拟旧协议双库相同，旧主让出角色时仍在原视图。
    execute(targetUrl, "DROP TABLE OLD_DATA", "CREATE ALIAS RECOVERY_GATE FOR \"" + getClass().getName() + ".gate\"",
        "CREATE TABLE BUSINESS_DATA(ID INT CHECK (RECOVERY_GATE() = 1))", "INSERT INTO BUSINESS_DATA VALUES(42)");
    when(source.state.execute(isA(net.sf.hajdbc.state.health.NodeHealthCommand.class), eq(target.member)))
        .thenReturn(new NodeHealth());
    source.coordinator.discover();
    assertTrue(source.coordinator.usesLegacySync());
    source.coordinator.hostChanged(true);
    execute(sourceUrl, "INSERT INTO BUSINESS_DATA VALUES(43)");
    assertEquals(0, restoreCalls.get());
    stateView = new MembershipSnapshot(source.member, 4, nodes.keySet());
    when(source.state.execute(isA(net.sf.hajdbc.state.health.NodeHealthCommand.class), eq(target.member)))
        .thenReturn(null);
    source.coordinator.discover();
    assertFalse(source.coordinator.usesLegacySync());
    assertTrue(samplePair());
    synchronize(true);
    assertRows(targetUrl, 42, 43);
    assertEquals(1, restoreCalls.get());
  }

  private static void replay(DatabaseClusterImpl cluster, Node node, java.util.Set<String> ids) throws Exception {
    when(node.state.getActiveDatabases()).thenReturn(ids);
    java.lang.reflect.Method method = DatabaseClusterImpl.class.getDeclaredMethod("recoverDatabase", boolean.class);
    method.setAccessible(true);
    method.invoke(cluster, false);
  }

  /** 只用于测试服务端约束检查暂停，源端初始化时保持关闭。 */
  public static int gate() throws InterruptedException {
    if (pause) { entered.countDown(); if (!proceed.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("Test gate was not released"); }
    return 1;
  }

  private final class Node {
    final String id;
    final Member member = new AddressMember(org.jgroups.util.UUID.randomUUID());
    final Member lockMember = new AddressMember(org.jgroups.util.UUID.randomUUID());
    final DatabaseCluster cluster = mock(DatabaseCluster.class);
    final DistributedStateManager state = mock(DistributedStateManager.class);
    final StateManager localState = mock(StateManager.class);
    final SemaphoreLockManager raw = new SemaphoreLockManager(false);
    DistributedLockManager locks;
    H2RecoveryStore store; H2RecoveryParticipant participant; H2RecoveryCoordinator coordinator;
    Node(String id) { this.id = id; }
    DatabaseClusterImpl restartRoutes() throws Exception {
      DatabaseClusterConfiguration config = mock(DatabaseClusterConfiguration.class);
      java.util.concurrent.ConcurrentMap<String, MockDatabase> dbs = new java.util.concurrent.ConcurrentHashMap<>();
      for (String name : Arrays.asList("source", "target")) {
        MockDatabase db = new MockDatabase(name);
        db.setLocal(id.equals(name));
        dbs.put(name, db);
      }
      when(config.getDatabaseMap()).thenReturn(dbs);
      DatabaseMetaDataCacheFactory factory = mock(DatabaseMetaDataCacheFactory.class);
      when(config.getDatabaseMetaDataCacheFactory()).thenReturn(factory);
      when(factory.createCache(any())).thenReturn(mock(DatabaseMetaDataCache.class));
      DatabaseClusterImpl routes = new DatabaseClusterImpl("cluster", config, null);
      java.lang.reflect.Field field = DatabaseClusterImpl.class.getDeclaredField("balancer");
      field.setAccessible(true);
      field.set(routes, new SimpleBalancerFactory().createBalancer(new java.util.TreeSet<>()));
      field = DatabaseClusterImpl.class.getDeclaredField("stateManager");
      field.setAccessible(true);
      field.set(routes, state);
      when(state.recover()).thenReturn(java.util.Collections.emptyMap());
      when(cluster.activate(any(), any(StateManager.class))).thenAnswer(call -> {
        Database db = (Database) call.getArguments()[0];
        return routes.activate(dbs.get(db.getId()), localState);
      });
      start();
      return routes;
    }
    void start() throws Exception {
      if ("target".equals(id)) {
        ClusterHealth standby = mock(ClusterHealth.class);
        when(state.getHealth()).thenReturn(standby);
        when(standby.getState()).thenReturn(NodeState.ready);
        when(standby.getHost()).thenAnswer(call -> source.member);
        when(cluster.getBalancer()).thenReturn(mock(net.sf.hajdbc.balancer.Balancer.class));
      }
      when(cluster.getDatabase("source")).thenAnswer(invocation -> sourceDb);
      when(cluster.getDatabase("target")).thenAnswer(invocation -> targetDb);
      when(cluster.getDecoder()).thenAnswer(invocation -> decoder);
      when(cluster.getDistributedManager()).thenReturn(state);
      when(state.getExtContext(H2RecoveryCoordinator.class.getName())).thenAnswer(invocation -> coordinator);
      Path directory = (pairDirectory == null ? temporary.getRoot().toPath() : pairDirectory).resolve(id);
      if (!Files.exists(directory)) H2RecoveryStore.initialize(directory, "cluster", id, identities,
          migratingPair ? identities.keySet() : java.util.Collections.singleton("source"));
      store = new H2RecoveryStore(directory, "cluster", id, identities);
      CommandDispatcher dispatcher = mock(CommandDispatcher.class), lockDispatcher = mock(CommandDispatcher.class);
      when(dispatcher.getLocal()).thenReturn(member); when(lockDispatcher.getLocal()).thenReturn(lockMember);
      when(dispatcher.membershipSnapshot()).thenAnswer(invocation -> stateView);
      when(lockDispatcher.membershipSnapshot()).thenAnswer(invocation -> lockView);
      when(state.getDispatcher()).thenReturn(dispatcher); when(state.getDatabaseCluster()).thenReturn(cluster);
      when(state.getLocalStateManager()).thenReturn(localState); when(cluster.getLockManager()).thenReturn(raw);
      CommandDispatcherFactory factory = mock(CommandDispatcherFactory.class);
      when(factory.createCommandDispatcher(anyString(), any(), any(), any())).thenReturn(lockDispatcher);
      locks = new DistributedLockManager(cluster, factory);
      participant = new H2RecoveryParticipant(store, state, locks, id); participant.restoreWriteFences();
      coordinator = new H2RecoveryCoordinator(store, participant, state, locks);
      when(state.executeAll(any())).thenAnswer(invocation -> {
        H2RecoveryCommand command = (H2RecoveryCommand) invocation.getArguments()[0];
        Map<Member, H2RecoveryCommand.Reply> result = new LinkedHashMap<>();
        for (Node node : nodes.values()) {
          if (skipTargetBind && command.action == H2RecoveryCommand.Action.BIND_INPUT && node == target) {
            result.put(node.member, null); continue;
          }
          H2RecoveryCommand copy = net.sf.hajdbc.util.Objects.deserialize(net.sf.hajdbc.util.Objects.serialize(command));
          H2RecoveryCommand.Reply reply = unsupported && node == target ? H2RecoveryCommand.Reply.unsupported(command.target, command.targetIdentity)
              : node.participant.handle(copy);
          result.put(node.member, (missingPrepareReply && command.action == H2RecoveryCommand.Action.PREPARE && node == target)
              || (missingDecisionReply && command.action == H2RecoveryCommand.Action.APPLY_DECISION && node == target) ? null : reply);
        }
        return result;
      });
      SyncMgr sync = mock(SyncMgr.class); when(state.getSyncMgr()).thenReturn(sync);
      when(sync.upload(any(), any(File.class), anyString())).thenAnswer(invocation -> {
        File file = (File) invocation.getArguments()[1]; String path = (String) invocation.getArguments()[2];
        Files.copy(file.toPath(), java.nio.file.Paths.get(path)); return true;
      });
      when(sync.executeOnce(any(), any())).thenAnswer(invocation -> {
        H2RecoveryCommand command = (H2RecoveryCommand) invocation.getArguments()[1]; restoreCalls.incrementAndGet(); lastRestore = command;
        H2RecoveryCommand copy = net.sf.hajdbc.util.Objects.deserialize(net.sf.hajdbc.util.Objects.serialize(command));
        if (asynchronousRestore) {
          physical = executor.submit(() -> target.participant.handle(copy));
          assertTrue("The SQL must really be running before reporting an unknown RPC result", entered.await(10, TimeUnit.SECONDS));
          return null;
        }
        return target.participant.handle(copy);
      });
    }
  }
}
