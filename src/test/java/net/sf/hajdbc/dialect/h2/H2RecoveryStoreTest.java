package net.sf.hajdbc.dialect.h2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** 使用真实目录、记录及 OS 文件锁核验启动装载，不能靠内存活动列表覆盖失败。 */
public class H2RecoveryStoreTest {
  @Rule public TemporaryFolder temporary = new TemporaryFolder();
  private static final String SHA = String.join("", Collections.nCopies(64, "a"));
  private final Map<String, String> identities = new LinkedHashMap<>();

  public H2RecoveryStoreTest() {
    identities.put("source", SHA);
    identities.put("target", SHA.replace('a', 'b'));
  }

  private Path initialize() throws IOException {
    Path path = temporary.getRoot().toPath().resolve("recovery");
    H2RecoveryStore.initialize(path, "cluster", "target", identities, Collections.singleton("source"));
    return path;
  }
  private H2RecoveryStore open(Path path) throws IOException { return new H2RecoveryStore(path, "cluster", "target", identities); }

  @Test public void pendingStandbyCannotElectAfterRestartOrConflictingRetry() throws Exception {
    Path path = initialize();
    String operation = java.util.UUID.randomUUID().toString();
    try (H2RecoveryStore store = open(path)) {
      assertTrue(store.allowsOrdinaryElection());
      assertEquals("IDLE", store.handoffStatus());
      store.armStandby(operation);
      assertFalse(store.allowsOrdinaryElection());
      store.armStandby(operation);
      reject(() -> store.armStandby(java.util.UUID.randomUUID().toString()));
    }
    try (H2RecoveryStore store = open(path)) {
      assertFalse(store.allowsOrdinaryElection());
      assertEquals("STANDBY_PENDING:" + operation, store.handoffStatus());
      assertLocalWritesFenced(H2HandoffWrites.forStore(store, false));
      store.armStandby(operation);
    }
    Files.delete(path.resolve("handoff"));
    reject(() -> open(path));
  }

  @Test public void incompleteHandoffInitializationCannotReopenAsLegacyStore() throws Exception {
    Path path = initialize();
    Files.createFile(path.resolve("handoff"));
    reject(() -> open(path));
  }

  @Test public void restartingSourceWithFeatureDisabledStillRejectsPhysicalWritesAndOrdinaryElection() throws Exception {
    Path path = initialize();
    String operation = java.util.UUID.randomUUID().toString();
    try (H2RecoveryStore store = open(path)) {
      H2HandoffWrites writes = H2HandoffWrites.forStore(store, true);
      store.armSource(1, operation);
      writes.beginSourceDrain(store, operation, writes.revision());
      reject(() -> store.armStandby(operation));
    }
    try (H2RecoveryStore store = open(path)) {
      assertEquals("SOURCE_DRAINING:" + operation, store.handoffStatus());
      assertFalse(store.allowsOrdinaryElection());
      assertFalse(store.allowsActivation(store.getLocalDatabase()));
      assertTrue(store.allowsActivation("source"));
      H2HandoffWrites writes = H2HandoffWrites.forStore(store, false);
      assertNotNull(writes);
      reject(() -> writes.cancelSource(store, 1, operation, () -> fail("restarted drain reopened")));
      assertFalse(writes.trySeal(writes.revision()));
      assertLocalWritesFenced(writes);
    }
  }

  private static void assertLocalWritesFenced(H2HandoffWrites writes) {
    assertNotNull(writes);
    @SuppressWarnings("unchecked")
    net.sf.hajdbc.sql.ProxyFactory<Void, net.sf.hajdbc.MockDatabase, Object, java.sql.SQLException> factory =
        org.mockito.Mockito.mock(net.sf.hajdbc.sql.ProxyFactory.class);
    org.mockito.Mockito.when(factory.getExceptionFactory()).thenReturn(
        net.sf.hajdbc.ExceptionType.SQL.<java.sql.SQLException>getExceptionFactory());
    try {
      writes.connection().track(net.sf.hajdbc.invocation.InvocationStrategies.INVOKE_ON_ALL, false, false)
          .invoke(factory, (database, object) -> { throw new AssertionError("Reached JDBC on fenced member"); });
      fail("Restart must retain write fence");
    } catch (java.sql.SQLException expected) {
      assertTrue(expected.getMessage().contains("sealed"));
    }
  }

  @Test public void firstMigrationBaselineIsLoadedButInactiveTargetIsNotMadeHealthy() throws Exception {
    Path path = initialize();
    try (H2RecoveryStore store = open(path)) {
      assertEquals(identities.keySet(), store.databases());
      assertTrue(store.isEligible("source"));
      assertFalse(store.isEligible("target"));
      assertFalse(store.isEligible("unknown"));
      assertEquals(H2RestoreJournal.State.FAILED, store.target("target").journal.getState());
      assertEquals(H2ActivationIntent.Decision.NONE, store.target("target").intent.snapshot().decision);
    }
    reject(() -> H2RecoveryStore.initialize(path, "cluster", "target", identities, identities.keySet()));
    try (H2RecoveryStore store = open(path)) { assertFalse(store.isEligible("target")); }
  }

  @Test public void restoreRequiresCommitAndRestartRequiresReapplyingTheSameDurableProof() throws Exception {
    Path path = initialize();
    try (H2RecoveryStore store = open(path)) {
      H2RecoveryStore.Target target = store.target("target");
      prepare(target);
      assertFalse(store.isEligible("target"));
      target.journal.openSession(1, "operation");
      target.journal.finish(target.journal.begin(1, "operation", 0, "operation", SHA), true);
      assertFalse(store.isEligible("target"));
      target.intent.commit(1, "operation", 1);
      target.journal.confirmCommitted(target.intent);
      assertFalse(store.isEligible("target"));
      target.intent.applied(1, "operation");
      assertTrue(store.isEligible("target"));
    }
    try (H2RecoveryStore store = open(path)) {
      H2RecoveryStore.Target target = store.target("target");
      assertEquals(H2ActivationIntent.Decision.COMMIT, target.intent.snapshot().decision);
      assertEquals(H2RestoreJournal.State.RESTORED, target.journal.getState());
      assertFalse("A reboot must rebuild local activation before admission", store.isEligible("target"));
      target.journal.confirmCommitted(target.intent);
      assertTrue(store.isEligible("target"));
    }
  }

  @Test public void abortCannotBeOverriddenByOldActiveBaselineOrNewActiveInput() throws Exception {
    Path path = initialize();
    try (H2RecoveryStore store = open(path)) {
      H2RecoveryStore.Target source = store.target("source");
      prepare(source);
      source.intent.decide(1, "operation", H2ActivationIntent.Decision.ABORT);
      source.intent.applied(1, "operation");
      assertFalse(store.isEligible("source"));
    }
    try (H2RecoveryStore store = open(path)) { assertFalse(store.isEligible("source")); }
  }

  @Test public void deletingAnyRecordedFileCannotCreateAFreshHealthyBaseline() throws Exception {
    Path path = initialize();
    Path victim;
    try (java.util.stream.Stream<Path> files = Files.list(path)) {
      victim = files.filter(file -> file.toString().endsWith(".journal")).findFirst().get();
    }
    Files.delete(victim);
    reject(() -> { try (H2RecoveryStore ignored = open(path)) { fail(); } });
    assertFalse("Opening must never recreate a missing record", Files.exists(victim));
    reject(() -> H2RecoveryStore.initialize(path, "cluster", "target", identities, identities.keySet()));
  }

  @Test public void partialMigrationCorruptCatalogAndDifferentConfigurationFailClosed() throws Exception {
    Path path = temporary.getRoot().toPath().resolve("partial");
    Files.createDirectory(path);
    reject(() -> { try (H2RecoveryStore ignored = open(path)) { fail(); } });
    Path complete = initialize();
    Map<String, String> changed = new LinkedHashMap<>(identities);
    changed.put("target", SHA.replace('a', 'c'));
    reject(() -> { try (H2RecoveryStore ignored = new H2RecoveryStore(complete, "cluster", "target", changed)) { fail(); } });
    reject(() -> { try (H2RecoveryStore ignored = new H2RecoveryStore(complete, "other", "target", identities)) { fail(); } });
    Files.write(complete.resolve("catalog"), "version=\\uZZZZ".getBytes("ISO-8859-1"));
    reject(() -> { try (H2RecoveryStore ignored = open(complete)) { fail(); } });
  }

  @Test public void runningPhysicalWorkPreventsStoreOwnershipFromBeingReleased() throws Exception {
    Path path = initialize();
    H2RecoveryStore store = open(path);
    try {
      H2RecoveryStore.Target target = store.target("target");
      target.journal.openSession(1, "operation");
      H2RestoreJournal.Ticket ticket = target.journal.begin(1, "operation", 0, "operation", SHA);
      reject(store::close);
      reject(() -> { try (H2RecoveryStore ignored = open(path)) { fail(); } });
      target.journal.invalidateSession(1, "operation");
      target.journal.finish(ticket, true);
      assertFalse(store.isEligible("target"));
    } finally { store.close(); }
    try (H2RecoveryStore reopened = open(path)) {
      assertEquals(H2RestoreJournal.State.FAILED, reopened.target("target").journal.getState());
    }
  }

  @Test public void failedOpenReleasesAlreadyOpenedRecordLocks() throws Exception {
    Path path = initialize();
    try (H2RecoveryStore first = open(path)) {
      reject(() -> { try (H2RecoveryStore ignored = open(path)) { fail(); } });
      assertTrue(first.isEligible("source"));
    }
    Path missing;
    try (java.util.stream.Stream<Path> files = Files.list(path)) {
      missing = files.filter(file -> file.toString().endsWith(".intent")).reduce((a, b) -> b).get();
    }
    byte[] saved = Files.readAllBytes(missing);
    Files.delete(missing);
    reject(() -> { try (H2RecoveryStore ignored = open(path)) { fail(); } });
    Files.write(missing, saved);
    try (H2RecoveryStore reopened = open(path)) { assertEquals(2, reopened.databases().size()); }
  }

  @Test public void inputRetentionKeepsTheCurrentOperationAndTenOldGroupsWithoutCrossingTargets() throws Exception {
    Path path = initialize();
    try (H2RecoveryStore store = open(path)) {
      prepare(store.target("target"));
      Path current = store.inputPath("target", "operation"); Files.write(current, new byte[] {1});
      Path other = store.inputPath("source", "other"); Files.write(other, new byte[] {2});
      for (int i = 0; i < 13; i++) {
        Path zip = store.inputPath("target", "old-" + i);
        Path script = java.nio.file.Paths.get(zip.toString().substring(0, zip.toString().length() - 4));
        for (Path artifact : Arrays.asList(zip, script)) {
          Files.write(artifact, new byte[] {3});
          Files.setLastModifiedTime(artifact, java.nio.file.attribute.FileTime.fromMillis(1000L + i));
        }
      }
      Path unrelated = current.resolveSibling("unrelated.dump.zip"); Files.write(unrelated, new byte[] {4});
      store.pruneInputs("target");
      assertTrue(Files.exists(current)); assertTrue(Files.exists(other)); assertTrue(Files.exists(unrelated));
      for (int i = 0; i < 13; i++) assertEquals(i >= 3, Files.exists(store.inputPath("target", "old-" + i)));
      try (java.util.stream.Stream<Path> files = Files.list(current.getParent())) { assertEquals(23, files.count()); }
    }
  }

  private static void prepare(H2RecoveryStore.Target target) throws IOException {
    target.intent.prepare(1, "operation", "source-member", "source", "views", SHA,
        new java.util.TreeSet<>(Arrays.asList("source-member", "target-member")));
  }

  @Test public void onlyRecoveryStartedAfterTheStandbyWindowCanQualify() throws Exception {
    Path path = initialize();
    String window = java.util.UUID.randomUUID().toString();
    try (H2RecoveryStore store = open(path)) {
      H2RecoveryStore.Target target = store.target("target");
      commitPair(store, target, 1);
      target.intent.allApplied(1, "restore-1");
      store.armStandby(window);
      reject(() -> store.standbyRecovery(window));
    }
    try (H2RecoveryStore store = open(path)) {
      H2RecoveryStore.Target target = store.target("target");
      target.journal.confirmCommitted(target.intent);
      assertTrue(store.isEligible("target"));
      reject(() -> store.standbyRecovery(window));
      commitPair(store, target, 2);
      reject(() -> store.standbyRecovery(window));
      target.intent.allApplied(2, "restore-2");
      assertEquals(2, store.standbyRecovery(window).epoch);
      reject(() -> store.standbyRecovery(java.util.UUID.randomUUID().toString()));
      assertFalse(store.allowsOrdinaryElection());
    }
  }

  @Test public void sourceRestartRevokesTheExactWindowAndStandbyRevocationSurvivesRetry() throws Exception {
    String first = java.util.UUID.randomUUID().toString(), next = java.util.UUID.randomUUID().toString();
    Path b = initialize(), a = temporary.getRoot().toPath().resolve("source");
    H2RecoveryStore.initialize(a, "cluster", "source", identities, identities.keySet());
    try (H2RecoveryStore source = new H2RecoveryStore(a, "cluster", "source", identities);
         H2RecoveryStore standby = open(b)) {
      source.armSource(1, first);
      standby.armStandby(1, first);
      standby.revokeStandby(1, first);
      reject(() -> standby.standbyRecovery(first));
    }
    try (H2RecoveryStore source = new H2RecoveryStore(a, "cluster", "source", identities);
         H2RecoveryStore standby = open(b)) {
      assertEquals("SOURCE_REVOKED", source.handoffPhase());
      assertFalse(source.allowsActivation("target"));
      assertTrue(source.allowsActivation("source"));
      assertEquals("STANDBY_REVOKED", standby.handoffPhase());
      assertLocalWritesFenced(H2HandoffWrites.forStore(standby, false));
      assertFalse(standby.allowsOrdinaryElection());
      reject(() -> source.beginSourceDrain(first));
      reject(() -> source.armSource(1, first));
      reject(() -> source.armSource(3, next));
      reject(() -> standby.armStandby(2, first));
      source.armSource(2, next);
      standby.armStandby(2, next);
      reject(() -> source.revokeSource(1, first));
      reject(() -> standby.revokeStandby(1, first));
      reject(() -> standby.revokeStandby(2, first));
      assertEquals(2, source.handoffSequence());
      assertEquals(next, standby.handoffOperation());
    }
  }

  @Test public void exactReceiptSurvivesBothRebootsAndCannotBeReplacedByAConflictingDecision() throws Exception {
    Path b = initialize(), a = temporary.getRoot().toPath().resolve("source");
    H2RecoveryStore.initialize(a, "cluster", "source", identities, identities.keySet());
    String op = java.util.UUID.randomUUID().toString(), restore = java.util.UUID.randomUUID().toString();
    H2HandoffReceipt receipt;
    try (H2RecoveryStore source = new H2RecoveryStore(a, "cluster", "source", identities);
         H2RecoveryStore standby = open(b)) {
      source.armSource(1, op);
      standby.armStandby(1, op);
      reject(source::handoffReceipt);
      reject(standby::handoffReceipt);
      for (H2RecoveryStore store : Arrays.asList(source, standby)) {
        // A 的恢复历史和 B 的恢复历史分别计数，A 的旧 epoch 可以大于交权凭据中的 B epoch。
        H2ActivationIntent old = store.target("source").intent;
        old.prepare(12, "pre-window-return", "pre-owner", "target", "pre-view", SHA,
            Collections.singleton("pre-owner"), Collections.emptySet());
        old.decide(12, "pre-window-return", H2ActivationIntent.Decision.ABORT);
        old.applied(12, "pre-window-return");
        old.allApplied(12, "pre-window-return");
        H2RecoveryStore.Target target = store.target("target");
        String peer = SHA.replace('a', 'f');
        target.intent.prepare(1, restore, SHA, "source", SHA + ":7|" + peer + ":9", SHA,
            new java.util.HashSet<>(Arrays.asList(SHA, peer)), store.databases());
        if (store == standby) {
          target.journal.openSession(1, restore);
          target.journal.finish(target.journal.begin(1, restore, 0, restore, SHA), true);
        }
        target.intent.commit(1, restore, 1);
        target.intent.applied(1, restore);
        target.intent.allApplied(1, restore);
      }
      receipt = H2HandoffReceipt.issue("cluster", "source", identities.get("source"), "target",
          identities.get("target"), 1, op, source.sourceRecovery(op));
      reject(() -> source.relinquish(receipt));
      source.beginSourceDrain(op);
      source.relinquish(receipt);
      source.relinquish(receipt);
      reject(() -> source.revokeSource(receipt.sequence, receipt.operation));
      assertFalse(source.allowsActivation("source"));
      reject(() -> source.revokeSource(1, op));
    }
    try (H2RecoveryStore source = new H2RecoveryStore(a, "cluster", "source", identities);
         H2RecoveryStore standby = open(b)) {
      assertFalse(source.allowsOrdinaryElection());
      assertFalse(source.allowsActivation("source"));
      assertEquals(receipt.encode(), source.handoffReceipt().encode());
      source.relinquish(receipt);
      H2HandoffReceipt wrong = H2HandoffReceipt.issue("wrong-cluster", "source", identities.get("source"),
          "target", identities.get("target"), 1, op, standby.target("target").intent.snapshot());
      reject(() -> standby.accept(wrong));
      assertFalse(standby.target("target").journal.isReady());
      standby.accept(receipt);
      assertTrue(standby.target("target").journal.isReady());
      standby.accept(receipt);
      reject(() -> standby.accept(wrong));
      assertEquals("ACCEPTED", standby.handoffPhase());
      assertFalse(standby.allowsOrdinaryElection());
      assertFalse(standby.allowsActivation("source"));
      reject(() -> standby.armStandby(2, java.util.UUID.randomUUID().toString()));
    }
    try (H2RecoveryStore standby = open(b);
         H2RecoveryStore retired = new H2RecoveryStore(a, "cluster", "source", identities)) {
      assertEquals(receipt.encode(), standby.handoffReceipt().encode());
      H2HandoffWrites restarted = H2HandoffWrites.forStore(standby, false);
      assertLocalWritesFenced(restarted);
      standby.accept(receipt);
      assertLocalWritesFenced(restarted);
      reject(() -> restarted.allowAcceptedLocalWrites(standby, java.util.UUID.randomUUID().toString()));
      assertLocalWritesFenced(restarted);
      assertTrue(standby.isEligible("target"));
      assertFalse(standby.allowsActivation("source"));
      reject(() -> retired.confirmRejoin(1, op));
      for (H2RecoveryStore store : Arrays.asList(standby, retired)) {
        assertFalse(store.allowsHandoffApply("source"));
        String oldMember = receipt.owner;
        applyReturningSource(store, 13, oldMember, receipt);
        assertFalse(store.allowsHandoffApply("source"));
        assertFalse(store.allowsActivation("source"));
        String newMember = SHA.replace('a', 'd');
        applyReturningSource(store, 14, newMember, receipt);
        assertFalse(store.allowsHandoffApply("source"));
        assertFalse(store.allowsActivation("source"));
        assertFalse(store.isEligible("source"));
        assertFalse(store.allowsOrdinaryElection());
      }
      assertTrue(retired.isSourceDraining());
      String returnProof = retired.confirmRejoin(1, op);
      assertEquals(returnProof, retired.confirmRejoin(1, op));
      assertFalse(retired.allowsActivation("source"));
      assertFalse(retired.allowsHandoffApply("source"));
      reject(() -> retired.closeStandby(1, op, returnProof));
      reject(() -> standby.closeOwner(1, op, receipt.encode()));
      String ownerDecision = standby.closeOwner(1, op, returnProof);
      assertEquals(ownerDecision, standby.closeOwner(1, op, returnProof));
      reject(() -> retired.armStandby(2, java.util.UUID.randomUUID().toString()));
      assertEquals("OWNER_CLOSING", standby.handoffPhase());
      assertFalse(standby.allowsOrdinaryElection());
      reject(() -> standby.armSource(2, java.util.UUID.randomUUID().toString()));
      assertFalse(retired.allowsOrdinaryElection());
    }
    String reverse = java.util.UUID.randomUUID().toString();
    try (H2RecoveryStore owner = open(b);
         H2RecoveryStore retired = new H2RecoveryStore(a, "cluster", "source", identities)) {
      String returnProof = retired.confirmRejoin(1, op);
      String ownerDecision = owner.closeOwner(1, op, returnProof);
      // 重新入群后，本机 journal 由已有恢复流程重新应用；对方超时也能读取原持久关窗结果。
      retired.target("source").journal.confirmCommitted(retired.target("source").intent);
      retired.closeStandby(1, op, ownerDecision);
      retired.closeStandby(1, op, ownerDecision);
      owner.finishOwner(1, op, returnProof);
      owner.finishOwner(1, op, returnProof);
      assertTrue(owner.allowsOrdinaryElection());
      assertTrue(retired.allowsOrdinaryElection());
      assertTrue(retired.isSourceDraining());
      H2HandoffWrites ordinary = H2HandoffWrites.forStore(retired, true);
      assertLocalWritesFenced(ordinary);
      ordinary.onOrdinaryRole(retired, true);
      try (AutoCloseable ignored = ordinary.beginStartupDdl(retired)) {
        assertTrue(ordinary.recoveryBaseline() >= 0);
      }
      ordinary.onOrdinaryRole(retired, false);
      assertLocalWritesFenced(ordinary);
      reject(() -> retired.armSource(2, reverse));
      reject(() -> owner.armStandby(2, reverse));
      reject(() -> owner.accept(receipt));
      retired.armStandby(2, reverse);
      owner.armSource(2, reverse);
      reject(() -> retired.closeStandby(1, op, ownerDecision));
      reject(() -> owner.closeOwner(1, op, returnProof));
      reject(() -> retired.accept(receipt));
    }
    try (H2RecoveryStore retired = new H2RecoveryStore(a, "cluster", "source", identities)) {
      assertEquals("STANDBY_PENDING", retired.handoffPhase());
      assertEquals(2, retired.handoffSequence());
      assertTrue(retired.isSourceDraining());
      assertFalse(retired.allowsOrdinaryElection());
    }
  }

  private static void applyReturningSource(H2RecoveryStore store, long epoch, String member, H2HandoffReceipt old)
      throws IOException {
    H2RecoveryStore.Target target = store.target("source");
    String id = java.util.UUID.nameUUIDFromBytes(("return:" + epoch).getBytes(java.nio.charset.StandardCharsets.US_ASCII)).toString();
    target.intent.prepare(epoch, id, old.peer, "target", old.peer + ":" + epoch + "|" + member + ":" + epoch,
        SHA, new java.util.HashSet<>(Arrays.asList(member, old.peer)), store.databases());
    assertFalse(store.allowsActivation("source"));
    assertFalse(store.allowsHandoffApply("source"));
    boolean local = store.getLocalDatabase().equals("source");
    if (local) {
      target.journal.openSession(epoch, id);
      target.journal.finish(target.journal.begin(epoch, id, target.journal.getGeneration(), id, SHA), true);
    }
    target.intent.commit(epoch, id, local ? target.journal.getGeneration() : epoch - 12);
    if (local) {
      target.journal.confirmCommitted(target.intent);
      target.journal.invalidateSession(epoch, id);
    }
    assertFalse(store.allowsHandoffApply("source"));
    assertFalse(store.allowsActivation("source"));
    target.intent.applied(epoch, id);
    assertFalse(store.allowsActivation("source"));
    target.intent.allApplied(epoch, id);
  }

  private static void commitPair(H2RecoveryStore store, H2RecoveryStore.Target target, long epoch) throws IOException {
    String id = "restore-" + epoch;
    target.intent.prepare(epoch, id, "source-member", "source", "views", SHA,
        new java.util.TreeSet<>(Arrays.asList("source-member", "target-member")), store.databases());
    target.journal.openSession(epoch, id);
    target.journal.finish(target.journal.begin(epoch, id, target.journal.getGeneration(), id, SHA), true);
    target.intent.commit(epoch, id, target.journal.getGeneration());
    target.journal.confirmCommitted(target.intent);
    target.intent.applied(epoch, id);
    target.journal.invalidateSession(epoch, id);
  }
  @FunctionalInterface private interface Attempt { void run() throws Exception; }
  private static void reject(Attempt attempt) throws Exception {
    try { attempt.run(); fail("Unsafe store operation was accepted"); }
    catch (IOException expected) { }
  }
}
