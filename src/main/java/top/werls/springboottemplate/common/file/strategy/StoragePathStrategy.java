package top.werls.springboottemplate.common.file.strategy;

import java.nio.file.Path;

/**
 * 可插拔本地目录分片与物理路径寻址策略。
 */
public interface StoragePathStrategy {

  /**
   * 返回当前策略类型。
   */
  PathStrategyType type();

  /**
   * 是否为内容寻址策略（为 true 时，上传必定计算 SHA-256 并以内容哈希决定对象键以实现去重）。
   */
  default boolean isContentAddressable() {
    return false;
  }

  /**
   * 生成规范化后的对象键（使用 '/' 分隔）。
   *
   * @param originalFilename 原始文件名（可为 null）
   * @param sha256Hex        内容 SHA-256 十六进制字符串（未计算时为 null）
   * @return 规范化后的对象键
   */
  String generateObjectKey(String originalFilename, String sha256Hex);

  /**
   * 规范化外部传入的对象键（如 CAS 模式可将裸 64 位 SHA-256 自动标准化为两级分片键）。
   */
  String normalizeObjectKey(String rawObjectKey);

  /**
   * 将规范化的对象键确定性地映射到 bucketRoot 下的物理文件路径。
   *
   * @param bucketRoot 存储桶根目录（绝对规范路径）
   * @param objectKey  已规范化的对象键
   * @return 物理路径
   */
  Path resolvePhysicalPath(Path bucketRoot, String objectKey);
}
