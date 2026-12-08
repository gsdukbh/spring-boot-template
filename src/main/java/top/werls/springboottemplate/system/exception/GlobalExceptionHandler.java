package top.werls.springboottemplate.system.exception;

import io.jsonwebtoken.ExpiredJwtException;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import top.werls.springboottemplate.common.ResultData;
import top.werls.springboottemplate.common.file.exception.FileNotFoundStorageException;
import top.werls.springboottemplate.common.file.exception.FileSizeExceededException;
import top.werls.springboottemplate.common.file.exception.FileStorageException;
import top.werls.springboottemplate.common.file.exception.InvalidFilePathException;
import top.werls.springboottemplate.common.utils.MessageUtils;

/**
 * 全局异常处理
 *
 * @author leejiawei
 * @version 1
 * @since on 2022/2/8
 */
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

  private final MessageUtils messageUtils;

  public GlobalExceptionHandler(MessageUtils messageUtils) {
    this.messageUtils = messageUtils;
  }

  @ExceptionHandler(FileNotFoundStorageException.class)
  public ResultData<String> fileNotFoundExceptionHandler(
      FileNotFoundStorageException e, HttpServletResponse response) {
    log.warn("File not found: {}", e.getMessage());
    response.setStatus(HttpServletResponse.SC_NOT_FOUND);
    return ResultData.notFound(messageUtils.getMessage("notFound"));
  }

  @ExceptionHandler(InvalidFilePathException.class)
  public ResultData<String> invalidFilePathExceptionHandler(
      InvalidFilePathException e, HttpServletResponse response) {
    log.warn("Invalid file path: {}", e.getMessage());
    response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
    return ResultData.paramError("Invalid file path");
  }

  @ExceptionHandler(FileSizeExceededException.class)
  public ResultData<String> fileSizeExceededExceptionHandler(
      FileSizeExceededException e, HttpServletResponse response) {
    log.warn("File size exceeded: {}", e.getMessage());
    response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
    return ResultData.paramError(e.getMessage());
  }

  @ExceptionHandler(FileStorageException.class)
  public ResultData<String> fileStorageExceptionHandler(
      FileStorageException e, HttpServletResponse response) {
    log.error("File storage error: {}", e.getMessage(), e);
    response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
    return ResultData.systemError("File storage operation failed");
  }

  @ExceptionHandler(ExpiredJwtException.class)
  public ResultData<String> defaultExpiredJwtExceptionHandler(
      ExpiredJwtException e, HttpServletResponse response) {
    log.error("Exception:{}", e.getMessage());
    response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
    return ResultData.systemError("JWT token expired");
  }

  @ExceptionHandler(Exception.class)
  public ResultData<String> defaultExceptionHandler(Exception e, HttpServletResponse response) {
    log.error("Exception:{}", e.getMessage());
    response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
    return ResultData.systemError(e.getLocalizedMessage());
  }
}
