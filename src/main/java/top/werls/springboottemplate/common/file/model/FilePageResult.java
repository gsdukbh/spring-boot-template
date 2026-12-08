package top.werls.springboottemplate.common.file.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 基于游标的文件分页列举结果
 *
 * @param items      当前页文件列表
 * @param nextCursor 下一页游标（无更多数据时为 null）
 * @param hasMore    是否还有后续数据
 * @param limit      本次请求的页大小上限
 */
@Schema(description = "文件分页列举结果")
public record FilePageResult(
    @Schema(description = "文件元数据列表") List<FileMetadata> items,
    @Schema(description = "下一页游标") String nextCursor,
    @Schema(description = "是否有更多数据") boolean hasMore,
    @Schema(description = "页大小") int limit) {

  public FilePageResult {
    items = items == null ? List.of() : List.copyOf(items);
  }

  public static FilePageResult empty(int limit) {
    return new FilePageResult(List.of(), null, false, limit);
  }
}
