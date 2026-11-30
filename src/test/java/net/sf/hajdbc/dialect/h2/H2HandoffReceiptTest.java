package net.sf.hajdbc.dialect.h2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class H2HandoffReceiptTest {
  @Rule public final TemporaryFolder files = new TemporaryFolder();
  private static final String CLUSTER = "集群1", SOURCE = "原主", TARGET = "备机";
  private static final String HANDOFF = "30367bd4-da08-4649-a089-695727d50f85";
  private static final String RESTORE = "92d904cb-b2d4-4721-a3b3-77fc8af58a28";
  private static final String OWNER = hex('1'), PEER = hex('2'), SOURCE_ID = hex('a'), TARGET_ID = hex('b');
  private static final String VIEWS = OWNER + ":10|" + PEER + ":12";
  private static final int EPOCH = 7, GENERATION = 10;

  private static String hex(char c) {
    char[] chars = new char[64];
    Arrays.fill(chars, c);
    return new String(chars);
  }

  private H2ActivationIntent prepared() throws Exception {
    Path path = files.getRoot().toPath().resolve("restore.intent");
    H2ActivationIntent.create(path, TARGET_ID);
    H2ActivationIntent record = new H2ActivationIntent(path, TARGET_ID);
    Set<String> members = new HashSet<>(Arrays.asList(PEER, OWNER));
    Set<String> databases = new HashSet<>(Arrays.asList(TARGET, SOURCE));
    record.prepare(EPOCH, RESTORE, OWNER, SOURCE, VIEWS, hex('c'), members, databases);
    return record;
  }

  private static H2ActivationIntent.Snapshot complete(H2ActivationIntent record) throws Exception {
    record.commit(EPOCH, RESTORE, GENERATION);
    record.applied(EPOCH, RESTORE);
    record.allApplied(EPOCH, RESTORE);
    return record.snapshot();
  }

  private static H2HandoffReceipt issue(H2ActivationIntent.Snapshot proof) throws IOException {
    return H2HandoffReceipt.issue(CLUSTER, SOURCE, SOURCE_ID, TARGET, TARGET_ID, 1, HANDOFF, proof);
  }

  private static void verify(H2HandoffReceipt receipt, H2ActivationIntent.Snapshot proof) throws IOException {
    receipt.requireMatches(CLUSTER, SOURCE, SOURCE_ID, TARGET, TARGET_ID, 1, HANDOFF, proof);
  }

  private interface Checked { void run() throws Exception; }
  private static void reject(Checked work) throws Exception {
    try { work.run(); fail("Accepted invalid handoff evidence"); }
    catch (IOException expected) { }
  }

  @Test public void onlyCompleteTwoMemberCommitCanIssueAReceipt() throws Exception {
    try (H2ActivationIntent record = prepared()) {
      reject(() -> issue(record.snapshot()));
      record.commit(EPOCH, RESTORE, GENERATION);
      reject(() -> issue(record.snapshot()));
      record.applied(EPOCH, RESTORE);
      reject(() -> issue(record.snapshot()));
      record.allApplied(EPOCH, RESTORE);
      H2ActivationIntent.Snapshot proof = record.snapshot();
      H2HandoffReceipt receipt = H2HandoffReceipt.parse(issue(proof).encode());
      verify(receipt, proof);
      assertEquals(OWNER, receipt.owner);
      assertEquals(PEER, receipt.peer);
      assertEquals(VIEWS, receipt.membership);
      reject(() -> H2HandoffReceipt.issue(CLUSTER, TARGET, TARGET_ID, SOURCE, SOURCE_ID, 1, HANDOFF, proof));
    }
  }

  @Test public void finishedAbortCannotIssueAReceipt() throws Exception {
    try (H2ActivationIntent record = prepared()) {
      record.decide(EPOCH, RESTORE, H2ActivationIntent.Decision.ABORT);
      record.applied(EPOCH, RESTORE);
      record.allApplied(EPOCH, RESTORE);
      reject(() -> issue(record.snapshot()));
    }
  }

  @Test public void everyWellFormedButDifferentFieldIsRejectedAgainstTheLocalRecord() throws Exception {
    try (H2ActivationIntent record = prepared()) {
      H2ActivationIntent.Snapshot proof = complete(record);
      String[] body = decode(issue(proof).encode());
      String[] alternatives = {"other-cluster", "A2", hex('d'), "B2", hex('e'), "2", RESTORE,
          "8", HANDOFF, "11", hex('d'), hex('3'), hex('4'), OWNER + ":11|" + PEER + ":12"};
      for (int index = 0; index < alternatives.length; index++) {
        String[] modified = body.clone();
        modified[index + 1] = alternatives[index];
        H2HandoffReceipt changed = H2HandoffReceipt.parse(encode(modified));
        reject(() -> verify(changed, proof));
      }
    }
  }

  @Test public void malformedOrNonCanonicalReceiptsCannotBeParsed() throws Exception {
    try (H2ActivationIntent record = prepared()) {
      String value = issue(complete(record)).encode();
      reject(() -> H2HandoffReceipt.parse(value + "="));
      reject(() -> H2HandoffReceipt.parse(value.substring(1)));
      String[] fields = decode(value);
      fields[6] = "01";
      reject(() -> H2HandoffReceipt.parse(encode(fields)));
      fields[6] = "1";
      fields[7] = "1-1-1-1-1";
      reject(() -> H2HandoffReceipt.parse(encode(fields)));
      fields[7] = HANDOFF;
      fields[0] = "h2-handoff-2";
      reject(() -> H2HandoffReceipt.parse(encode(fields)));
    }
  }

  private static String[] decode(String s) {
    return new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8).split("\n", -1);
  }

  private static String encode(String[] fields) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(String.join("\n", fields).getBytes(StandardCharsets.UTF_8));
  }
}
