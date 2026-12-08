package top.werls.springboottemplate.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.werls.springboottemplate.common.file.FileManagers;
import top.werls.springboottemplate.common.file.impl.FileLocal;
import top.werls.springboottemplate.common.file.metadata.FileMetadataStore;
import top.werls.springboottemplate.common.file.metadata.NoOpFileMetadataStore;
import top.werls.springboottemplate.common.file.strategy.CasShardingStrategy;
import top.werls.springboottemplate.common.file.strategy.DateHashShardingStrategy;
import top.werls.springboottemplate.common.file.strategy.DirectPathStrategy;
import top.werls.springboottemplate.common.file.strategy.StoragePathStrategy;

/**
 * 文件存储管理器自动装配配置
 *
 * @author Jiawei Lee
 * @version 2
 * @date created 2022/7/20
 */
@Configuration
public class FileConfig {

  private final ConfigProperties configProperties;

  public FileConfig(ConfigProperties configProperties) {
    this.configProperties = configProperties;
  }

  @Bean
  @ConditionalOnMissingBean
  public StoragePathStrategy storagePathStrategy() {
    return switch (configProperties.getFileConfig().getPathStrategy()) {
      case DATE_HASH -> new DateHashShardingStrategy();
      case CAS -> new CasShardingStrategy();
      case DIRECT -> new DirectPathStrategy();
    };
  }

  @Bean
  @ConditionalOnMissingBean
  public FileMetadataStore fileMetadataStore() {
    return new NoOpFileMetadataStore();
  }

  @Bean
  @ConditionalOnMissingBean
  public FileManagers fileManagers(
      StoragePathStrategy storagePathStrategy, FileMetadataStore fileMetadataStore) {
    ConfigProperties.FileProperties fileProps = configProperties.getFileConfig();
    return switch (fileProps.getType()) {
      case LOCAL -> new FileLocal(fileProps, storagePathStrategy, fileMetadataStore);
      case MINIO -> throw new UnsupportedOperationException(
          "MINIO storage backend is not configured yet; provide a custom FileManagers bean");
    };
  }
}
