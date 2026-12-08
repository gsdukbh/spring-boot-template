package top.werls.springboottemplate.config;

import jakarta.validation.constraints.NotBlank;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;
import top.werls.springboottemplate.common.file.strategy.PathStrategyType;

/**
 * @author Jiawei Lee
 * @version TODO
 * @date created 2022/7/20
 * @since on
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "env")
public class ConfigProperties {
  /** app 名称 */
  private String appName = "template";

  private String version = "0.0.1";
  private boolean isEnableSwagger = false;
  private FileProperties fileConfig = new FileProperties();
  private JwtProperties jwt = new JwtProperties();

  @Data
  public static class FileProperties {
    /** 存储类型 */
    private StorageType type = StorageType.LOCAL;

    /** 本地存储根目录（默认相对路径，避免无 root 权限报错） */
    private String path = "./upload";

    /** 默认存储桶 */
    private String defaultBucket = "default";

    /** 本地目录分片策略（DATE_HASH / CAS / DIRECT） */
    private PathStrategyType pathStrategy = PathStrategyType.DATE_HASH;

    /** 上传时是否单遍计算 SHA-256 校验和（CAS 模式下强制开启） */
    private boolean computeHash = true;

    /** 单文件大小上限（<= 0 或 null 表示不限制），默认 100MB */
    private DataSize maxFileSize = DataSize.ofMegabytes(100);

    /** 原子写入暂存目录名（位于 path 下，同挂载点保证 ATOMIC_MOVE） */
    private String tempDirName = ".tmp";

    /** 残留临时文件清理存活阈值，默认 24 小时 */
    private Duration tempFileTtl = Duration.ofHours(24);

    /** 删除文件后是否自动向上裁剪空叶子分片目录 */
    private boolean pruneEmptyDirsOnDelete = true;

    /** 流式 I/O 缓冲区大小（字节），默认 64KB */
    private int ioBufferSize = 64 * 1024;

    /** 分页列举单页最大数量上限 */
    private int listMaxLimit = 1000;

    /** Caffeine 热元数据缓存配置 */
    private CacheProperties cache = new CacheProperties();

    @Data
    public static class CacheProperties {
      /** 是否启用热元数据缓存 */
      private boolean enabled = true;

      /** 最大缓存条目数 */
      private long maximumSize = 100_000L;

      /** 写入后过期时间 */
      private Duration expireAfterWrite = Duration.ofMinutes(10);
    }
  }

  @Data
  public static class JwtProperties {
    private Integer expire = 30;
    private String tokenHeader = "Authorization";
    private String tokenPrefix = "Bearer ";
    @NotBlank
    private RSAPrivateKey privateKey;
    @NotBlank private RSAPublicKey publicKey;
  }
}
