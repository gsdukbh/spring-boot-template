package top.werls.springboottemplate.common.file.model;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 批量删除结果
 *
 * @param deletedKeys  成功删除的对象键列表
 * @param notFoundKeys 未找到的对象键列表
 * @param failedKeys   删除失败的对象键及原因
 */
@Schema(description = "批量删除结果")
public record BatchDeleteResult(
    @Schema(description = "已删除的对象键") List<String> deletedKeys,
    @Schema(description = "不存在的对象键") List<String> notFoundKeys,
    @Schema(description = "删除失败的对象键与错误信息") Map<String, String> failedKeys) {

  public BatchDeleteResult {
    deletedKeys = deletedKeys == null ? List.of() : List.copyOf(deletedKeys);
    notFoundKeys = notFoundKeys == null ? List.of() : List.copyOf(notFoundKeys);
    failedKeys = failedKeys == null ? Collections.emptyMap() : Map.copyOf(failedKeys);
  }
}
