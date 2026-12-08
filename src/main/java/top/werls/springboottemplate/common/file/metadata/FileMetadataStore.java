package top.werls.springboottemplate.common.file.metadata;

import java.util.Collection;
import java.util.Optional;
import top.werls.springboottemplate.common.file.model.FileMetadata;

/**
 * 可插拔文件元数据存储 SPI。
 *
 * <p>默认使用零外部依赖的 {@link NoOpFileMetadataStore}；
 * 业务接入数据库（JPA / MyBatis / SQLite / Redis）后，只需注册自定义 Bean 即可无缝持久化原始文件名、
 * 自定义业务属性、SHA-256 秒传索引或 CAS 引用计数。
 */
public interface FileMetadataStore {

  /** 保存或更新文件元数据 */
  void save(FileMetadata metadata);

  /** 按存储桶与对象键查询元数据 */
  Optional<FileMetadata> find(String bucket, String objectKey);

  /** 按内容 SHA-256 查询元数据（用于秒传或内容去重查询） */
  Optional<FileMetadata> findBySha256(String bucket, String sha256);

  /** 删除单条元数据 */
  void delete(String bucket, String objectKey);

  /** 批量删除元数据 */
  default void deleteBatch(String bucket, Collection<String> objectKeys) {
    if (objectKeys == null) {
      return;
    }
    for (String key : objectKeys) {
      delete(bucket, key);
    }
  }
}
