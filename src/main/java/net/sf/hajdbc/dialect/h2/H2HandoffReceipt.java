package net.sf.hajdbc.dialect.h2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

/** 本地受信交接入口传递的恢复关联信息。旧主隔离必须由该入口另外核实。 */
final class H2HandoffReceipt {
  private static final String VERSION = "h2-handoff-1";
  private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern UUID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
  private static final Pattern VIEWS = Pattern.compile("[0-9a-f]{64}:(?:0|[1-9][0-9]{0,18})\\|[0-9a-f]{64}:(?:0|[1-9][0-9]{0,18})");
  final String cluster, source, sourceIdentity, target, targetIdentity;
  final long sequence, epoch, restoredGeneration;
  final String operation, recoveryOperation, digest, owner, peer, membership;

  private H2HandoffReceipt(String cluster, String source, String sourceIdentity, String target,
      String targetIdentity, long sequence, String operation, long epoch, String recoveryOperation,
      long restoredGeneration, String digest, String owner, String peer, String membership) throws IOException {
    if (!validName(cluster) || !validName(source) || !validName(target) || source.equals(target)
        || !matches(HASH, sourceIdentity) || !matches(HASH, targetIdentity) || sourceIdentity.equals(targetIdentity)
        || sequence <= 0 || epoch <= 0 || restoredGeneration <= 0
        || !matches(UUID, operation) || !matches(UUID, recoveryOperation) || !matches(HASH, digest)
        || !matches(HASH, owner) || !matches(HASH, peer) || owner.equals(peer) || !matches(VIEWS, membership))
      throw new IOException("Invalid H2 planned handoff receipt fields");
    this.cluster = cluster;
    this.source = source;
    this.sourceIdentity = sourceIdentity;
    this.target = target;
    this.targetIdentity = targetIdentity;
    this.sequence = sequence;
    this.operation = operation;
    this.epoch = epoch;
    this.recoveryOperation = recoveryOperation;
    this.restoredGeneration = restoredGeneration;
    this.digest = digest;
    this.owner = owner;
    this.peer = peer;
    this.membership = membership;
  }

  static H2HandoffReceipt issue(String cluster, String source, String sourceIdentity, String target,
      String targetIdentity, long sequence, String operation, H2ActivationIntent.Snapshot proof) throws IOException {
    if (proof == null || proof.decision != H2ActivationIntent.Decision.COMMIT || !proof.finished || !proof.allApplied
        || source == null || target == null || !source.equals(proof.ownerDatabase) || proof.databases.size() != 2
        || !proof.databases.contains(source) || !proof.databases.contains(target) || proof.participants.size() != 2
        || !proof.participants.contains(proof.owner)) throw new IOException("Missing completed two-member H2 recovery");
    String peer = null;
    for (String member : proof.participants) if (!member.equals(proof.owner)) peer = member;
    return new H2HandoffReceipt(cluster, source, sourceIdentity, target, targetIdentity, sequence,
        operation, proof.epoch, proof.operation, proof.restoredGeneration, proof.digest, proof.owner, peer, proof.membership);
  }

  /** 接收端须从当前窗口、数据库配置及本地目标的 intent 提供期望值。 */
  void requireMatches(String cluster, String source, String sourceIdentity, String target, String targetIdentity,
      long sequence, String operation, H2ActivationIntent.Snapshot localProof) throws IOException {
    H2HandoffReceipt expected = issue(cluster, source, sourceIdentity, target, targetIdentity, sequence, operation, localProof);
    if (!expected.encode().equals(encode())) throw new IOException("H2 planned handoff receipt does not match local recovery");
  }

  String encode() {
    String body = String.join("\n", VERSION, cluster, source, sourceIdentity, target, targetIdentity,
        Long.toString(sequence), operation, Long.toString(epoch), recoveryOperation, Long.toString(restoredGeneration),
        digest, owner, peer, membership);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(StandardCharsets.UTF_8));
  }

  static H2HandoffReceipt parse(String value) throws IOException {
    if (value == null || value.isEmpty() || value.length() > 8192) throw new IOException("Invalid H2 handoff receipt length");
    try {
      String[] f = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\n", -1);
      if (f.length != 15 || !VERSION.equals(f[0])) throw new IOException("Unsupported H2 handoff receipt format");
      H2HandoffReceipt receipt = new H2HandoffReceipt(f[1], f[2], f[3], f[4], f[5], Long.parseLong(f[6]),
          f[7], Long.parseLong(f[8]), f[9], Long.parseLong(f[10]), f[11], f[12], f[13], f[14]);
      if (!receipt.encode().equals(value)) throw new IOException("Non-canonical H2 handoff receipt");
      return receipt;
    } catch (IllegalArgumentException e) {
      throw new IOException("Invalid H2 handoff receipt encoding");
    }
  }

  private static boolean validName(String name) {
    if (name == null || name.isEmpty() || name.length() > 256 || !StandardCharsets.UTF_8.newEncoder().canEncode(name)) return false;
    return name.chars().noneMatch(Character::isISOControl);
  }

  private static boolean matches(Pattern pattern, String value) {
    return value != null && pattern.matcher(value).matches();
  }
}
