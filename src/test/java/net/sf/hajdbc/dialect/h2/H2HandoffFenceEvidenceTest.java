package net.sf.hajdbc.dialect.h2;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Collections;
import java.util.UUID;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

/** 编排方声明的内容、文件类型及 Linux 权限必须同时满足，拒绝时不输出凭据。 */
public class H2HandoffFenceEvidenceTest {
  private final String operation = UUID.randomUUID().toString();
  private String previous;
  private String receipt;

  @Before public void setUp() {
    previous = System.getProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY);
    String owner = hex("1"), peer = hex("2");
    String fields = String.join("\n", "h2-handoff-1", "cluster", "A", hex("a"), "B", hex("b"),
        "1", operation, "2", UUID.randomUUID().toString(), "3", hex("d"), owner, peer, owner + ":5|" + peer + ":6");
    receipt = Base64.getUrlEncoder().withoutPadding().encodeToString(fields.getBytes(StandardCharsets.UTF_8));
  }

  private static String hex(String digit) { return String.join("", Collections.nCopies(64, digit)); }

  @After public void restoreProperty() {
    if (previous == null) System.clearProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY);
    else System.setProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY, previous);
  }

  private void reject(String id, String value) {
    try {
      H2HandoffFenceEvidence.requireConfirmed(id, value);
      fail("Accepted invalid external fence confirmation");
    } catch (IOException expected) {
      assertFalse(expected.getMessage().contains(receipt));
    }
  }

  @Test public void rejectsMissingConfigurationRelativeDirectoryAndCrossOperationInput() throws Exception {
    assertEquals(operation, H2HandoffReceipt.parse(receipt).operation);
    System.clearProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY);
    reject(operation, receipt);
    System.setProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY, "relative/fences");
    reject(operation, receipt);
    reject("../" + operation, receipt);
    reject(UUID.randomUUID().toString(), receipt);
  }

  /**
   * 仅在显式提供隔离 Linux root 测试目录时写临时文件。目录需支持真实 Unix 元数据，
   * 从 / 起各级均为 root 所有且无 group/other 写权；不能使用 /tmp。
   */
  @Test public void linuxTrustedRootRejectsMissingReplacedLinkedAndWritableEvidence() throws Exception {
    String base = System.getProperty("ha-jdbc.test.handoff-root-dir");
    if (base == null) base = System.getenv("HA_JDBC_TEST_HANDOFF_ROOT_DIR");
    Assume.assumeTrue("Requires explicitly provisioned isolated Linux root directory", base != null && !base.isEmpty());
    Path directory = Files.createTempDirectory(Paths.get(base), "fence-",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx--x--x")));
    Path file = directory.resolve(operation + ".fenced"), link = directory.resolve("extra-link");
    Path linkDirectory = directory.resolveSibling(directory.getFileName() + "-link");
    try {
      System.setProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY, directory.toString());
      reject(operation, receipt);
      Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r--r--")));
      Files.write(file, receipt.getBytes(StandardCharsets.US_ASCII));
      H2HandoffFenceEvidence.requireConfirmed(operation, receipt);

      Files.write(file, (receipt + "\n").getBytes(StandardCharsets.US_ASCII));
      reject(operation, receipt);
      Files.write(file, new byte[8193]);
      reject(operation, receipt);
      Files.write(file, receipt.getBytes(StandardCharsets.US_ASCII));
      String decoded = new String(Base64.getUrlDecoder().decode(receipt), StandardCharsets.UTF_8);
      String next = Base64.getUrlEncoder().withoutPadding().encodeToString(
          decoded.replace("\n1\n" + operation, "\n2\n" + operation).getBytes(StandardCharsets.UTF_8));
      assertFalse(receipt.equals(next));
      reject(operation, next);

      Files.createLink(link, file);
      reject(operation, receipt);
      Files.delete(link);
      Files.move(file, link);
      Files.createSymbolicLink(file, link);
      reject(operation, receipt);
      Files.delete(file);
      Files.move(link, file);
      Files.createSymbolicLink(linkDirectory, directory);
      System.setProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY, linkDirectory.toString());
      reject(operation, receipt);
      System.setProperty(H2HandoffFenceEvidence.DIRECTORY_PROPERTY, directory.toString());

      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-r--"));
      reject(operation, receipt);
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
      Files.setAttribute(file, "unix:uid", 65534, LinkOption.NOFOLLOW_LINKS);
      reject(operation, receipt);
      Files.setAttribute(file, "unix:uid", 0, LinkOption.NOFOLLOW_LINKS);
      Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxrwx--x"));
      reject(operation, receipt);
      Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx--x--x"));
      H2HandoffFenceEvidence.requireConfirmed(operation, receipt);
    } finally {
      Files.deleteIfExists(linkDirectory);
      Files.deleteIfExists(link);
      Files.deleteIfExists(file);
      Files.deleteIfExists(directory);
    }
  }
}
