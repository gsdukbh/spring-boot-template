package top.werls.springboottemplate.common.file.strategy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import top.werls.springboottemplate.common.file.security.PathSecurityValidator;

/**
 * 默认分片策略：日期 + 两级十六进制哈希分片。
 *
 * <p>生成格式：{@code yyyy/MM/dd/h1/h2/<uuid32>[.ext]}，每日提供 256×256 = 65,536 个叶子目录，
 * 既避免单目录文件过多导致文件系统退化，又天然支持按日期前缀游标分页检索。
 */
public class DateHashShardingStrategy implements StoragePathStrategy {

  private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy/MM/dd");

  private final Clock clock;

  public DateHashShardingStrategy() {
    this(Clock.systemUTC());
  }

  public DateHashShardingStrategy(Clock clock) {
    this.clock = clock;
  }

  @Override
  public PathStrategyType type() {
    return PathStrategyType.DATE_HASH;
  }

  @Override
  public String generateObjectKey(String originalFilename, String sha256Hex) {
    String datePrefix = LocalDate.now(clock).format(DATE_FORMATTER);
    String uuid = UUID.randomUUID().toString().replace("-", "");
    String shard1 = uuid.substring(0, 2);
    String shard2 = uuid.substring(2, 4);
    String ext = PathSecurityValidator.extractSafeExtension(originalFilename);
    return datePrefix + "/" + shard1 + "/" + shard2 + "/" + uuid + ext;
  }

  @Override
  public String normalizeObjectKey(String rawObjectKey) {
    return PathSecurityValidator.normalizeObjectKey(rawObjectKey);
  }

  @Override
  public Path resolvePhysicalPath(Path bucketRoot, String objectKey) {
    String normalized = normalizeObjectKey(objectKey);
    return PathSecurityValidator.resolveAndVerifyFile(bucketRoot, normalized);
  }
}
