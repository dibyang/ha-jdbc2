package net.sf.hajdbc.state.health;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

public class LocalTokenStore extends TokenStore {

  public LocalTokenStore(String tokenName) {
    super(PathHelper.helper.get(tokenName),true);
  }

  private Path conflictFile() {
    return getPath().resolveSibling(getPath().getFileName() + ".conflict");
  }

  boolean hasConflict() {
    return !Files.notExists(conflictFile());
  }

  void setConflict(boolean conflict) {
    Path file = conflictFile();
    try {
      if (conflict) Files.createFile(file);
      else Files.deleteIfExists(file);
    } catch (FileAlreadyExistsException alreadyRecorded) {
      // 重复通知。
    } catch (IOException e) {
      LOG.warn("Cannot persist cold election conflict state", e);
    }
  }
}
