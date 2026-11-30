package net.sf.hajdbc.dialect.h2;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 在 B 本地验证受信编排对特定 A 实例的隔离声明。编排完成且持续维持物理隔离后，
 * 才在独立于 H2 数据和恢复快照的目录中原子发布确认文件。服务账户只需读权限；
 * 所有父目录与文件的写权限均限于 root。本类只能验证声明的来源和内容。
 */
final class H2HandoffFenceEvidence {
  static final String DIRECTORY_PROPERTY = "ha-jdbc.h2-handoff-fence-dir";
  private static final String DIRECTORY_ATTRIBUTES = "unix:dev,ino,uid,mode";
  private static final String FILE_ATTRIBUTES = DIRECTORY_ATTRIBUTES + ",nlink,size,ctime,lastModifiedTime";
  private static final int TYPE_MASK = 0170000;
  private static final int DIRECTORY = 0040000;
  private static final int REGULAR = 0100000;

  private H2HandoffFenceEvidence() {}

  /**
   * 文件名为交接 UUID 加 .fenced，内容是完整规范凭据的 ASCII 字节，无换行。
   * 接受及续做均须重新调用；资格的序号、恢复代次及当前状态由调用方独立核对。
   */
  static void requireConfirmed(String operationId, String canonicalReceipt) throws IOException {
    H2HandoffReceipt receipt = H2HandoffReceipt.parse(canonicalReceipt);
    if (!receipt.operation.equals(operationId)) throw new IOException("H2 handoff fence operation mismatch");
    try {
      String configured = System.getProperty(DIRECTORY_PROPERTY);
      if (configured == null || configured.isEmpty()) throw new IOException("H2 handoff fence directory is not configured");
      Path directory = Paths.get(configured);
      if (!directory.isAbsolute() || directory.getNameCount() == 0 || !directory.normalize().equals(directory))
        throw new IOException("Invalid H2 handoff fence directory");
      if (!"Linux".equals(System.getProperty("os.name")) || !directory.getFileSystem().supportedFileAttributeViews().contains("unix"))
        throw new IOException("H2 handoff fence validation requires Linux Unix file attributes");
      verify(directory, operationId, canonicalReceipt.getBytes(StandardCharsets.US_ASCII));
    } catch (SecurityException | IllegalArgumentException | UnsupportedOperationException e) {
      throw new IOException("Unable to verify H2 handoff fence evidence", e);
    }
  }

  private static void verify(Path directory, String operationId, byte[] expected) throws IOException {
    List<Map<String, Object>> ancestors = directoryChain(directory);
    Path file = directory.resolve(operationId + ".fenced");
    Map<String, Object> before = attributes(file, FILE_ATTRIBUTES, REGULAR);
    if (((Number) before.get("nlink")).longValue() != 1 || ((Number) before.get("size")).longValue() != expected.length)
      throw new IOException("Invalid H2 handoff fence file");

    // 防止在检查大小后增长导致无界分配。多读一个字节以拒绝截断匹配和追加内容。
    ByteBuffer bytes = ByteBuffer.allocate(expected.length + 1);
    try (SeekableByteChannel channel = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      while (bytes.hasRemaining()) {
        int count = channel.read(bytes);
        if (count < 0) break;
        if (count == 0) throw new IOException("Incomplete H2 handoff fence read");
      }
    }
    bytes.flip();
    if (!bytes.equals(ByteBuffer.wrap(expected))) throw new IOException("H2 handoff fence receipt mismatch");
    if (!ancestors.equals(directoryChain(directory)) || !before.equals(attributes(file, FILE_ATTRIBUTES, REGULAR)))
      throw new IOException("H2 handoff fence changed during verification");
  }

  private static List<Map<String, Object>> directoryChain(Path directory) throws IOException {
    List<Map<String, Object>> result = new ArrayList<>();
    Path current = directory.getRoot();
    result.add(attributes(current, DIRECTORY_ATTRIBUTES, DIRECTORY));
    for (Path name : directory) {
      current = current.resolve(name);
      result.add(attributes(current, DIRECTORY_ATTRIBUTES, DIRECTORY));
    }
    return result;
  }

  private static Map<String, Object> attributes(Path path, String keys, int type) throws IOException {
    Map<String, Object> attributes = Files.readAttributes(path, keys, LinkOption.NOFOLLOW_LINKS);
    int mode = ((Number) attributes.get("mode")).intValue();
    if (((Number) attributes.get("uid")).longValue() != 0 || (mode & TYPE_MASK) != type || (mode & 0022) != 0)
      throw new IOException("Untrusted H2 handoff fence owner, type or permissions");
    return attributes;
  }
}
