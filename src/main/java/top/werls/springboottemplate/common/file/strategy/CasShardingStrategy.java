package top.werls.springboottemplate.common.file.strategy;

import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;
import top.werls.springboottemplate.common.file.exception.InvalidFilePathException;
import top.werls.springboottemplate.common.file.security.PathSecurityValidator;

/**
 * 内容寻址存储策略（CAS）：基于内容 SHA-256 哈希做两级目录分片。
 *
 * <p>对象键格式：{@code h1/h2/<sha256>}（支持 65,536 个叶子目录），相同内容自动去重。
 * 同时允许外部查询时直接传入 64 位 SHA-256 裸串，策略会自动规范化为两级分片键。
 */
public class CasShardingStrategy implements StoragePathStrategy {

  private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

  @Override
  public PathStrategyType type() {
    return PathStrategyType.CAS;
  }

  @Override
  public boolean isContentAddressable() {
    return true;
  }

  @Override
  public String generateObjectKey(String originalFilename, String sha256Hex) {
    if (sha256Hex == null) {
      throw new InvalidFilePathException("CAS strategy requires SHA-256 digest");
    }
    String lower = sha256Hex.toLowerCase(Locale.ROOT);
    if (!SHA256_PATTERN.matcher(lower).matches()) {
      throw new InvalidFilePathException("Invalid SHA-256 digest: " + sha256Hex);
    }
    return lower.substring(0, 2) + "/" + lower.substring(2, 4) + "/" + lower;
  }

  @Override
  public String normalizeObjectKey(String rawObjectKey) {
    String normalized = PathSecurityValidator.normalizeObjectKey(rawObjectKey);
    String lower = normalized.toLowerCase(Locale.ROOT);
    if (SHA256_PATTERN.matcher(lower).matches()) {
      return lower.substring(0, 2) + "/" + lower.substring(2, 4) + "/" + lower;
    }
    String[] parts = lower.split("/", -1);
    if (parts.length == 3
        && SHA256_PATTERN.matcher(parts[2]).matches()
        && parts[0].equals(parts[2].substring(0, 2))
        && parts[1].equals(parts[2].substring(2, 4))) {
      return lower;
    }
    throw new InvalidFilePathException(
        "CAS object key must be a 64-char SHA-256 or h1/h2/<sha256>: " + rawObjectKey);
  }

  @Override
  public Path resolvePhysicalPath(Path bucketRoot, String objectKey) {
    String normalized = normalizeObjectKey(objectKey);
    return PathSecurityValidator.resolveAndVerifyFile(bucketRoot, normalized);
  }
}
