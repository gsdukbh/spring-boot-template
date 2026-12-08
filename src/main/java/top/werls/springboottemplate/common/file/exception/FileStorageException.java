package top.werls.springboottemplate.common.file.exception;

/**
 * 文件存储基础非受检异常
 */
public class FileStorageException extends RuntimeException {

  public FileStorageException(String message) {
    super(message);
  }

  public FileStorageException(String message, Throwable cause) {
    super(message, cause);
  }
}
