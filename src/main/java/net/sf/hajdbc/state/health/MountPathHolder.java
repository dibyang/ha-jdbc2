package net.sf.hajdbc.state.health;

import org.jgroups.auth.sasl.FileObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 挂载点的持有者
 * @author zhxq
 */
public enum MountPathHolder implements FileObserver {
  H;

  static final Logger LOG = LoggerFactory.getLogger(MountPathHolder.class);
  private volatile String mountPath = "/datapool";

  public String getMountPath() {
    return mountPath;
  }

  /** 不缓存本次查找结果。启动选主期间定时任务尚未运行，挂载表的修改时间也可能不变。 */
  static Path findLeoFs(Path mounts) throws IOException {
    try (java.io.BufferedReader reader = Files.newBufferedReader(mounts, Charset.defaultCharset())) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!line.startsWith("none ")) continue;
        String[] fields = line.split("\\s+", 4);
        if (fields.length >= 3 && "LeoFS".equals(fields[2])) {
          Path path = java.nio.file.Paths.get(fields[1].replace("\\040", " "));
          return path.isAbsolute() ? path : null;
        }
      }
      return null;
    }
  }

  @Override
  public void fileChanged(File file) {
    Path mounts = file.toPath();
    if (Files.exists(mounts)) {
      try {
        Path mount = findLeoFs(mounts);
        if (mount != null) this.mountPath = mount + "/";
      } catch (IOException e) {
        LOG.error("read mounts file failed", e);
      }
    }
  }
}
