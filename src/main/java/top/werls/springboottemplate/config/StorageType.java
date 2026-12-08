package top.werls.springboottemplate.config;

/**
 * 文件存储后端类型
 *
 * @author Jiawei Lee
 * @date created 2022/7/20
 */
public enum StorageType {
  /** 本地文件系统存储（支持分片、原子写入与海量文件管理） */
  LOCAL,
  /** MinIO / S3 兼容对象存储（预留扩展） */
  MINIO
}