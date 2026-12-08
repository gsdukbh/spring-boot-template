package top.werls.springboottemplate.common.file.model;

/**
 * 字节区间值对象（用于 Range 断点续传与分片读取）
 *
 * @param offset 起始偏移（含，>= 0）
 * @param length 读取字节长度（>= 0）
 */
public record ByteRange(long offset, long length) {

  public ByteRange {
    if (offset < 0) {
      throw new IllegalArgumentException("Range offset must be >= 0: " + offset);
    }
    if (length < 0) {
      throw new IllegalArgumentException("Range length must be >= 0: " + length);
    }
  }
}
