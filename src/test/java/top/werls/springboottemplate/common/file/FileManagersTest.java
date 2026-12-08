package top.werls.springboottemplate.common.file;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;
import top.werls.springboottemplate.common.file.exception.FileNotFoundStorageException;
import top.werls.springboottemplate.common.file.exception.FileSizeExceededException;
import top.werls.springboottemplate.common.file.exception.FileStorageException;
import top.werls.springboottemplate.common.file.exception.InvalidFilePathException;
import top.werls.springboottemplate.common.file.impl.FileLocal;
import top.werls.springboottemplate.common.file.metadata.FileMetadataStore;
import top.werls.springboottemplate.common.file.metadata.NoOpFileMetadataStore;
import top.werls.springboottemplate.common.file.model.BatchDeleteResult;
import top.werls.springboottemplate.common.file.model.ByteRange;
import top.werls.springboottemplate.common.file.model.FileMetadata;
import top.werls.springboottemplate.common.file.model.FilePageResult;
import top.werls.springboottemplate.common.file.model.PutObjectRequest;
import top.werls.springboottemplate.common.file.security.PathSecurityValidator;
import top.werls.springboottemplate.common.file.strategy.CasShardingStrategy;
import top.werls.springboottemplate.common.file.strategy.DateHashShardingStrategy;
import top.werls.springboottemplate.common.file.strategy.DirectPathStrategy;
import top.werls.springboottemplate.config.ConfigProperties;

/**
 * 面向海量文件管理的 FileManagers / FileLocal 单元测试
 */
class FileManagersTest {

  @TempDir Path tempDir;

  private ConfigProperties.FileProperties defaultProps() {
    ConfigProperties.FileProperties props = new ConfigProperties.FileProperties();
    props.setPath(tempDir.toString());
    return props;
  }

  @Test
  void testDateHashStrategyPutStatReadCopyDelete() throws Exception {
    FileLocal storage =
        new FileLocal(defaultProps(), new DateHashShardingStrategy(), new NoOpFileMetadataStore());

    byte[] data = "hello high-scale file manager".getBytes(StandardCharsets.UTF_8);
    FileMetadata meta = storage.put(new ByteArrayInputStream(data), "report.txt");

    assertEquals("default", meta.bucket());
    assertTrue(
        meta.objectKey().matches("^\\d{4}/\\d{2}/\\d{2}/[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{32}\\.txt$"),
        "Unexpected sharded key: " + meta.objectKey());
    assertEquals(data.length, meta.size());
    assertNotNull(meta.sha256());
    assertEquals(64, meta.sha256().length());
    assertFalse(meta.deduplicated());
    assertTrue(storage.exists(meta.objectKey()));

    Optional<FileMetadata> stat = storage.stat(meta.objectKey());
    assertTrue(stat.isPresent());
    assertEquals(meta.size(), stat.get().size());

    try (InputStream in = storage.openStream(meta.objectKey())) {
      assertArrayEquals(data, in.readAllBytes());
    }

    // 跨桶复制
    FileMetadata copied = storage.copy("default", meta.objectKey(), "archive", null);
    assertEquals("archive", copied.bucket());
    assertNotEquals(meta.objectKey(), copied.objectKey());
    assertEquals(meta.sha256(), copied.sha256());
    try (InputStream in = storage.openStream("archive", copied.objectKey())) {
      assertArrayEquals(data, in.readAllBytes());
    }

    // 删除并验证空分片目录被自动裁剪
    assertTrue(storage.delete(meta.objectKey()));
    assertFalse(storage.exists(meta.objectKey()));
    assertFalse(storage.delete(meta.objectKey()));
    Path defaultBucketDir = tempDir.resolve("default");
    try (Stream<Path> entries = Files.list(defaultBucketDir)) {
      assertEquals(0, entries.count(), "Empty shard directories should be pruned on delete");
    }
  }

  @Test
  void testCasStrategyDeduplicationAndRawHashLookup() throws Exception {
    FileLocal storage =
        new FileLocal(defaultProps(), new CasShardingStrategy(), new NoOpFileMetadataStore());

    byte[] payload = "duplicate-content-payload".getBytes(StandardCharsets.UTF_8);
    FileMetadata first = storage.put(new ByteArrayInputStream(payload), "a.bin");
    FileMetadata second = storage.put(new ByteArrayInputStream(payload), "b.bin");

    assertFalse(first.deduplicated());
    assertTrue(second.deduplicated());
    assertEquals(first.objectKey(), second.objectKey());
    assertEquals(first.sha256(), second.sha256());
    assertTrue(first.objectKey().matches("^[0-9a-f]{2}/[0-9a-f]{2}/[0-9a-f]{64}$"));

    // 允许使用裸 64 位 SHA-256 查询与读取
    assertTrue(storage.exists("default", first.sha256()));
    try (InputStream in = storage.openStream("default", first.sha256())) {
      assertArrayEquals(payload, in.readAllBytes());
    }
  }

  @Test
  void testDirectStrategyCustomKeyAndOverwriteGuard() throws Exception {
    FileLocal storage =
        new FileLocal(defaultProps(), new DirectPathStrategy(), new NoOpFileMetadataStore());

    PutObjectRequest req =
        PutObjectRequest.builder()
            .bucket("docs")
            .objectKey("tenant-a/2026/spec.md")
            .originalFilename("spec.md")
            .overwrite(false)
            .build();

    FileMetadata meta = storage.put(new ByteArrayInputStream("v1".getBytes()), req);
    assertEquals("tenant-a/2026/spec.md", meta.objectKey());

    // 禁止覆盖时重复写入抛异常
    assertThrows(
        FileStorageException.class,
        () -> storage.put(new ByteArrayInputStream("v2".getBytes()), req));

    // 允许覆盖时更新成功
    PutObjectRequest overwriteReq =
        PutObjectRequest.builder()
            .bucket("docs")
            .objectKey("tenant-a/2026/spec.md")
            .overwrite(true)
            .build();
    storage.put(new ByteArrayInputStream("v2-updated".getBytes()), overwriteReq);
    try (InputStream in = storage.openStream("docs", "tenant-a/2026/spec.md")) {
      assertEquals("v2-updated", new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void testRangeStreamReads() throws Exception {
    FileLocal storage = new FileLocal(tempDir.toString());
    byte[] data = "0123456789ABCDEF".getBytes(StandardCharsets.UTF_8);
    FileMetadata meta = storage.put(new ByteArrayInputStream(data), "range.bin");

    // 头部区间
    try (InputStream in = storage.openRangeStream("default", meta.objectKey(), new ByteRange(0, 4))) {
      assertEquals("0123", new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    // 中间区间
    try (InputStream in =
        storage.openRangeStream("default", meta.objectKey(), new ByteRange(5, 6))) {
      assertEquals("56789A", new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    // 超出尾部的长度自动截断到 EOF
    try (InputStream in =
        storage.openRangeStream("default", meta.objectKey(), new ByteRange(12, 100))) {
      assertEquals("CDEF", new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    // 0 长度读取
    try (InputStream in =
        storage.openRangeStream("default", meta.objectKey(), new ByteRange(16, 0))) {
      assertEquals(0, in.readAllBytes().length);
    }
    // 偏移量超过文件大小抛异常
    assertThrows(
        IllegalArgumentException.class,
        () -> storage.openRangeStream("default", meta.objectKey(), new ByteRange(17, 1)));
  }

  @Test
  void testSecurityPathTraversalAndSizeLimitAndSymlink() throws Exception {
    ConfigProperties.FileProperties props = defaultProps();
    props.setMaxFileSize(DataSize.ofBytes(16));
    FileLocal storage =
        new FileLocal(props, new DirectPathStrategy(), new NoOpFileMetadataStore());

    // 非法 bucket
    assertThrows(
        InvalidFilePathException.class,
        () -> storage.exists("../escape", "a.txt"));
    assertThrows(
        InvalidFilePathException.class,
        () -> storage.exists(".tmp", "a.txt"));
    assertThrows(
        InvalidFilePathException.class,
        () -> storage.exists("UPPER_CASE", "a.txt"));

    // 路径穿越与非法字符
    List<String> badKeys =
        List.of(
            "../etc/passwd",
            "a/../../etc/passwd",
            "/etc/passwd",
            "a\\b.txt",
            "foo:bar",
            "bad\0key.txt",
            "a//b.txt",
            ".tmp/evil.part");
    for (String badKey : badKeys) {
      assertThrows(
          InvalidFilePathException.class,
          () -> storage.exists("default", badKey),
          "Should reject key: " + badKey);
    }

    // 超大文件拦截（提前通过 contentLength 拦截 & 流式读取中拦截）
    PutObjectRequest preChecked =
        PutObjectRequest.builder().objectKey("big1.bin").contentLength(32L).build();
    assertThrows(
        FileSizeExceededException.class,
        () -> storage.put(new ByteArrayInputStream(new byte[32]), preChecked));

    PutObjectRequest streamChecked = PutObjectRequest.builder().objectKey("big2.bin").build();
    assertThrows(
        FileSizeExceededException.class,
        () -> storage.put(new ByteArrayInputStream(new byte[32]), streamChecked));
    assertFalse(storage.exists("default", "big2.bin"));

    // 符号链接逃逸拦截
    Path outside = tempDir.resolve("outside-secret.txt");
    Files.writeString(outside, "secret");
    Path bucketDir = tempDir.resolve("default");
    Files.createDirectories(bucketDir);
    Path link = bucketDir.resolve("evil-link.txt");
    Files.createSymbolicLink(link, outside);
    assertThrows(InvalidFilePathException.class, () -> storage.openStream("default", "evil-link.txt"));

    // RFC 5987 Content-Disposition 防止 CRLF 注入
    String header = PathSecurityValidator.buildContentDisposition("evil\r\nX-Injected: 1.txt");
    assertFalse(header.contains("\r"));
    assertFalse(header.contains("\n"));

    // 不存在的文件打开流抛 FileNotFoundStorageException
    assertThrows(
        FileNotFoundStorageException.class, () -> storage.openStream("default", "missing.txt"));
  }

  @Test
  void testAtomicWriteCleansUpTempFileOnFailure() throws Exception {
    FileLocal storage = new FileLocal(tempDir.toString());

    InputStream failingStream =
        new InputStream() {
          private int count = 0;

          @Override
          public int read() throws IOException {
            if (count++ < 10) {
              return 'A';
            }
            throw new IOException("Simulated network drop");
          }
        };

    assertThrows(FileStorageException.class, () -> storage.put(failingStream, "broken.dat"));

    Path tmpDir = tempDir.resolve(".tmp");
    try (Stream<Path> tmpFiles = Files.list(tmpDir)) {
      assertEquals(0, tmpFiles.count(), "Temp staging file must be cleaned up on failure");
    }
  }

  @Test
  void testPluggableMetadataStoreHook() {
    Map<String, FileMetadata> storeMap = new ConcurrentHashMap<>();
    FileMetadataStore customStore =
        new FileMetadataStore() {
          @Override
          public void save(FileMetadata metadata) {
            storeMap.put(metadata.bucket() + ":" + metadata.objectKey(), metadata);
          }

          @Override
          public Optional<FileMetadata> find(String bucket, String objectKey) {
            return Optional.ofNullable(storeMap.get(bucket + ":" + objectKey));
          }

          @Override
          public Optional<FileMetadata> findBySha256(String bucket, String sha256) {
            return storeMap.values().stream()
                .filter(m -> m.bucket().equals(bucket) && sha256.equals(m.sha256()))
                .findFirst();
          }

          @Override
          public void delete(String bucket, String objectKey) {
            storeMap.remove(bucket + ":" + objectKey);
          }
        };

    ConfigProperties.FileProperties props = defaultProps();
    props.getCache().setEnabled(false); // 禁用内存缓存以验证从 SPI 读取
    FileLocal storage = new FileLocal(props, new DateHashShardingStrategy(), customStore);

    PutObjectRequest req =
        PutObjectRequest.builder()
            .originalFilename("invoice.pdf")
            .userMetadata(Map.of("owner", "alice"))
            .build();
    FileMetadata saved = storage.put(new ByteArrayInputStream("pdf-data".getBytes()), req);

    Optional<FileMetadata> loaded = storage.stat(saved.objectKey());
    assertTrue(loaded.isPresent());
    assertEquals("invoice.pdf", loaded.get().originalFilename());
    assertEquals("alice", loaded.get().userMetadata().get("owner"));
    assertTrue(customStore.findBySha256("default", saved.sha256()).isPresent());

    storage.delete(saved.objectKey());
    assertTrue(storeMap.isEmpty());
  }

  @Test
  void testHighVolumeShardingCursorPaginationAndMaintenance() throws Exception {
    ConfigProperties.FileProperties props = defaultProps();
    props.setComputeHash(false); // 基准批量写入测试可关闭哈希以加速
    props.setPruneEmptyDirsOnDelete(false);
    FileLocal storage =
        new FileLocal(props, new DateHashShardingStrategy(), new NoOpFileMetadataStore());

    int totalFiles = 5_000;
    Set<String> expectedKeys = new HashSet<>(totalFiles * 2);
    byte[] smallPayload = "x".getBytes(StandardCharsets.UTF_8);

    // 使用虚拟线程并发写入 5,000 个文件
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<String>> futures = new ArrayList<>(totalFiles);
      for (int i = 0; i < totalFiles; i++) {
        final int idx = i;
        futures.add(
            executor.submit(
                () ->
                    storage
                        .put(new ByteArrayInputStream(smallPayload), "file-" + idx + ".txt")
                        .objectKey()));
      }
      for (Future<String> f : futures) {
        expectedKeys.add(f.get());
      }
    }
    assertEquals(totalFiles, expectedKeys.size());

    // 验证游标分页完整遍历全部 5,000 个文件，严格递增且不重不漏
    List<String> listedKeys = new ArrayList<>(totalFiles);
    String cursor = null;
    int pages = 0;
    while (true) {
      FilePageResult page = storage.list("default", "", cursor, 200);
      pages++;
      for (FileMetadata item : page.items()) {
        listedKeys.add(item.objectKey());
      }
      if (!page.hasMore()) {
        assertNull(page.nextCursor());
        break;
      }
      assertNotNull(page.nextCursor());
      cursor = page.nextCursor();
    }
    assertEquals(25, pages);
    assertEquals(totalFiles, listedKeys.size());
    assertEquals(expectedKeys, new HashSet<>(listedKeys));

    // 验证全局字典序严格递增
    List<String> sortedCopy = new ArrayList<>(listedKeys);
    Collections.sort(sortedCopy);
    assertEquals(sortedCopy, listedKeys);

    // 验证 walk 懒加载流式遍历数量一致
    try (Stream<FileMetadata> stream = storage.walk("default", "")) {
      assertEquals(totalFiles, stream.count());
    }

    // 验证前缀过滤（取第一个 key 的前两级日期+分片目录作为前缀）
    String samplePrefix = listedKeys.getFirst().substring(0, 14); // yyyy/MM/dd/h1/
    FilePageResult prefixed = storage.list("default", samplePrefix, null, 1000);
    assertFalse(prefixed.items().isEmpty());
    assertTrue(prefixed.items().stream().allMatch(m -> m.objectKey().startsWith(samplePrefix)));

    // 验证批量删除（含一个不存在键和一个非法键）
    List<String> batchKeys = new ArrayList<>(listedKeys.subList(0, 100));
    batchKeys.add("non-existent/key.txt");
    batchKeys.add("../invalid");
    BatchDeleteResult batchResult = storage.deleteBatch("default", batchKeys);
    assertEquals(100, batchResult.deletedKeys().size());
    assertEquals(1, batchResult.notFoundKeys().size());
    assertEquals(1, batchResult.failedKeys().size());

    // 验证残留临时文件清理
    Path expiredTmp = tempDir.resolve(".tmp/orphan-old.part");
    Path freshTmp = tempDir.resolve(".tmp/active-new.part");
    Files.writeString(expiredTmp, "old");
    Files.writeString(freshTmp, "new");
    Files.setLastModifiedTime(expiredTmp, FileTime.from(Instant.now().minus(Duration.ofHours(48))));
    assertEquals(1L, storage.cleanupTempFiles(Duration.ofHours(24)));
    assertFalse(Files.exists(expiredTmp));
    assertTrue(Files.exists(freshTmp));

    // 批量删除剩余文件并测试空目录全量裁剪
    storage.deleteBatch("default", listedKeys.subList(100, totalFiles));
    long pruned = storage.pruneEmptyDirectories("default");
    assertTrue(pruned > 0);
    assertTrue(Files.isDirectory(tempDir.resolve("default")));
    try (Stream<Path> remaining = Files.list(tempDir.resolve("default"))) {
      assertEquals(0, remaining.count());
    }
  }
}
