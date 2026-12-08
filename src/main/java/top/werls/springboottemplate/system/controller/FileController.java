package top.werls.springboottemplate.system.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import top.werls.springboottemplate.common.ResultData;
import top.werls.springboottemplate.common.file.FileManagers;
import top.werls.springboottemplate.common.file.exception.FileNotFoundStorageException;
import top.werls.springboottemplate.common.file.model.BatchDeleteResult;
import top.werls.springboottemplate.common.file.model.ByteRange;
import top.werls.springboottemplate.common.file.model.FileMetadata;
import top.werls.springboottemplate.common.file.model.FilePageResult;
import top.werls.springboottemplate.common.file.model.PutObjectRequest;
import top.werls.springboottemplate.common.file.security.PathSecurityValidator;

/**
 * 文件上传、流式/断点续传下载与管理控制器
 *
 * @author Jiawei Lee
 * @date created 2022/7/20
 */
@Slf4j
@RestController
@RequestMapping("/file")
@Tag(name = "文件管理", description = "支持海量分片存储的上传、流式下载、Range 断点续传与游标分页列举")
public class FileController {

  private final FileManagers fileManagers;

  public FileController(FileManagers fileManagers) {
    this.fileManagers = fileManagers;
  }

  @Operation(summary = "上传文件", description = "流式写入本地分片目录并返回对象元数据与 objectKey")
  @PostMapping("/upload")
  public ResultData<FileMetadata> upload(
      @RequestParam("file") MultipartFile file,
      @RequestParam(value = "bucket", required = false) String bucket,
      @RequestParam(value = "key", required = false) String key)
      throws IOException {
    if (file == null || file.isEmpty()) {
      return ResultData.paramError("File must not be empty");
    }
    PutObjectRequest request =
        PutObjectRequest.builder()
            .bucket(resolveBucket(bucket))
            .objectKey(key)
            .originalFilename(file.getOriginalFilename())
            .contentType(file.getContentType())
            .contentLength(file.getSize())
            .build();
    try (InputStream in = file.getInputStream()) {
      FileMetadata metadata = fileManagers.put(in, request);
      return ResultData.success(metadata);
    }
  }

  @Operation(summary = "下载文件", description = "支持流式传输、ETag 与 HTTP Range 206 断点续传")
  @GetMapping("/download")
  public ResponseEntity<StreamingResponseBody> download(
      @RequestParam("key") String key,
      @RequestParam(value = "bucket", required = false) String bucket,
      @RequestParam(value = "filename", required = false) String downloadFilename,
      @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader) {
    String resolvedBucket = resolveBucket(bucket);
    FileMetadata meta =
        fileManagers
            .stat(resolvedBucket, key)
            .orElseThrow(() -> new FileNotFoundStorageException(resolvedBucket, key));

    String targetName =
        (downloadFilename != null && !downloadFilename.isBlank())
            ? downloadFilename
            : (meta.originalFilename() != null && !meta.originalFilename().isBlank()
                ? meta.originalFilename()
                : PathSecurityValidator.stripDirectory(meta.objectKey()));

    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.CONTENT_DISPOSITION, PathSecurityValidator.buildContentDisposition(targetName));
    headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
    headers.setContentType(resolveMediaType(meta.contentType()));
    if (meta.sha256() != null && !meta.sha256().isBlank()) {
      headers.setETag("\"" + meta.sha256() + "\"");
    }

    if (rangeHeader != null && !rangeHeader.isBlank()) {
      List<HttpRange> ranges;
      try {
        ranges = HttpRange.parseRanges(rangeHeader);
      } catch (IllegalArgumentException e) {
        return rangeNotSatisfiable(meta.size());
      }
      if (!ranges.isEmpty()) {
        if (meta.size() <= 0) {
          return rangeNotSatisfiable(0);
        }
        HttpRange firstRange = ranges.getFirst();
        long start = firstRange.getRangeStart(meta.size());
        long end = firstRange.getRangeEnd(meta.size());
        if (start < 0 || start >= meta.size() || start > end) {
          return rangeNotSatisfiable(meta.size());
        }
        long length = end - start + 1;
        headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + meta.size());
        headers.setContentLength(length);
        ByteRange byteRange = new ByteRange(start, length);
        StreamingResponseBody body =
            out -> {
              try (InputStream in = fileManagers.openRangeStream(resolvedBucket, key, byteRange)) {
                in.transferTo(out);
              }
            };
        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT).headers(headers).body(body);
      }
    }

    headers.setContentLength(meta.size());
    StreamingResponseBody body =
        out -> {
          try (InputStream in = fileManagers.openStream(resolvedBucket, key)) {
            in.transferTo(out);
          }
        };
    return ResponseEntity.ok().headers(headers).body(body);
  }

  @Operation(summary = "查询文件元数据", description = "O(1) 获取文件大小、类型、SHA-256 等信息")
  @GetMapping("/stat")
  public ResultData<FileMetadata> stat(
      @RequestParam("key") String key,
      @RequestParam(value = "bucket", required = false) String bucket) {
    String resolvedBucket = resolveBucket(bucket);
    FileMetadata meta =
        fileManagers
            .stat(resolvedBucket, key)
            .orElseThrow(() -> new FileNotFoundStorageException(resolvedBucket, key));
    return ResultData.success(meta);
  }

  @Operation(summary = "游标分页列举文件", description = "支持前缀过滤与游标翻页，适用于百万级文件目录")
  @GetMapping("/list")
  public ResultData<FilePageResult> list(
      @RequestParam(value = "bucket", required = false) String bucket,
      @RequestParam(value = "prefix", required = false) String prefix,
      @RequestParam(value = "cursor", required = false) String cursor,
      @RequestParam(value = "limit", defaultValue = "50") int limit) {
    return ResultData.success(fileManagers.list(resolveBucket(bucket), prefix, cursor, limit));
  }

  @Operation(summary = "删除单个文件")
  @DeleteMapping
  public ResultData<Boolean> delete(
      @RequestParam("key") String key,
      @RequestParam(value = "bucket", required = false) String bucket) {
    return ResultData.success(fileManagers.delete(resolveBucket(bucket), key));
  }

  @Operation(summary = "批量删除文件")
  @PostMapping("/batch-delete")
  public ResultData<BatchDeleteResult> deleteBatch(
      @RequestParam(value = "bucket", required = false) String bucket,
      @RequestBody List<String> keys) {
    return ResultData.success(fileManagers.deleteBatch(resolveBucket(bucket), keys));
  }

  private String resolveBucket(String bucket) {
    return (bucket == null || bucket.isBlank()) ? fileManagers.defaultBucket() : bucket;
  }

  private MediaType resolveMediaType(String contentType) {
    if (contentType == null || contentType.isBlank()) {
      return MediaType.APPLICATION_OCTET_STREAM;
    }
    try {
      return MediaType.parseMediaType(contentType);
    } catch (InvalidMediaTypeException e) {
      return MediaType.APPLICATION_OCTET_STREAM;
    }
  }

  private ResponseEntity<StreamingResponseBody> rangeNotSatisfiable(long totalSize) {
    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + totalSize);
    return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
        .headers(headers)
        .build();
  }
}
