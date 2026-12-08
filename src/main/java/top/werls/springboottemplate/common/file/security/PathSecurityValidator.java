package top.werls.springboottemplate.common.file.security;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import top.werls.springboottemplate.common.file.exception.FileStorageException;
import top.werls.springboottemplate.common.file.exception.InvalidFilePathException;

/**
 * 文件路径与存储桶安全校验器，防止路径穿越、符号链接逃逸和响应头注入。
 */
public final class PathSecurityValidator {

  private static final Pattern BUCKET_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,62}$");
  private static final Pattern EXTENSION_PATTERN = Pattern.compile("^[a-zA-Z0-9]{1,16}$");
  private static final int MAX_KEY_LENGTH = 1024;

  private PathSecurityValidator() {}

  /**
   * 校验存储桶名称：仅允许小写字母、数字、下划线和连字符，且以字母或数字开头。
   */
  public static String validateBucket(String bucket) {
    if (bucket == null || bucket.isBlank()) {
      throw new InvalidFilePathException("Bucket name must not be blank");
    }
    if (!BUCKET_PATTERN.matcher(bucket).matches()) {
      throw new InvalidFilePathException("Invalid bucket name: " + bucket);
    }
    return bucket;
  }

  /**
   * 校验并规范化对象键（使用 '/' 分隔，不允许前导/尾随斜杠、空段、'.'、'..'、反斜杠、控制字符或冒号）。
   */
  public static String normalizeObjectKey(String rawKey) {
    if (rawKey == null || rawKey.isBlank()) {
      throw new InvalidFilePathException("Object key must not be blank");
    }
    if (rawKey.length() > MAX_KEY_LENGTH) {
      throw new InvalidFilePathException("Object key exceeds max length " + MAX_KEY_LENGTH);
    }
    rejectUnsafeChars(rawKey);
    if (rawKey.startsWith("/") || rawKey.endsWith("/")) {
      throw new InvalidFilePathException("Object key must not start or end with '/': " + rawKey);
    }
    String[] segments = rawKey.split("/", -1);
    for (String seg : segments) {
      if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
        throw new InvalidFilePathException("Invalid path segment in object key: " + rawKey);
      }
      if (seg.startsWith(".tmp")) {
        throw new InvalidFilePathException("Reserved segment in object key: " + rawKey);
      }
    }
    return rawKey;
  }

  /**
   * 校验并规范化列举前缀（允许空字符串或以 '/' 结尾的目录前缀）。
   */
  public static String normalizePrefix(String rawPrefix) {
    if (rawPrefix == null || rawPrefix.isEmpty()) {
      return "";
    }
    if (rawPrefix.length() > MAX_KEY_LENGTH) {
      throw new InvalidFilePathException("Prefix exceeds max length " + MAX_KEY_LENGTH);
    }
    rejectUnsafeChars(rawPrefix);
    String normalized = rawPrefix.startsWith("/") ? rawPrefix.substring(1) : rawPrefix;
    if (normalized.isEmpty()) {
      return "";
    }
    String[] segments = normalized.split("/", -1);
    for (int i = 0; i < segments.length; i++) {
      String seg = segments[i];
      if (".".equals(seg) || "..".equals(seg)) {
        throw new InvalidFilePathException("Invalid path segment in prefix: " + rawPrefix);
      }
      if (seg.isEmpty() && i < segments.length - 1) {
        throw new InvalidFilePathException("Empty segment in prefix: " + rawPrefix);
      }
    }
    return normalized;
  }

  /**
   * 解析目标路径并严格校验其位于 root 目录之内（不允许越界或等于 root 本身）。
   */
  public static Path resolveAndVerifyFile(Path root, String normalizedKey) {
    Path normalizedRoot = root.toAbsolutePath().normalize();
    Path resolved = normalizedRoot.resolve(normalizedKey).normalize();
    if (!resolved.startsWith(normalizedRoot) || resolved.equals(normalizedRoot)) {
      throw new InvalidFilePathException("Path escapes storage root: " + normalizedKey);
    }
    return resolved;
  }

  /**
   * 解析存储桶目录并校验其位于 baseDir 之内。
   */
  public static Path resolveBucketRoot(Path baseDir, String bucket) {
    String validBucket = validateBucket(bucket);
    Path normalizedBase = baseDir.toAbsolutePath().normalize();
    Path bucketRoot = normalizedBase.resolve(validBucket).normalize();
    if (!bucketRoot.startsWith(normalizedBase) || bucketRoot.equals(normalizedBase)) {
      throw new InvalidFilePathException("Bucket path escapes base directory: " + bucket);
    }
    return bucketRoot;
  }

  /**
   * 校验目标路径及其已存在路径不存在符号链接逃逸。
   */
  public static void verifyNoSymlinkEscape(Path bucketRoot, Path target) {
    if (Files.isSymbolicLink(target)) {
      throw new InvalidFilePathException("Symbolic links are not allowed: " + target.getFileName());
    }
    if (Files.exists(target) && Files.exists(bucketRoot)) {
      try {
        Path realRoot = bucketRoot.toRealPath();
        Path realTarget = target.toRealPath();
        if (!realTarget.startsWith(realRoot) || realTarget.equals(realRoot)) {
          throw new InvalidFilePathException("Resolved real path escapes bucket root");
        }
      } catch (IOException e) {
        throw new FileStorageException("Failed to verify real path", e);
      }
    }
  }

  /**
   * 从原始文件名安全提取扩展名（带点号，例如 ".png"），非法或无扩展名时返回空字符串。
   */
  public static String extractSafeExtension(String originalFilename) {
    if (originalFilename == null || originalFilename.isBlank()) {
      return "";
    }
    String clean = stripDirectory(originalFilename);
    int dotIdx = clean.lastIndexOf('.');
    if (dotIdx <= 0 || dotIdx == clean.length() - 1) {
      return "";
    }
    String ext = clean.substring(dotIdx + 1);
    if (!EXTENSION_PATTERN.matcher(ext).matches()) {
      return "";
    }
    return "." + ext.toLowerCase();
  }

  /**
   * 清洗文件名用于直接映射（去除路径分隔符与不安全字符）。
   */
  public static String stripDirectory(String filename) {
    if (filename == null) {
      return "";
    }
    int slash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
    return slash >= 0 ? filename.substring(slash + 1) : filename;
  }

  /**
   * 生成符合 RFC 5987 的 Content-Disposition 值，防止响应头注入。
   */
  public static String buildContentDisposition(String filename) {
    String base = stripDirectory(filename == null || filename.isBlank() ? "download" : filename);
    String sanitizedAscii = base.replaceAll("[\\r\\n\"\\\\]", "_");
    String asciiFallback = sanitizedAscii.replaceAll("[^\\x20-\\x7E]", "_");
    if (asciiFallback.isBlank()) {
      asciiFallback = "download";
    }
    String encoded =
        URLEncoder.encode(sanitizedAscii, StandardCharsets.UTF_8).replace("+", "%20");
    return "attachment; filename=\"" + asciiFallback + "\"; filename*=UTF-8''" + encoded;
  }

  private static void rejectUnsafeChars(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\0' || c == '\\' || c == ':' || c < 0x20 || c == 0x7F) {
        throw new InvalidFilePathException("Illegal character in path: " + value);
      }
    }
  }
}
