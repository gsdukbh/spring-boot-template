package top.werls.springboottemplate.common.file.exception;

/**
 * 非法路径、非法存储桶或路径穿越异常
 */
public class InvalidFilePathException extends FileStorageException {

  public InvalidFilePathException(String message) {
    super(message);
  }
}
