package top.werls.springboottemplate.common.file.model;

import java.util.Collections;
import java.util.Map;
import lombok.Builder;
import lombok.Value;

/**
 * 文件上传请求参数
 */
@Value
@Builder
public class PutObjectRequest {

  /** 存储桶（为空时使用配置的默认桶） */
  String bucket;

  /**
   * 自定义对象键（可选）。
   * <ul>
   *   <li>DATE_HASH 模式下为空则自动生成日期+两级哈希分片键</li>
   *   <li>CAS 模式下始终忽略此值，强制由内容 SHA-256 决定</li>
   *   <li>DIRECT 模式下优先使用此值，否则使用 originalFilename</li>
   * </ul>
   */
  String objectKey;

  /** 原始文件名 */
  String originalFilename;

  /** MIME 类型（为空时自动探测，兜底 application/octet-stream） */
  String contentType;

  /** 已知的内容长度（可选，用于提前拦截超大文件） */
  Long contentLength;

  /** 若目标对象已存在是否允许覆盖，默认 true */
  @Builder.Default boolean overwrite = true;

  /** 自定义扩展元数据 */
  @Builder.Default Map<String, String> userMetadata = Collections.emptyMap();

  public static PutObjectRequest of(String originalFilename) {
    return PutObjectRequest.builder().originalFilename(originalFilename).build();
  }

  public static PutObjectRequest of(String bucket, String originalFilename) {
    return PutObjectRequest.builder()
        .bucket(bucket)
        .originalFilename(originalFilename)
        .build();
  }
}
