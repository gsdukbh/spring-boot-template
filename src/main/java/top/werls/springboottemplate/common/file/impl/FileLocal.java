package top.werls.springboottemplate.common.file.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.google.common.util.concurrent.Striped;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.unit.DataSize;
import top.werls.springboottemplate.common.file.FileManagers;
import top.werls.springboottemplate.common.file.exception.FileNotFoundStorageException;
import top.werls.springboottemplate.common.file.exception.FileSizeExceededException;
import top.werls.springboottemplate.common.file.exception.FileStorageException;
import top.werls.springboottemplate.common.file.metadata.FileMetadataStore;
import top.werls.springboottemplate.common.file.metadata.NoOpFileMetadataStore;
import top.werls.springboottemplate.common.file.model.BatchDeleteResult;
import top.werls.springboottemplate.common.file.model.ByteRange;
import top.werls.springboottemplate.common.file.model.FileMetadata;
import top.werls.springboottemplate.common.file.model.FilePageResult;
import top.werls.springboottemplate.common.file.model.PutObjectRequest;
import top.werls.springboottemplate.common.file.security.PathSecurityValidator;
import top.werls.springboottemplate.common.file.strategy.DateHashShardingStrategy;
import top.werls.springboottemplate.common.file.strategy.StoragePathStrategy;
import top.werls.springboottemplate.config.ConfigProperties;

/**
 * 面向海量文件管理的本地文件系统实现。
 *
 * <p>核心特性：
 * <ul>
 *   <li>O(1) 确定性路径寻址，支持日期+两级哈希分片、内容寻址去重（CAS）与逻辑路径直映射</li>
 *   <li>同挂载点 {@code .tmp} 原子写入 + 单遍 SHA-256 计算 + 流式大小限额保护</li>
 *   <li>Guava {@link Striped} 分段读写锁（基于 {@code ReentrantReadWriteLock}，适配虚拟线程不钉住载体线程）</li>
 *   <li>Caffeine 热元数据缓存 + 可插拔 {@link FileMetadataStore} SPI</li>
 *   <li>字典序分支剪枝的游标分页列举、{@link FileChannel} 零跳过 Range 读取、残留临时文件清理与空目录裁剪</li>
 * </ul>
 *
 * @author Jiawei Lee
 * @date created 2022/7/20
 */
@Slf4j
public class FileLocal implements FileManagers {

  private static final int LOCK_STRIPES = 1024;
  private static final String DEFAULT_CONTENT_TYPE = "application/octet-stream";

  private final Path baseDir;
  private final Path tempDir;
  private final String tempDirName;
  private final String defaultBucket;
  private final ConfigProperties.FileProperties properties;
  private final StoragePathStrategy pathStrategy;
  private final FileMetadataStore metadataStore;
  private final Striped<ReadWriteLock> stripedLocks;
  private final Cache<String, FileMetadata> metadataCache;

  /**
   * 便捷构造器（使用默认配置与日期+两级哈希分片策略，适合独立使用或测试）。
   */
  public FileLocal(String basePath) {
    this(createDefaultProperties(basePath), new DateHashShardingStrategy(), new NoOpFileMetadataStore());
  }

  public FileLocal(
      ConfigProperties.FileProperties properties,
      StoragePathStrategy pathStrategy,
      FileMetadataStore metadataStore) {
    Objects.requireNonNull(properties, "FileProperties must not be null");
    Objects.requireNonNull(pathStrategy, "StoragePathStrategy must not be null");
    Objects.requireNonNull(metadataStore, "FileMetadataStore must not be null");

    this.properties = properties;
    this.pathStrategy = pathStrategy;
    this.metadataStore = metadataStore;
    this.defaultBucket = PathSecurityValidator.validateBucket(properties.getDefaultBucket());
    this.tempDirName =
        (properties.getTempDirName() == null || properties.getTempDirName().isBlank())
            ? ".tmp"
            : properties.getTempDirName();
    this.baseDir = Path.of(properties.getPath()).toAbsolutePath().normalize();
    this.tempDir = this.baseDir.resolve(this.tempDirName).normalize();
    if (!this.tempDir.startsWith(this.baseDir) || this.tempDir.equals(this.baseDir)) {
      throw new FileStorageException("Invalid tempDirName: " + this.tempDirName);
    }

    this.stripedLocks = Striped.readWriteLock(LOCK_STRIPES);
    this.metadataCache = buildMetadataCache(properties.getCache());
    initDirectories();
  }

  private static ConfigProperties.FileProperties createDefaultProperties(String basePath) {
    ConfigProperties.FileProperties props = new ConfigProperties.FileProperties();
    props.setPath(basePath);
    return props;
  }

  private Cache<String, FileMetadata> buildMetadataCache(
      ConfigProperties.FileProperties.CacheProperties cacheProps) {
    if (cacheProps == null || !cacheProps.isEnabled()) {
      return null;
    }
    return Caffeine.newBuilder()
        .maximumSize(Math.max(1000L, cacheProps.getMaximumSize()))
        .expireAfterWrite(
            cacheProps.getExpireAfterWrite() != null
                ? cacheProps.getExpireAfterWrite()
                : Duration.ofMinutes(10))
        .build();
  }

  private void initDirectories() {
    try {
      Files.createDirectories(baseDir);
      Files.createDirectories(tempDir);
    } catch (IOException e) {
      throw new FileStorageException("Failed to initialize storage directories at " + baseDir, e);
    }
  }

  @Override
  public FileMetadata put(InputStream inputStream, PutObjectRequest request) {
    Objects.requireNonNull(inputStream, "InputStream must not be null");
    PutObjectRequest req = request != null ? request : PutObjectRequest.builder().build();
    String bucket = resolveBucket(req.getBucket());
    long maxBytes = resolveMaxFileSizeBytes();

    if (req.getContentLength() != null && maxBytes > 0 && req.getContentLength() > maxBytes) {
      throw new FileSizeExceededException(maxBytes);
    }

    boolean needHash = properties.isComputeHash() || pathStrategy.isContentAddressable();
    Path tempFile = createTempFilePath();

    try {
      WriteResult writeResult = writeToTempFile(inputStream, tempFile, maxBytes, needHash);

      String objectKey;
      if (pathStrategy.isContentAddressable()) {
        objectKey = pathStrategy.generateObjectKey(req.getOriginalFilename(), writeResult.sha256());
      } else if (req.getObjectKey() != null && !req.getObjectKey().isBlank()) {
        objectKey = pathStrategy.normalizeObjectKey(req.getObjectKey());
      } else {
        objectKey = pathStrategy.generateObjectKey(req.getOriginalFilename(), writeResult.sha256());
      }

      Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, bucket);
      Path targetPath = pathStrategy.resolvePhysicalPath(bucketRoot, objectKey);
      String cacheKey = buildCacheKey(bucket, objectKey);

      Lock writeLock = stripedLocks.get(cacheKey).writeLock();
      writeLock.lock();
      try {
        Files.createDirectories(bucketRoot);
        PathSecurityValidator.verifyNoSymlinkEscape(bucketRoot, targetPath);

        if (pathStrategy.isContentAddressable()
            && Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
          Files.deleteIfExists(tempFile);
          Instant lastModified = Files.getLastModifiedTime(targetPath).toInstant();
          String contentType = resolveContentType(req.getContentType(), targetPath);
          FileMetadata deduplicatedMeta =
              new FileMetadata(
                  bucket,
                  objectKey,
                  req.getOriginalFilename(),
                  writeResult.size(),
                  contentType,
                  writeResult.sha256(),
                  lastModified,
                  true,
                  req.getUserMetadata());
          cachePut(cacheKey, deduplicatedMeta);
          metadataStore.save(deduplicatedMeta);
          return deduplicatedMeta;
        }

        if (!req.isOverwrite() && Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
          throw new FileStorageException(
              "File already exists and overwrite is disabled: " + objectKey);
        }

        Path parent = targetPath.getParent();
        if (parent != null) {
          Files.createDirectories(parent);
        }

        moveAtomically(tempFile, targetPath);
        Instant lastModified = Files.getLastModifiedTime(targetPath).toInstant();
        String contentType = resolveContentType(req.getContentType(), targetPath);

        FileMetadata metadata =
            new FileMetadata(
                bucket,
                objectKey,
                req.getOriginalFilename(),
                writeResult.size(),
                contentType,
                writeResult.sha256(),
                lastModified,
                false,
                req.getUserMetadata());
        cachePut(cacheKey, metadata);
        metadataStore.save(metadata);
        return metadata;
      } finally {
        writeLock.unlock();
      }
    } catch (FileStorageException e) {
      throw e;
    } catch (IOException e) {
      throw new FileStorageException("Failed to store file in bucket " + bucket, e);
    } finally {
      quietDelete(tempFile);
    }
  }

  @Override
  public InputStream openStream(String bucket, String objectKey) {
    String validBucket = resolveBucket(bucket);
    String normalizedKey = pathStrategy.normalizeObjectKey(objectKey);
    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    Path targetPath = pathStrategy.resolvePhysicalPath(bucketRoot, normalizedKey);
    String cacheKey = buildCacheKey(validBucket, normalizedKey);

    Lock readLock = stripedLocks.get(cacheKey).readLock();
    readLock.lock();
    try {
      PathSecurityValidator.verifyNoSymlinkEscape(bucketRoot, targetPath);
      if (!Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new FileNotFoundStorageException(validBucket, normalizedKey);
      }
      return new BufferedInputStream(
          Files.newInputStream(targetPath, StandardOpenOption.READ), effectiveBufferSize());
    } catch (NoSuchFileException e) {
      throw new FileNotFoundStorageException(validBucket, normalizedKey);
    } catch (IOException e) {
      throw new FileStorageException("Failed to open stream for " + normalizedKey, e);
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public InputStream openRangeStream(String bucket, String objectKey, ByteRange range) {
    Objects.requireNonNull(range, "ByteRange must not be null");
    String validBucket = resolveBucket(bucket);
    String normalizedKey = pathStrategy.normalizeObjectKey(objectKey);
    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    Path targetPath = pathStrategy.resolvePhysicalPath(bucketRoot, normalizedKey);
    String cacheKey = buildCacheKey(validBucket, normalizedKey);

    Lock readLock = stripedLocks.get(cacheKey).readLock();
    readLock.lock();
    try {
      PathSecurityValidator.verifyNoSymlinkEscape(bucketRoot, targetPath);
      if (!Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new FileNotFoundStorageException(validBucket, normalizedKey);
      }
      FileChannel channel = FileChannel.open(targetPath, StandardOpenOption.READ);
      try {
        long fileSize = channel.size();
        if (range.offset() > fileSize) {
          channel.close();
          throw new IllegalArgumentException(
              "Range offset " + range.offset() + " exceeds file size " + fileSize);
        }
        long available = fileSize - range.offset();
        long effectiveLength = Math.min(range.length(), available);
        if (effectiveLength == 0) {
          channel.close();
          return InputStream.nullInputStream();
        }
        channel.position(range.offset());
        return new BoundedChannelInputStream(channel, effectiveLength);
      } catch (IOException | RuntimeException e) {
        try {
          channel.close();
        } catch (IOException suppressed) {
          e.addSuppressed(suppressed);
        }
        throw e;
      }
    } catch (NoSuchFileException e) {
      throw new FileNotFoundStorageException(validBucket, normalizedKey);
    } catch (IOException e) {
      throw new FileStorageException("Failed to open range stream for " + normalizedKey, e);
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public boolean exists(String bucket, String objectKey) {
    String validBucket = resolveBucket(bucket);
    String normalizedKey = pathStrategy.normalizeObjectKey(objectKey);
    String cacheKey = buildCacheKey(validBucket, normalizedKey);

    if (metadataCache != null && metadataCache.getIfPresent(cacheKey) != null) {
      return true;
    }

    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    Path targetPath = pathStrategy.resolvePhysicalPath(bucketRoot, normalizedKey);
    Lock readLock = stripedLocks.get(cacheKey).readLock();
    readLock.lock();
    try {
      PathSecurityValidator.verifyNoSymlinkEscape(bucketRoot, targetPath);
      return Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS);
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public Optional<FileMetadata> stat(String bucket, String objectKey) {
    String validBucket = resolveBucket(bucket);
    String normalizedKey = pathStrategy.normalizeObjectKey(objectKey);
    String cacheKey = buildCacheKey(validBucket, normalizedKey);

    if (metadataCache != null) {
      FileMetadata cached = metadataCache.getIfPresent(cacheKey);
      if (cached != null) {
        return Optional.of(cached);
      }
    }

    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    Path targetPath = pathStrategy.resolvePhysicalPath(bucketRoot, normalizedKey);
    Lock readLock = stripedLocks.get(cacheKey).readLock();
    readLock.lock();
    try {
      PathSecurityValidator.verifyNoSymlinkEscape(bucketRoot, targetPath);
      if (!Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      Optional<FileMetadata> stored = metadataStore.find(validBucket, normalizedKey);
      FileMetadata meta =
          stored.orElseGet(() -> readMetadataFromDisk(validBucket, normalizedKey, targetPath));
      cachePut(cacheKey, meta);
      return Optional.of(meta);
    } finally {
      readLock.unlock();
    }
  }

  @Override
  public FilePageResult list(String bucket, String prefix, String cursor, int limit) {
    String validBucket = resolveBucket(bucket);
    String normalizedPrefix = PathSecurityValidator.normalizePrefix(prefix);
    String normalizedCursor =
        (cursor == null || cursor.isBlank())
            ? ""
            : PathSecurityValidator.normalizeObjectKey(cursor);
    int maxLimit = Math.max(1, properties.getListMaxLimit());
    int effectiveLimit = Math.min(Math.max(1, limit), maxLimit);

    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    if (!Files.isDirectory(bucketRoot, LinkOption.NOFOLLOW_LINKS)) {
      return FilePageResult.empty(effectiveLimit);
    }

    // 定位到前缀对应的最深已存在目录，直接跳过无关子树
    Path startDir = bucketRoot;
    String startRelPrefix = "";
    int lastSlash = normalizedPrefix.lastIndexOf('/');
    if (lastSlash > 0) {
      String dirPart = normalizedPrefix.substring(0, lastSlash);
      Path candidate = PathSecurityValidator.resolveAndVerifyFile(bucketRoot, dirPart);
      if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
        return FilePageResult.empty(effectiveLimit);
      }
      startDir = candidate;
      startRelPrefix = dirPart;
    }

    List<FileMetadata> collected = new ArrayList<>(Math.min(effectiveLimit + 1, 256));
    try {
      listRecursive(
          validBucket,
          bucketRoot,
          startDir,
          startRelPrefix,
          normalizedPrefix,
          normalizedCursor,
          effectiveLimit + 1,
          collected);
    } catch (IOException e) {
      throw new FileStorageException("Failed to list files in bucket " + validBucket, e);
    }

    boolean hasMore = collected.size() > effectiveLimit;
    List<FileMetadata> pageItems = hasMore ? collected.subList(0, effectiveLimit) : collected;
    String nextCursor = hasMore ? pageItems.getLast().objectKey() : null;
    return new FilePageResult(pageItems, nextCursor, hasMore, effectiveLimit);
  }

  /**
   * 按完整键字典序深度优先遍历，并基于 prefix 与 cursor 做整棵目录子树剪枝。
   */
  private void listRecursive(
      String bucket,
      Path bucketRoot,
      Path currentDir,
      String currentRelDir,
      String prefix,
      String cursor,
      int maxCollect,
      List<FileMetadata> out)
      throws IOException {
    if (out.size() >= maxCollect) {
      return;
    }

    List<DirEntry> entries = new ArrayList<>();
    try (Stream<Path> children = Files.list(currentDir)) {
      children.forEach(
          child -> {
            if (Files.isSymbolicLink(child)) {
              return;
            }
            String name = child.getFileName().toString();
            if (name.equals(tempDirName)) {
              return;
            }
            boolean isDir = Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS);
            // 排序键：目录追加 '/'，确保兄弟间顺序与完整 objectKey 的字典序完全一致
            entries.add(new DirEntry(child, name, isDir, isDir ? name + "/" : name));
          });
    } catch (NoSuchFileException ignored) {
      return;
    }

    entries.sort(Comparator.comparing(DirEntry::sortKey));

    for (DirEntry entry : entries) {
      if (out.size() >= maxCollect) {
        return;
      }
      String relKey = currentRelDir.isEmpty() ? entry.name() : currentRelDir + "/" + entry.name();

      if (entry.isDir()) {
        String dirPrefix = relKey + "/";
        // 前缀剪枝：当前目录不可能包含匹配 prefix 的键
        if (!prefix.isEmpty() && !dirPrefix.startsWith(prefix) && !prefix.startsWith(dirPrefix)) {
          continue;
        }
        // 游标剪枝：若 cursor 严格大于 dirPrefix 且不以 dirPrefix 开头，则子树内全部键必然 < cursor
        if (!cursor.isEmpty() && cursor.compareTo(dirPrefix) > 0 && !cursor.startsWith(dirPrefix)) {
          continue;
        }
        listRecursive(bucket, bucketRoot, entry.path(), relKey, prefix, cursor, maxCollect, out);
      } else {
        if (!prefix.isEmpty() && !relKey.startsWith(prefix)) {
          continue;
        }
        if (!cursor.isEmpty() && relKey.compareTo(cursor) <= 0) {
          continue;
        }
        try {
          FileMetadata meta = resolveMetadataForListing(bucket, relKey, entry.path());
          out.add(meta);
        } catch (FileStorageException ignored) {
          // 并发删除导致的瞬态文件缺失安全跳过
        }
      }
    }
  }

  @Override
  public Stream<FileMetadata> walk(String bucket, String prefix) {
    String validBucket = resolveBucket(bucket);
    String normalizedPrefix = PathSecurityValidator.normalizePrefix(prefix);
    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    if (!Files.isDirectory(bucketRoot, LinkOption.NOFOLLOW_LINKS)) {
      return Stream.empty();
    }

    Path startDir = bucketRoot;
    int lastSlash = normalizedPrefix.lastIndexOf('/');
    if (lastSlash > 0) {
      String dirPart = normalizedPrefix.substring(0, lastSlash);
      Path candidate = PathSecurityValidator.resolveAndVerifyFile(bucketRoot, dirPart);
      if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
        return Stream.empty();
      }
      startDir = candidate;
    }

    try {
      Stream<Path> pathStream = Files.walk(startDir);
      return pathStream
          .filter(
              p ->
                  !Files.isSymbolicLink(p)
                      && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                      && !isInsideTempDir(p))
          .map(
              p -> {
                String relKey = toUnixRelativeKey(bucketRoot, p);
                return new PathKeyPair(p, relKey);
              })
          .filter(pair -> normalizedPrefix.isEmpty() || pair.key().startsWith(normalizedPrefix))
          .map(pair -> resolveMetadataForListing(validBucket, pair.key(), pair.path()));
    } catch (IOException e) {
      throw new FileStorageException("Failed to walk bucket " + validBucket, e);
    }
  }

  @Override
  public FileMetadata copy(String srcBucket, String srcKey, String destBucket, String destKey) {
    String validSrcBucket = resolveBucket(srcBucket);
    String validDestBucket = resolveBucket(destBucket);
    String normalizedSrcKey = pathStrategy.normalizeObjectKey(srcKey);

    FileMetadata srcMeta =
        stat(validSrcBucket, normalizedSrcKey)
            .orElseThrow(() -> new FileNotFoundStorageException(validSrcBucket, normalizedSrcKey));

    PutObjectRequest.PutObjectRequestBuilder reqBuilder =
        PutObjectRequest.builder()
            .bucket(validDestBucket)
            .originalFilename(srcMeta.originalFilename())
            .contentType(srcMeta.contentType())
            .contentLength(srcMeta.size())
            .userMetadata(srcMeta.userMetadata());
    if (destKey != null && !destKey.isBlank()) {
      reqBuilder.objectKey(destKey);
    }

    try (InputStream in = openStream(validSrcBucket, normalizedSrcKey)) {
      return put(in, reqBuilder.build());
    } catch (IOException e) {
      throw new FileStorageException(
          "Failed to copy " + normalizedSrcKey + " to bucket " + validDestBucket, e);
    }
  }

  @Override
  public boolean delete(String bucket, String objectKey) {
    String validBucket = resolveBucket(bucket);
    String normalizedKey = pathStrategy.normalizeObjectKey(objectKey);
    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    Path targetPath = pathStrategy.resolvePhysicalPath(bucketRoot, normalizedKey);
    String cacheKey = buildCacheKey(validBucket, normalizedKey);

    Lock writeLock = stripedLocks.get(cacheKey).writeLock();
    writeLock.lock();
    try {
      PathSecurityValidator.verifyNoSymlinkEscape(bucketRoot, targetPath);
      boolean deleted = Files.deleteIfExists(targetPath);
      cacheInvalidate(cacheKey);
      metadataStore.delete(validBucket, normalizedKey);
      if (deleted && properties.isPruneEmptyDirsOnDelete()) {
        pruneEmptyParents(targetPath.getParent(), bucketRoot);
      }
      return deleted;
    } catch (IOException e) {
      throw new FileStorageException("Failed to delete file " + normalizedKey, e);
    } finally {
      writeLock.unlock();
    }
  }

  @Override
  public BatchDeleteResult deleteBatch(String bucket, Collection<String> objectKeys) {
    String validBucket = resolveBucket(bucket);
    if (objectKeys == null || objectKeys.isEmpty()) {
      return new BatchDeleteResult(List.of(), List.of(), Collections.emptyMap());
    }
    List<String> deleted = new ArrayList<>();
    List<String> notFound = new ArrayList<>();
    Map<String, String> failed = new LinkedHashMap<>();

    for (String key : objectKeys) {
      try {
        if (delete(validBucket, key)) {
          deleted.add(key);
        } else {
          notFound.add(key);
        }
      } catch (Exception e) {
        failed.put(key, e.getMessage());
      }
    }
    return new BatchDeleteResult(deleted, notFound, failed);
  }

  @Override
  public String defaultBucket() {
    return defaultBucket;
  }

  @Override
  public long cleanupTempFiles(Duration olderThan) {
    Duration threshold =
        olderThan != null
            ? olderThan
            : (properties.getTempFileTtl() != null
                ? properties.getTempFileTtl()
                : Duration.ofHours(24));
    if (!Files.isDirectory(tempDir, LinkOption.NOFOLLOW_LINKS)) {
      return 0L;
    }
    Instant cutoff = Instant.now().minus(threshold);
    long cleaned = 0L;
    try (Stream<Path> stream = Files.list(tempDir)) {
      for (Path p : (Iterable<Path>) stream::iterator) {
        if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        try {
          Instant modified = Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toInstant();
          if (!modified.isAfter(cutoff) && Files.deleteIfExists(p)) {
            cleaned++;
          }
        } catch (IOException e) {
          log.warn("Failed to clean temp file {}: {}", p.getFileName(), e.getMessage());
        }
      }
    } catch (IOException e) {
      throw new FileStorageException("Failed to scan temp directory", e);
    }
    return cleaned;
  }

  @Override
  public long pruneEmptyDirectories(String bucket) {
    String validBucket = resolveBucket(bucket);
    Path bucketRoot = PathSecurityValidator.resolveBucketRoot(baseDir, validBucket);
    if (!Files.isDirectory(bucketRoot, LinkOption.NOFOLLOW_LINKS)) {
      return 0L;
    }
    try {
      return pruneEmptyDirsPostOrder(bucketRoot, bucketRoot);
    } catch (IOException e) {
      throw new FileStorageException("Failed to prune empty directories in bucket " + validBucket, e);
    }
  }

  private long pruneEmptyDirsPostOrder(Path current, Path bucketRoot) throws IOException {
    long removed = 0L;
    List<Path> subDirs = new ArrayList<>();
    boolean hasOtherEntries = false;

    try (Stream<Path> children = Files.list(current)) {
      for (Path child : (Iterable<Path>) children::iterator) {
        if (!Files.isSymbolicLink(child) && Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
          subDirs.add(child);
        } else {
          hasOtherEntries = true;
        }
      }
    } catch (NoSuchFileException e) {
      return 0L;
    }

    for (Path subDir : subDirs) {
      removed += pruneEmptyDirsPostOrder(subDir, bucketRoot);
    }

    if (!current.equals(bucketRoot) && !hasOtherEntries) {
      try {
        if (Files.deleteIfExists(current)) {
          removed++;
        }
      } catch (DirectoryNotEmptyException ignored) {
        // 并发写入新文件导致目录不再为空，安全忽略
      }
    }
    return removed;
  }

  private void pruneEmptyParents(Path parent, Path bucketRoot) {
    Path current = parent;
    while (current != null && !current.equals(bucketRoot) && current.startsWith(bucketRoot)) {
      try {
        if (!Files.deleteIfExists(current)) {
          break;
        }
        current = current.getParent();
      } catch (IOException e) {
        break;
      }
    }
  }

  private WriteResult writeToTempFile(
      InputStream inputStream, Path tempFile, long maxBytes, boolean computeHash)
      throws IOException {
    MessageDigest digest = computeHash ? createSha256Digest() : null;
    byte[] buffer = new byte[effectiveBufferSize()];
    long totalBytes = 0L;

    try (OutputStream out =
        Files.newOutputStream(
            tempFile,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      int read;
      while ((read = inputStream.read(buffer)) != -1) {
        totalBytes += read;
        if (maxBytes > 0 && totalBytes > maxBytes) {
          throw new FileSizeExceededException(maxBytes);
        }
        out.write(buffer, 0, read);
        if (digest != null) {
          digest.update(buffer, 0, read);
        }
      }
    }

    String sha256 = digest != null ? HexFormat.of().formatHex(digest.digest()) : null;
    return new WriteResult(totalBytes, sha256);
  }

  private void moveAtomically(Path source, Path target) throws IOException {
    try {
      Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private FileMetadata resolveMetadataForListing(String bucket, String relKey, Path filePath) {
    String cacheKey = buildCacheKey(bucket, relKey);
    if (metadataCache != null) {
      FileMetadata cached = metadataCache.getIfPresent(cacheKey);
      if (cached != null) {
        return cached;
      }
    }
    return metadataStore
        .find(bucket, relKey)
        .orElseGet(() -> readMetadataFromDisk(bucket, relKey, filePath));
  }

  private FileMetadata readMetadataFromDisk(String bucket, String objectKey, Path filePath) {
    try {
      BasicFileAttributes attrs =
          Files.readAttributes(filePath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      String contentType = resolveContentType(null, filePath);
      String sha256 =
          pathStrategy.isContentAddressable()
              ? filePath.getFileName().toString()
              : null;
      return new FileMetadata(
          bucket,
          objectKey,
          null,
          attrs.size(),
          contentType,
          sha256,
          attrs.lastModifiedTime().toInstant(),
          false,
          Collections.emptyMap());
    } catch (IOException e) {
      throw new FileStorageException("Failed to read attributes for " + objectKey, e);
    }
  }

  private String resolveContentType(String provided, Path targetPath) {
    if (provided != null && !provided.isBlank()) {
      return provided;
    }
    try {
      String probed = Files.probeContentType(targetPath);
      if (probed != null && !probed.isBlank()) {
        return probed;
      }
    } catch (IOException ignored) {
      // 探测失败回退默认二进制类型
    }
    return DEFAULT_CONTENT_TYPE;
  }

  private Path createTempFilePath() {
    try {
      if (!Files.exists(tempDir)) {
        Files.createDirectories(tempDir);
      }
      return tempDir.resolve(UUID.randomUUID() + ".part");
    } catch (IOException e) {
      throw new FileStorageException("Failed to prepare temp directory", e);
    }
  }

  private String resolveBucket(String bucket) {
    String raw = (bucket == null || bucket.isBlank()) ? defaultBucket : bucket;
    return PathSecurityValidator.validateBucket(raw);
  }

  private long resolveMaxFileSizeBytes() {
    DataSize maxSize = properties.getMaxFileSize();
    return maxSize != null ? maxSize.toBytes() : -1L;
  }

  private int effectiveBufferSize() {
    return Math.max(8 * 1024, properties.getIoBufferSize());
  }

  private boolean isInsideTempDir(Path path) {
    return path.toAbsolutePath().normalize().startsWith(tempDir);
  }

  private String toUnixRelativeKey(Path bucketRoot, Path file) {
    Path rel = bucketRoot.relativize(file);
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < rel.getNameCount(); i++) {
      if (i > 0) {
        sb.append('/');
      }
      sb.append(rel.getName(i).toString());
    }
    return sb.toString();
  }

  private String buildCacheKey(String bucket, String objectKey) {
    return bucket + ":" + objectKey;
  }

  private void cachePut(String key, FileMetadata metadata) {
    if (metadataCache != null) {
      metadataCache.put(key, metadata);
    }
  }

  private void cacheInvalidate(String key) {
    if (metadataCache != null) {
      metadataCache.invalidate(key);
    }
  }

  private void quietDelete(Path path) {
    if (path != null) {
      try {
        Files.deleteIfExists(path);
      } catch (IOException e) {
        log.warn("Failed to delete temp file {}: {}", path.getFileName(), e.getMessage());
      }
    }
  }

  private MessageDigest createSha256Digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 algorithm not available", e);
    }
  }

  private record WriteResult(long size, String sha256) {}

  private record DirEntry(Path path, String name, boolean isDir, String sortKey) {}

  private record PathKeyPair(Path path, String key) {}

  /**
   * 基于 {@link FileChannel} 的定长区间输入流，支持 O(1) 定位读取并保证关闭底层通道。
   */
  private static final class BoundedChannelInputStream extends InputStream {

    private final FileChannel channel;
    private long remaining;

    private BoundedChannelInputStream(FileChannel channel, long length) {
      this.channel = channel;
      this.remaining = length;
    }

    @Override
    public int read() throws IOException {
      if (remaining <= 0) {
        return -1;
      }
      ByteBuffer single = ByteBuffer.allocate(1);
      int n = channel.read(single);
      if (n <= 0) {
        remaining = 0;
        return -1;
      }
      remaining -= n;
      return single.get(0) & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      Objects.checkFromIndexSize(off, len, b.length);
      if (len == 0) {
        return 0;
      }
      if (remaining <= 0) {
        return -1;
      }
      int toRead = (int) Math.min(len, remaining);
      ByteBuffer buf = ByteBuffer.wrap(b, off, toRead);
      int n = channel.read(buf);
      if (n <= 0) {
        remaining = 0;
        return -1;
      }
      remaining -= n;
      return n;
    }

    @Override
    public void close() throws IOException {
      channel.close();
    }
  }
}
