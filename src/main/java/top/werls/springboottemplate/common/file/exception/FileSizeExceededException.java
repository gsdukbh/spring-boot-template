package top.werls.springboottemplate.common.file.exception;

/**
 * 超过单文件允许大小上限异常
 */
public class FileSizeExceededException extends FileStorageException {

  private final long maxSizeBytes;

  public FileSizeExceededException(long maxSizeBytes) {
    super("File size exceeds maximum allowed limit: " + maxSizeBytes + " bytes");
    this.maxSizeBytes = maxSizeBytes;
  }

  public long getMaxSizeBytes() {
    return maxSizeBytes;
  }
}
