package net.sf.hajdbc.dialect.h2;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/**
 * 一个本机集群的恢复记录集合。目录位于数据库之外，DROP 不会清除隔离状态。
 * 目录只能显式首次建立；启动打开时不修补缺失记录、不从活动库列表重新推导健康。
 */
public final class H2RecoveryStore implements AutoCloseable {
  private final Path directory;
  private final String cluster;
  private final String localDatabase;
  private final FileChannel channel;
  private final FileLock ownership;
  private final Map<String, Target> targets = new LinkedHashMap<>();
  private boolean closed;
  private enum Phase { IDLE, SOURCE_OPEN, SOURCE_REVOKED, SOURCE_DRAINING, RELINQUISHED,
    STANDBY_PENDING, STANDBY_REVOKED, ACCEPTED, REJOIN_CONFIRMED, OWNER_CLOSING, OWNER_CLOSED, STANDBY_CLOSED, UNCERTAIN }
  private Phase phase = Phase.IDLE;
  private long handoffSequence;
  private String pendingHandoff;
  private H2HandoffReceipt receipt;
  private H2HandoffReceipt rejoinReceipt;
  private boolean inheritedWriteFence;
  private boolean sourceFencedAtStartup;
  private long baselineEpoch;
  private long rejoinBaseline = -1;

  /**
   * 首次迁移的基线必须由启动方在尚未开放服务时提供；普通重启只调用构造函数。
   * 先建目录，再逐个建立记录，最后发布 catalog；中途失败留下不完整目录并拒绝启动。
   */
  public static void initialize(Path directory, String cluster, String localDatabase,
      Map<String, String> identities, Set<String> initiallyActive) throws IOException {
    validate(cluster, localDatabase, identities);
    if (initiallyActive == null || !identities.keySet().containsAll(initiallyActive))
      throw new IOException("Unknown recovery baseline database");
    Files.createDirectory(directory);
    H2RecoveryFiles.forceDirectory(directory.toAbsolutePath().getParent());
    Files.createDirectory(directory.resolve("inputs"));
    Properties catalog = catalog(cluster, localDatabase, identities, initiallyActive);
    for (Map.Entry<String, String> entry : new TreeMap<>(identities).entrySet()) {
      String key = key(entry.getKey());
      H2ActivationIntent.create(directory.resolve(key + ".intent"), entry.getValue());
      H2RestoreJournal.createIsolated(directory.resolve(key + ".journal"), entry.getValue());
    }
    Path pending = directory.resolve("catalog.pending");
    try (FileChannel output = FileChannel.open(pending, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      catalog.store(bytes, null);
      ByteBuffer buffer = ByteBuffer.wrap(bytes.toByteArray());
      while (buffer.hasRemaining()) output.write(buffer);
      output.force(true);
    }
    Files.move(pending, directory.resolve("catalog"), StandardCopyOption.ATOMIC_MOVE);
    H2RecoveryFiles.forceDirectory(directory);
  }

  /** 打开必须成功读取目录清单及每份已登记记录，不能以空文件或新记录替代。 */
  public H2RecoveryStore(Path directory, String cluster, String localDatabase,
      Map<String, String> identities) throws IOException {
    validate(cluster, localDatabase, identities);
    this.directory = directory.toAbsolutePath().normalize();
    this.cluster = cluster;
    this.localDatabase = localDatabase;
    if (!Files.isDirectory(this.directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing H2 recovery directory");
    channel = FileChannel.open(this.directory.resolve("store.lock"), StandardOpenOption.CREATE,
        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    FileLock lock = null;
    try {
      lock = channel.tryLock();
      if (lock == null) throw new IOException("H2 recovery store is already owned");
      Properties stored = loadCatalog();
      if (!Files.isDirectory(this.directory.resolve("inputs"), LinkOption.NOFOLLOW_LINKS))
        throw new IOException("Missing H2 recovery input directory");
      if (!"1".equals(stored.getProperty("version")) || !cluster.equals(stored.getProperty("cluster"))
          || !localDatabase.equals(stored.getProperty("local"))
          || !Integer.toString(identities.size()).equals(stored.getProperty("count")))
        throw new IOException("H2 recovery catalog identity mismatch");
      for (Map.Entry<String, String> entry : new TreeMap<>(identities).entrySet()) {
        String key = key(entry.getKey());
        String baseline = stored.getProperty(key + ".active");
        if (!entry.getKey().equals(stored.getProperty(key + ".id"))
            || !entry.getValue().equals(stored.getProperty(key + ".identity"))
            || !("true".equals(baseline) || "false".equals(baseline)))
          throw new IOException("H2 recovery target identity mismatch");
        targets.put(entry.getKey(), openTarget(key, entry.getValue(), Boolean.parseBoolean(baseline)));
      }
      loadHandoff(stored);
    } catch (IOException | RuntimeException | Error failure) {
      closeTargets(failure);
      if (lock != null) try { lock.release(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
      try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
      if (failure instanceof OverlappingFileLockException) throw new IOException("H2 recovery store is already owned", failure);
      throw failure;
    }
    ownership = lock;
  }

  private Target openTarget(String key, String identity, boolean baseline) throws IOException {
    H2ActivationIntent intent = new H2ActivationIntent(directory.resolve(key + ".intent"), identity);
    try {
      return new Target(identity, baseline, intent, new H2RestoreJournal(directory.resolve(key + ".journal"), identity));
    } catch (IOException | RuntimeException | Error failure) {
      try { intent.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }

  public synchronized Target target(String database) throws IOException {
    if (closed) throw new IOException("H2 recovery store is closed");
    Target target = targets.get(database);
    if (target == null) throw new IOException("Unknown H2 recovery target");
    return target;
  }

  public synchronized Set<String> databases() { return Collections.unmodifiableSet(new java.util.LinkedHashSet<>(targets.keySet())); }
  public String getLocalDatabase() { return localDatabase; }

  private void loadHandoff(Properties catalog) throws IOException {
    Path record = directory.resolve("handoff");
    String format = catalog.getProperty("handoff.version");
    if (format == null && Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) return;
    if (!"1".equals(format) || targets.size() != 2 || !Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)
        || Files.size(record) > 12288) throw new IOException("Incomplete H2 handoff record");
    String value = new String(Files.readAllBytes(record), java.nio.charset.StandardCharsets.US_ASCII);
    int separator = value.lastIndexOf('\n');
    if (separator < 0 || !key(value.substring(0, separator)).equals(value.substring(separator + 1)))
      throw new IOException("Invalid H2 handoff record checksum");
    String[] fields = value.substring(0, separator).split("\n", -1);
    if (fields.length != 10 || !target(localDatabase).identity.equals(fields[0])
        || !target(peerDatabase()).identity.equals(fields[1])) throw new IOException("Invalid H2 handoff database identity");
    try {
      phase = Phase.valueOf(fields[2]);
      handoffSequence = Long.parseLong(fields[3]);
      baselineEpoch = Long.parseLong(fields[5]);
      rejoinBaseline = Long.parseLong(fields[6]);
    } catch (IllegalArgumentException failure) { throw new IOException("Invalid H2 handoff record", failure); }
    if (phase == Phase.IDLE || phase == Phase.UNCERTAIN || handoffSequence <= 0 || baselineEpoch < 0)
      throw new IOException("Invalid H2 handoff generation");
    pendingHandoff = fields[4];
    validateHandoffId(pendingHandoff);
    if (!"0".equals(fields[9]) && !"1".equals(fields[9])) throw new IOException("Invalid H2 source write fence");
    inheritedWriteFence = "1".equals(fields[9]);
    if (inheritedWriteFence && phase != Phase.STANDBY_PENDING && phase != Phase.STANDBY_REVOKED)
      throw new IOException("Unexpected prior H2 source fence");
    if (hasDecision()) {
      if (rejoinBaseline < 0) throw new IOException("Invalid H2 rejoin baseline");
      receipt = H2HandoffReceipt.parse(fields[7]);
      checkScope(receipt, phase == Phase.RELINQUISHED || phase == Phase.REJOIN_CONFIRMED || phase == Phase.STANDBY_CLOSED);
    } else if (!fields[7].isEmpty() || rejoinBaseline != -1) throw new IOException("Unexpected H2 handoff receipt");
    if (hasRejoinDecision()) {
      rejoinReceipt = H2HandoffReceipt.parse(fields[8]);
      validateRejoinScope(rejoinReceipt);
    } else if (!fields[8].isEmpty()) throw new IOException("Unexpected H2 handoff rejoin proof");
    sourceFencedAtStartup = phase == Phase.SOURCE_DRAINING;
    // 原进程的连续双写证据已经丢失，即使库当前健康也要另开一轮。
    if (phase == Phase.SOURCE_OPEN) persist(Phase.SOURCE_REVOKED, handoffSequence, pendingHandoff, baselineEpoch, null);
  }

  private String peerDatabase() throws IOException {
    if (targets.size() == 2) for (String id : targets.keySet()) if (!id.equals(localDatabase)) return id;
    throw new IOException("H2 planned handoff requires exactly two databases");
  }

  private static void validateHandoffId(String operation) throws IOException {
    if (operation == null || !operation.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
      throw new IOException("Invalid H2 handoff operation");
  }

  synchronized long handoffSequence() { return handoffSequence; }
  synchronized String handoffOperation() { return pendingHandoff; }
  synchronized String handoffPhase() { return closed ? "UNAVAILABLE" : phase.name(); }

  synchronized void armStandby(String operation) throws IOException {
    armStandby(phase == Phase.IDLE ? 1 : handoffSequence, operation);
  }

  synchronized void armStandby(long sequence, String operation) throws IOException {
    openWindow(Phase.STANDBY_PENDING, sequence, operation);
  }

  synchronized void armSource(long sequence, String operation) throws IOException {
    openWindow(Phase.SOURCE_OPEN, sequence, operation);
  }

  private void openWindow(Phase next, long sequence, String operation) throws IOException {
    validateHandoffId(operation);
    String peer = peerDatabase();
    if (closed || phase == Phase.UNCERTAIN) throw new IOException("H2 handoff store unavailable");
    if (sequence == handoffSequence && operation.equals(pendingHandoff) && next == phase) return;
    Phase revoked = next == Phase.SOURCE_OPEN ? Phase.SOURCE_REVOKED : Phase.STANDBY_REVOKED;
    Phase completed = next == Phase.SOURCE_OPEN ? Phase.OWNER_CLOSED : Phase.STANDBY_CLOSED;
    if ((phase != Phase.IDLE && phase != revoked && phase != completed) || handoffSequence == Long.MAX_VALUE
        || sequence != handoffSequence + 1 || operation.equals(pendingHandoff))
      throw new IOException("Stale or conflicting H2 handoff window");
    String recovering = next == Phase.SOURCE_OPEN ? peer : localDatabase;
    persist(next, sequence, operation, target(recovering).intent.snapshot().epoch, null);
  }

  synchronized void revokeSource(long sequence, String operation) throws IOException {
    // 重启后的 DRAINING 没有原进程的写入/签发证据，不能据此恢复旧主写权。
    Phase expected = phase == Phase.SOURCE_DRAINING && !sourceFencedAtStartup ? Phase.SOURCE_DRAINING : Phase.SOURCE_OPEN;
    revoke(sequence, operation, expected, Phase.SOURCE_REVOKED);
  }

  synchronized void revokeStandby(long sequence, String operation) throws IOException {
    revoke(sequence, operation, Phase.STANDBY_PENDING, Phase.STANDBY_REVOKED);
  }

  private void revoke(long sequence, String operation, Phase expected, Phase revoked) throws IOException {
    requireWindow(sequence, operation);
    if (phase == revoked) return;
    if (phase != expected) throw new IOException("H2 handoff is not revocable from its current state");
    persist(revoked, sequence, operation, baselineEpoch, null);
  }

  private void requireWindow(long sequence, String operation) throws IOException {
    if (closed || phase == Phase.UNCERTAIN || operation == null || !operation.equals(pendingHandoff)
        || sequence != handoffSequence) throw new IOException("Wrong H2 handoff window");
  }

  synchronized void beginSourceDrain(String operation) throws IOException {
    requireWindow(handoffSequence, operation);
    if (phase == Phase.SOURCE_DRAINING && !sourceFencedAtStartup) return;
    if (phase != Phase.SOURCE_OPEN) throw new IOException("H2 source is not qualified to begin closing writes");
    persist(Phase.SOURCE_DRAINING, handoffSequence, operation, baselineEpoch, null);
  }

  synchronized H2ActivationIntent.Snapshot standbyRecovery(String operation) throws IOException {
    requireWindow(handoffSequence, operation);
    if (phase != Phase.STANDBY_PENDING && phase != Phase.ACCEPTED && phase != Phase.OWNER_CLOSING)
      throw new IOException("No matching standby H2 handoff");
    return freshRecovery(localDatabase, peerDatabase());
  }

  synchronized H2ActivationIntent.Snapshot sourceRecovery(String operation) throws IOException {
    requireWindow(handoffSequence, operation);
    if ((phase != Phase.SOURCE_OPEN && phase != Phase.SOURCE_DRAINING) || sourceFencedAtStartup)
      throw new IOException("No matching live source H2 handoff");
    return freshRecovery(peerDatabase(), localDatabase);
  }

  private H2ActivationIntent.Snapshot freshRecovery(String database, String owner) throws IOException {
    H2ActivationIntent.Snapshot proof = target(database).intent.snapshot();
    if (proof.epoch <= baselineEpoch || !proof.allApplied || !proof.finished
        || proof.decision != H2ActivationIntent.Decision.COMMIT || !proof.databases.equals(databases())
        || !owner.equals(proof.ownerDatabase) || !isEligible(database))
      throw new IOException("No fresh two-member H2 recovery commit for handoff");
    return proof;
  }

  private void checkScope(H2HandoffReceipt value, boolean source) throws IOException {
    if (value == null) throw new IOException("Missing H2 handoff receipt");
    requireWindow(value.sequence, value.operation);
    String from = source ? localDatabase : peerDatabase(), to = source ? peerDatabase() : localDatabase;
    if (!cluster.equals(value.cluster) || !from.equals(value.source) || !to.equals(value.target)
        || !target(from).identity.equals(value.sourceIdentity) || !target(to).identity.equals(value.targetIdentity)
        || value.epoch <= baselineEpoch) throw new IOException("H2 handoff receipt scope mismatch");
  }

  synchronized void relinquish(H2HandoffReceipt value) throws IOException {
    checkScope(value, true);
    if (phase == Phase.RELINQUISHED && receipt.encode().equals(value.encode())) return;
    if (phase != Phase.SOURCE_DRAINING || sourceFencedAtStartup)
      throw new IOException("Source cannot relinquish write authority");
    value.requireMatches(cluster, localDatabase, target(localDatabase).identity, peerDatabase(),
        target(peerDatabase()).identity, handoffSequence, pendingHandoff, sourceRecovery(pendingHandoff));
    persist(Phase.RELINQUISHED, handoffSequence, pendingHandoff, baselineEpoch, value);
  }

  /** 外部隔离确认由受信调用端核实；本机只接受与已落盘的本轮恢复完全相符的凭据。 */
  synchronized void accept(H2HandoffReceipt value) throws IOException {
    checkScope(value, false);
    if (phase != Phase.STANDBY_PENDING && phase != Phase.ACCEPTED && phase != Phase.OWNER_CLOSING)
      throw new IOException("H2 standby is not eligible for acceptance");
    Target local = target(localDatabase);
    // 重启把 READY 退回 RESTORED。先逐项匹配本轮凭据，再用既有 journal 校验重建本地资格。
    value.requireMatches(cluster, peerDatabase(), target(peerDatabase()).identity, localDatabase,
        local.identity, handoffSequence, pendingHandoff, local.intent.snapshot());
    local.journal.confirmCommitted(local.intent);
    value.requireMatches(cluster, peerDatabase(), target(peerDatabase()).identity, localDatabase,
        target(localDatabase).identity, handoffSequence, pendingHandoff, standbyRecovery(pendingHandoff));
    if (phase == Phase.ACCEPTED || phase == Phase.OWNER_CLOSING) {
      if (!receipt.encode().equals(value.encode())) throw new IOException("Conflicting accepted H2 handoff");
      return;
    }
    persist(Phase.ACCEPTED, handoffSequence, pendingHandoff, baselineEpoch, value);
  }

  synchronized H2HandoffReceipt handoffReceipt() throws IOException {
    if (closed || !hasDecision())
      throw new IOException("No durable H2 handoff decision");
    return receipt;
  }

  private boolean hasRejoinDecision() {
    return phase == Phase.REJOIN_CONFIRMED || phase == Phase.OWNER_CLOSING || phase == Phase.OWNER_CLOSED || phase == Phase.STANDBY_CLOSED;
  }

  private boolean hasDecision() {
    return phase == Phase.RELINQUISHED || phase == Phase.ACCEPTED || hasRejoinDecision();
  }

  private void validateRejoinScope(H2HandoffReceipt proof) throws IOException {
    if (!cluster.equals(proof.cluster) || !receipt.target.equals(proof.source) || !receipt.source.equals(proof.target)
        || !receipt.targetIdentity.equals(proof.sourceIdentity) || !receipt.sourceIdentity.equals(proof.targetIdentity)
        || handoffSequence != proof.sequence || !pendingHandoff.equals(proof.operation)
        || proof.epoch <= rejoinBaseline || receipt.owner.equals(proof.owner) || receipt.owner.equals(proof.peer)
        || receipt.membership.equals(proof.membership) || receipt.recoveryOperation.equals(proof.recoveryOperation))
      throw new IOException("Invalid H2 returning member proof");
  }

  private H2HandoffReceipt currentRejoinProof() throws IOException {
    if (!hasCompletedRejoinRecovery()) throw new IOException("H2 source has not rejoined with a fresh completed restore");
    H2HandoffReceipt proof = H2HandoffReceipt.issue(cluster, receipt.target, receipt.targetIdentity,
        receipt.source, receipt.sourceIdentity, handoffSequence, pendingHandoff, target(receipt.source).intent.snapshot());
    validateRejoinScope(proof);
    return proof;
  }

  /** 旧 A 的受限实例确认旧清理收口并在双方完成新恢复后，先持久确认本轮重入。 */
  synchronized String confirmRejoin(long sequence, String operation) throws IOException {
    requireWindow(sequence, operation);
    if (phase == Phase.REJOIN_CONFIRMED || phase == Phase.STANDBY_CLOSED) return rejoinReceipt.encode();
    if (phase != Phase.RELINQUISHED) throw new IOException("Only the retired H2 source may confirm rejoin");
    H2HandoffReceipt proof = currentRejoinProof();
    persist(Phase.REJOIN_CONFIRMED, sequence, operation, baselineEpoch, receipt, proof);
    return proof.encode();
  }

  /** 当前写主 B 消费来自本轮旧主 A 的持久确认。编排须核实回复来自精确的重入实例。 */
  synchronized String closeOwner(long sequence, String operation, String peerProof) throws IOException {
    if (phase == Phase.OWNER_CLOSED) {
      requireWindow(sequence, operation);
      if (!rejoinReceipt.encode().equals(peerProof)) throw new IOException("Stale H2 owner decision");
    } else closeWindow(sequence, operation, peerProof, Phase.ACCEPTED, Phase.OWNER_CLOSING);
    return "OWNER_CLOSED." + rejoinReceipt.encode();
  }

  synchronized void finishOwner(long sequence, String operation, String peerProof) throws IOException {
    closeWindow(sequence, operation, peerProof, Phase.OWNER_CLOSING, Phase.OWNER_CLOSED);
  }

  synchronized String rejoiningTarget() {
    return !closed && (phase == Phase.ACCEPTED || phase == Phase.OWNER_CLOSING) ? receipt.source : null;
  }

  synchronized String rejoinedOwner() {
    return !closed && phase == Phase.STANDBY_CLOSED ? receipt.target : null;
  }

  synchronized boolean rejoinStarted(String database) throws IOException {
    return !closed && isRejoiningSource(database) && target(database).intent.snapshot().epoch > rejoinBaseline;
  }

  synchronized String durableRejoinProof() {
    return !closed && hasRejoinDecision() ? rejoinReceipt.encode() : null;
  }

  synchronized String durableReceipt() { return !closed && hasDecision() ? receipt.encode() : null; }

  synchronized boolean requiresRejoinPrepare(String database) {
    return !closed && isRejoiningSource(database)
        && (phase == Phase.RELINQUISHED || phase == Phase.ACCEPTED || phase == Phase.REJOIN_CONFIRMED || phase == Phase.OWNER_CLOSING);
  }

  synchronized boolean requiresRejoinFence(String database) throws IOException {
    return (phase == Phase.ACCEPTED || phase == Phase.RELINQUISHED || phase == Phase.REJOIN_CONFIRMED
        || phase == Phase.OWNER_CLOSING) && rejoinStarted(database);
  }

  /** 旧主 A 消费同轮 B 已持久关窗的确认；本地仅可作为备库参加下一轮。 */
  synchronized void closeStandby(long sequence, String operation, String ownerDecision) throws IOException {
    String prefix = "OWNER_CLOSED.";
    if (ownerDecision == null || !ownerDecision.startsWith(prefix)) throw new IOException("Missing H2 owner close decision");
    closeWindow(sequence, operation, ownerDecision.substring(prefix.length()), Phase.REJOIN_CONFIRMED, Phase.STANDBY_CLOSED);
  }

  private void closeWindow(long sequence, String operation, String peerProof, Phase previous, Phase next) throws IOException {
    requireWindow(sequence, operation);
    if (phase == next && rejoinReceipt.encode().equals(peerProof)) return;
    if (phase != previous) throw new IOException("H2 handoff cannot close from current state");
    H2HandoffReceipt local = currentRejoinProof();
    if (!local.encode().equals(peerProof) || (rejoinReceipt != null && !rejoinReceipt.encode().equals(peerProof)))
      throw new IOException("H2 peer close proof differs from durable local recovery");
    persist(next, sequence, operation, baselineEpoch, receipt, local);
  }

  /** 整份决议先刷盘再公布。目录强制写入返回失败时，当前进程一直按不确定处理。 */
  private void persist(Phase next, long sequence, String operation, long baseline, H2HandoffReceipt evidence) throws IOException {
    persist(next, sequence, operation, baseline, evidence, null);
  }

  private void persist(Phase next, long sequence, String operation, long baseline, H2HandoffReceipt evidence,
      H2HandoffReceipt rejoin) throws IOException {
    boolean first = phase == Phase.IDLE;
    long rejoinEpoch = evidence == null ? -1 : receipt == null ? target(evidence.source).intent.snapshot().epoch : rejoinBaseline;
    boolean retainFence = (phase == Phase.STANDBY_CLOSED || inheritedWriteFence)
        && (next == Phase.STANDBY_PENDING || next == Phase.STANDBY_REVOKED);
    String body = String.join("\n", target(localDatabase).identity, target(peerDatabase()).identity,
        next.name(), Long.toString(sequence), operation, Long.toString(baseline), Long.toString(rejoinEpoch),
        evidence == null ? "" : evidence.encode(), rejoin == null ? "" : rejoin.encode(), retainFence ? "1" : "0");
    phase = Phase.UNCERTAIN;
    byte[] bytes = (body + "\n" + key(body)).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    Path record = directory.resolve("handoff");
    if (first) {
      try (FileChannel file = FileChannel.open(record, StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { writeAndForce(file, bytes); }
      H2RecoveryFiles.forceDirectory(directory);
      Properties catalog = loadCatalog();
      catalog.setProperty("handoff.version", "1");
      ByteArrayOutputStream encoded = new ByteArrayOutputStream();
      catalog.store(encoded, null);
      replaceAndForce(directory.resolve("catalog"), encoded.toByteArray());
    } else {
      replaceAndForce(record, bytes);
    }
    phase = next;
    handoffSequence = sequence;
    pendingHandoff = operation;
    baselineEpoch = baseline;
    rejoinBaseline = rejoinEpoch;
    receipt = evidence;
    rejoinReceipt = rejoin;
    inheritedWriteFence = retainFence;
  }

  private void replaceAndForce(Path file, byte[] bytes) throws IOException {
    Path pending = Files.createTempFile(directory, "handoff-", ".pending");
    try {
      try (FileChannel channel = FileChannel.open(pending, StandardOpenOption.WRITE)) { writeAndForce(channel, bytes); }
      Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      H2RecoveryFiles.forceDirectory(directory);
    } finally { Files.deleteIfExists(pending); }
  }

  private static void writeAndForce(FileChannel file, byte[] bytes) throws IOException {
    ByteBuffer buffer = ByteBuffer.wrap(bytes);
    while (buffer.hasRemaining()) file.write(buffer);
    file.force(true);
  }

  synchronized boolean allowsOrdinaryElection() {
    return !closed && (phase == Phase.IDLE || phase == Phase.SOURCE_OPEN || phase == Phase.SOURCE_REVOKED
        || phase == Phase.OWNER_CLOSED || phase == Phase.STANDBY_CLOSED);
  }

  synchronized boolean isSourceDraining() {
    return inheritedWriteFence || phase == Phase.SOURCE_DRAINING || phase == Phase.RELINQUISHED
        || phase == Phase.REJOIN_CONFIRMED || phase == Phase.STANDBY_CLOSED || phase == Phase.UNCERTAIN;
  }

  synchronized boolean allowsActivation(String database) {
    if (closed || phase == Phase.UNCERTAIN) return false;
    // 数据恢复与按同一数据库 ID 恢复路由是两个决定。旧 A 的受限重入尚未确认时，
    // 即使新恢复的 COMMIT 在两端都已应用，也不能把旧 A 放回业务路由。
    if (isRejoiningSource(database))
      return (phase == Phase.OWNER_CLOSED || phase == Phase.STANDBY_CLOSED) && hasCompletedRejoinRecovery();
    boolean local = localDatabase.equals(database);
    if (local) return !sourceFencedAtStartup && phase != Phase.RELINQUISHED;
    return phase != Phase.ACCEPTED && phase != Phase.SOURCE_REVOKED;
  }

  /** 调用端必须同时验证 participant.isApplying(database)。本方法本身不能授权普通激活。 */
  synchronized boolean allowsHandoffApply(String database) {
    if (!closed && phase == Phase.OWNER_CLOSING && isRejoiningSource(database)) return hasCompletedRejoinRecovery();
    return allowsActivation(database);
  }

  private boolean isRejoiningSource(String database) {
    return hasDecision() && receipt.source.equals(database);
  }

  private boolean hasCompletedRejoinRecovery() {
    try {
      Target returning = target(receipt.source);
      H2ActivationIntent.Snapshot proof = returning.intent.snapshot();
      return proof.epoch > rejoinBaseline && proof.restoredGeneration > 0
          && proof.decision == H2ActivationIntent.Decision.COMMIT
          && proof.finished && proof.allApplied
          && !receipt.recoveryOperation.equals(proof.operation) && !receipt.membership.equals(proof.membership)
          && receipt.target.equals(proof.ownerDatabase) && proof.databases.equals(databases())
          && proof.participants.size() == 2 && proof.participants.contains(proof.owner)
          && !proof.participants.contains(receipt.owner)
          && (!localDatabase.equals(receipt.source) || matchesReadyJournal(returning));
    } catch (IOException | RuntimeException error) { return false; }
  }

  private static boolean matchesReadyJournal(Target target) throws IOException {
    synchronized (target.journal) {
      if (!target.journal.isReady()) return false;
      target.journal.confirmCommitted(target.intent);
      return true;
    }
  }

  synchronized String handoffStatus() {
    if (closed) return "UNAVAILABLE";
    return pendingHandoff == null ? phase.name() : phase.name() + ":" + pendingHandoff;
  }

  /** 同一操作有固定文件名，不把对端路径按本机 OS 重新拼接。根目录始终由接收端决定。 */
  public synchronized Path inputPath(String database, String operation) throws IOException {
    target(database);
    if (operation == null || operation.isEmpty() || operation.length() > 256) throw new IOException("Invalid H2 recovery operation");
    return directory.resolve("inputs").resolve(key(database) + "-" + key(operation) + ".dump.zip");
  }

  /** 仅回收本目标已命名的旧制品组，保留当前记录和最近十组，不扫描其他目录。 */
  public synchronized void pruneInputs(String database) throws IOException {
    Target target = target(database);
    String prefix = key(database) + "-";
    String retained = target.intent.snapshot().operation;
    String current = retained.isEmpty() ? "" : key(retained);
    Map<String, java.util.List<Path>> groups = new java.util.HashMap<>();
    Map<String, Long> modified = new java.util.HashMap<>();
    try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(directory.resolve("inputs"), prefix + "*")) {
      for (Path file : files) {
        String suffix = file.getFileName().toString().substring(prefix.length());
        if (!suffix.matches("[0-9a-f]{64}\\.dump(?:\\.zip(?:\\.tmp)?)?")) continue;
        java.nio.file.attribute.BasicFileAttributes attrs = Files.readAttributes(file,
            java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile()) continue;
        String operation = suffix.substring(0, 64);
        if (operation.equals(current)) continue;
        groups.computeIfAbsent(operation, ignored -> new java.util.ArrayList<>()).add(file);
        modified.put(operation, Math.max(modified.getOrDefault(operation, Long.MIN_VALUE), attrs.lastModifiedTime().toMillis()));
      }
    }
    java.util.List<String> sorted = new java.util.ArrayList<>(groups.keySet());
    sorted.sort(java.util.Comparator.<String>comparingLong(modified::get).reversed().thenComparing(java.util.Comparator.naturalOrder()));
    for (int i = 10; i < sorted.size(); i++) for (Path file : groups.get(sorted.get(i))) Files.deleteIfExists(file);
  }

  /** 只有原始基线或本地已应用的明确 COMMIT 可通过；文件故障始终拒绝。 */
  synchronized boolean allowsLegacySync() {
    if (closed || phase != Phase.IDLE) return false;
    try {
      for (Target target : targets.values()) {
        if (target.intent.snapshot().epoch != 0 || target.journal.getGeneration() != 0) return false;
      }
    } catch (IOException unreadable) { return false; }
    return true;
  }

  public synchronized boolean isEligible(String database) {
    if (!allowsActivation(database)) return false;
    try {
      Target target = target(database);
      H2ActivationIntent.Snapshot record = target.intent.snapshot();
      if (record.decision == H2ActivationIntent.Decision.NONE) return target.initiallyActive;
      return record.finished && record.decision == H2ActivationIntent.Decision.COMMIT
          && (!localDatabase.equals(database) || target.journal.isReady());
    } catch (IOException | RuntimeException failure) { return false; }
  }

  /** 物理执行未结束时必须保留所有记录及文件锁，调用方可以在收口后再次关闭。 */
  @Override public synchronized void close() throws IOException {
    if (closed) return;
    for (Target target : targets.values())
      if (target.journal.isRunning()) throw new IOException("H2 physical restore is still running");
    closed = true;
    IOException failure = new IOException("Unable to close H2 recovery store");
    closeTargets(failure);
    try { ownership.release(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
    try { channel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
    if (failure.getSuppressed().length > 0) throw failure;
  }

  private void closeTargets(Throwable failure) {
    for (Target target : targets.values()) {
      try { target.journal.close(); } catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
      try { target.intent.close(); } catch (IOException | RuntimeException cleanup) { failure.addSuppressed(cleanup); }
    }
  }

  private Properties loadCatalog() throws IOException {
    Path catalog = directory.resolve("catalog");
    if (!Files.isRegularFile(catalog, LinkOption.NOFOLLOW_LINKS) || Files.size(catalog) > 65536)
      throw new IOException("Missing or invalid H2 recovery catalog");
    Properties result = new Properties();
    try { result.load(new ByteArrayInputStream(Files.readAllBytes(catalog))); }
    catch (IllegalArgumentException malformed) { throw new IOException("Malformed H2 recovery catalog", malformed); }
    return result;
  }

  private static Properties catalog(String cluster, String local, Map<String, String> identities, Set<String> active) {
    Properties p = new Properties();
    p.setProperty("version", "1"); p.setProperty("cluster", cluster); p.setProperty("local", local);
    p.setProperty("count", Integer.toString(identities.size()));
    for (Map.Entry<String, String> entry : identities.entrySet()) {
      String key = key(entry.getKey());
      p.setProperty(key + ".id", entry.getKey());
      p.setProperty(key + ".identity", entry.getValue());
      p.setProperty(key + ".active", Boolean.toString(active.contains(entry.getKey())));
    }
    return p;
  }

  private static void validate(String cluster, String local, Map<String, String> identities) throws IOException {
    if (cluster == null || cluster.isEmpty() || cluster.length() > 256 || local == null || identities == null
        || identities.isEmpty() || identities.size() > 64 || !identities.containsKey(local))
      throw new IOException("Invalid H2 recovery store identity");
    for (Map.Entry<String, String> entry : identities.entrySet()) {
      if (entry.getKey() == null || entry.getKey().isEmpty() || entry.getKey().length() > 256
          || entry.getValue() == null || !entry.getValue().matches("[0-9a-f]{64}"))
        throw new IOException("Invalid H2 recovery database identity");
    }
  }

  /** 文件名不使用数据库 id 原文，避免路径分隔符和配置内容泄露。 */
  private static String key(String database) {
    try {
      byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
          .digest(database.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      StringBuilder key = new StringBuilder(64);
      for (byte value : digest) key.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
      return key.toString();
    } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  /** 每个目标共享一个串行监视器；SQL 执行必须在退出该监视器后进行。 */
  public static final class Target {
    public final String identity;
    public final H2ActivationIntent intent;
    public final H2RestoreJournal journal;
    private final boolean initiallyActive;
    private Target(String identity, boolean baseline, H2ActivationIntent intent, H2RestoreJournal journal) {
      this.identity = identity; this.initiallyActive = baseline; this.intent = intent; this.journal = journal;
    }
  }
}
