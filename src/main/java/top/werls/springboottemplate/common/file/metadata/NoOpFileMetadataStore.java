package top.werls.springboottemplate.common.file.metadata;

import java.util.Optional;
import top.werls.springboottemplate.common.file.model.FileMetadata;

/**
 * 默认零外部依赖的空实现：所有元信息由底层文件系统属性 + Caffeine 热缓存提供。
 */
public class NoOpFileMetadataStore implements FileMetadataStore {

  @Override
  public void save(FileMetadata metadata) {
    // no-op
  }

  @Override
  public Optional<FileMetadata> find(String bucket, String objectKey) {
    return Optional.empty();
  }

  @Override
  public Optional<FileMetadata> findBySha256(String bucket, String sha256) {
    return Optional.empty();
  }

  @Override
  public void delete(String bucket, String objectKey) {
    // no-op
  }
}
