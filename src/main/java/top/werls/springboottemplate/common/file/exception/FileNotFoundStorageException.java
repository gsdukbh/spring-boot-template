package top.werls.springboottemplate.common.file.exception;

/**
 * 文件不存在异常
 */
public class FileNotFoundStorageException extends FileStorageException {

  private final String bucket;
  private final String objectKey;

  public FileNotFoundStorageException(String bucket, String objectKey) {
    super("File not found: bucket=" + bucket + ", key=" + objectKey);
    this.bucket = bucket;
    this.objectKey = objectKey;
  }

  public String getBucket() {
    return bucket;
  }

  public String getObjectKey() {
    return objectKey;
  }
}
