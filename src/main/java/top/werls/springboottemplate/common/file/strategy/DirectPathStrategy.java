package top.werls.springboottemplate.common.file.strategy;

import java.nio.file.Path;
import java.util.UUID;
import top.werls.springboottemplate.common.file.security.PathSecurityValidator;

/**
 * 逻辑路径直映射策略：将 (bucket, objectKey) 直接映射到磁盘目录，类似 S3/MinIO 对象键。
 */
public class DirectPathStrategy implements StoragePathStrategy {

  @Override
  public PathStrategyType type() {
    return PathStrategyType.DIRECT;
  }

  @Override
  public String generateObjectKey(String originalFilename, String sha256Hex) {
    String stripped = PathSecurityValidator.stripDirectory(originalFilename);
    if (stripped.isBlank()) {
      return UUID.randomUUID().toString().replace("-", "");
    }
    return PathSecurityValidator.normalizeObjectKey(stripped);
  }

  @Override
  public String normalizeObjectKey(String rawObjectKey) {
    return PathSecurityValidator.normalizeObjectKey(rawObjectKey);
  }

  @Override
  public Path resolvePhysicalPath(Path bucketRoot, String objectKey) {
    String normalized = normalizeObjectKey(objectKey);
    return PathSecurityValidator.resolveAndVerifyFile(bucketRoot, normalized);
  }
}
