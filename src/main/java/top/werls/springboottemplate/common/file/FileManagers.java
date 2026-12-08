package top.werls.springboottemplate.common.file;

import java.io.InputStream;
import java.time.Duration;
import java.util.Collection;
import java.util.Optional;
import java.util.stream.Stream;
import top.werls.springboottemplate.common.file.model.BatchDeleteResult;
import top.werls.springboottemplate.common.file.model.ByteRange;
import top.werls.springboottemplate.common.file.model.FileMetadata;
import top.werls.springboottemplate.common.file.model.FilePageResult;
import top.werls.springboottemplate.common.file.model.PutObjectRequest;

/**
 * 统一文件存储管理接口（面向海量文件与对象存储兼容抽象）。
 *
 * <p>核心设计原则：
 * <ul>
 *   <li>以 {@code (bucket, objectKey)} 确定性 O(1) 寻址，消除全盘遍历</li>
 *   <li>不暴露 {@link java.io.File}，无缝兼容本地分片存储与 MinIO / S3 / OSS</li>
 *   <li>支持流式读写、Range 断点续传、游标分页列举与批量操作，避免大内存占用</li>
 * </ul>
 *
 * @author Jiawei Lee
 * @date created 2022/7/20
 */
public interface FileManagers {

  // ==================== 写入 ====================

  /**
   * 流式保存文件对象（写入期间不缓存整文件到内存）。
   *
   * @param inputStream 文件内容输入流（由调用方负责关闭）
   * @param request     上传请求参数（桶、自定义键、原始文件名、大小上限等）
   * @return 落盘后的文件元数据
   */
  FileMetadata put(InputStream inputStream, PutObjectRequest request);

  /**
   * 快捷上传到默认存储桶。
   *
   * @param inputStream      文件内容输入流
   * @param originalFilename 原始文件名
   * @return 落盘后的文件元数据
   */
  default FileMetadata put(InputStream inputStream, String originalFilename) {
    return put(inputStream, PutObjectRequest.of(originalFilename));
  }

  // ==================== 读取 ====================

  /**
   * 打开指定文件对象的输入流（调用方必须通过 try-with-resources 关闭）。
   *
   * @param bucket    存储桶
   * @param objectKey 对象键
   * @return 文件内容输入流
   */
  InputStream openStream(String bucket, String objectKey);

  /**
   * 从默认存储桶打开文件输入流。
   */
  default InputStream openStream(String objectKey) {
    return openStream(defaultBucket(), objectKey);
  }

  /**
   * 按字节区间打开输入流（支持 HTTP Range 206 断点续传与大文件分片读取），直接定位而不读取跳过字节。
   *
   * @param bucket    存储桶
   * @param objectKey 对象键
   * @param range     字节区间
   * @return 仅包含指定区间的受限输入流（调用方负责关闭）
   */
  InputStream openRangeStream(String bucket, String objectKey, ByteRange range);

  // ==================== O(1) 查询与元数据 ====================

  /**
   * 判断文件对象是否存在（O(1)）。
   */
  boolean exists(String bucket, String objectKey);

  /**
   * 判断默认存储桶中文件对象是否存在。
   */
  default boolean exists(String objectKey) {
    return exists(defaultBucket(), objectKey);
  }

  /**
   * 查询文件元数据（O(1)，优先命中缓存与元数据索引）。
   */
  Optional<FileMetadata> stat(String bucket, String objectKey);

  /**
   * 从默认存储桶查询文件元数据。
   */
  default Optional<FileMetadata> stat(String objectKey) {
    return stat(defaultBucket(), objectKey);
  }

  // ==================== 海量文件游标分页与流式遍历 ====================

  /**
   * 基于游标的字典序分页列举，支持目录前缀剪枝，适合百万级以上文件的安全分页浏览。
   *
   * @param bucket 存储桶
   * @param prefix 对象键前缀（可为 null 或空字符串）
   * @param cursor 上一页返回的 {@code nextCursor}（首页传 null 或空字符串）
   * @param limit  单页最大数量（受服务端上限约束）
   * @return 分页结果
   */
  FilePageResult list(String bucket, String prefix, String cursor, int limit);

  /**
   * 懒加载流式遍历指定前缀下的全部文件对象，适合后台迁移、校验与批处理任务。
   *
   * <p>调用方<strong>必须</strong>在 {@code try-with-resources} 中关闭返回的 {@link Stream} 以释放底层目录句柄。
   *
   * @param bucket 存储桶
   * @param prefix 对象键前缀（可为 null 或空字符串）
   * @return 懒加载元数据流
   */
  Stream<FileMetadata> walk(String bucket, String prefix);

  // ==================== 复制与删除 ====================

  /**
   * 服务端复制对象（支持跨桶复制）。
   *
   * @param srcBucket  源存储桶
   * @param srcKey     源对象键
   * @param destBucket 目标存储桶
   * @param destKey    目标对象键（可为 null，由路径策略自动生成）
   * @return 目标对象元数据
   */
  FileMetadata copy(String srcBucket, String srcKey, String destBucket, String destKey);

  /**
   * 删除单个文件对象。
   *
   * @return 若文件原本存在并成功删除返回 {@code true}，若不存在返回 {@code false}
   */
  boolean delete(String bucket, String objectKey);

  /**
   * 删除默认存储桶中的单个文件对象。
   */
  default boolean delete(String objectKey) {
    return delete(defaultBucket(), objectKey);
  }

  /**
   * 批量删除指定存储桶中的多个文件对象（单条失败不中断整体批处理）。
   */
  BatchDeleteResult deleteBatch(String bucket, Collection<String> objectKeys);

  // ==================== 维护能力 ====================

  /**
   * 返回默认存储桶名称。
   */
  String defaultBucket();

  /**
   * 清理超过指定存活时间的异常残留临时文件。
   *
   * @param olderThan 存活时长阈值
   * @return 已清理的临时文件数量
   */
  long cleanupTempFiles(Duration olderThan);

  /**
   * 清理指定存储桶下的空分片目录（不会删除桶根目录）。
   *
   * @param bucket 存储桶
   * @return 已删除的空目录数量
   */
  long pruneEmptyDirectories(String bucket);
}
