package top.werls.springboottemplate.common.file.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;

/**
 * 文件对象元数据
 *
 * @param bucket           存储桶（逻辑命名空间）
 * @param objectKey        对象唯一键（包含分片路径）
 * @param originalFilename 原始文件名（可选）
 * @param size             文件字节大小
 * @param contentType      MIME 类型
 * @param sha256           SHA-256 十六进制摘要（ETag，未计算时为 null）
 * @param lastModified     最后修改时间
 * @param deduplicated     CAS 模式下是否命中去重
 * @param userMetadata     自定义扩展元数据
 */
@Schema(description = "文件对象元数据")
public record FileMetadata(
    @Schema(description = "存储桶") String bucket,
    @Schema(description = "对象键") String objectKey,
    @Schema(description = "原始文件名") String originalFilename,
    @Schema(description = "文件大小（字节）") long size,
    @Schema(description = "MIME 类型") String contentType,
    @Schema(description = "SHA-256 校验和") String sha256,
    @Schema(description = "最后修改时间") Instant lastModified,
    @Schema(description = "是否命中内容去重") boolean deduplicated,
    @Schema(description = "自定义元数据") Map<String, String> userMetadata) {

  public FileMetadata {
    userMetadata = userMetadata == null ? Collections.emptyMap() : Map.copyOf(userMetadata);
  }
}
