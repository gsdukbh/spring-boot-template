package top.werls.springboottemplate.common.file.strategy;

/**
 * 本地目录分片与寻址策略类型
 */
public enum PathStrategyType {
  /**
   * 日期 + 两级十六进制哈希分片（默认）：yyyy/MM/dd/h1/h2/uuid[.ext]
   */
  DATE_HASH,

  /**
   * 内容寻址去重（Content-Addressable Storage）：h1/h2/sha256
   */
  CAS,

  /**
   * 逻辑路径直映射（类似 S3/MinIO 桶+键直存）
   */
  DIRECT
}
