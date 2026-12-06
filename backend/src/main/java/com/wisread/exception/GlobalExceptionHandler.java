package com.wisread.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 全局异常处理器。
 * 通过 {@code @RestControllerAdvice} 拦截整个应用的异常，将其统一转换为
 * {@link ErrorResponse} 结构的 JSON 响应，避免异常信息直接暴露给客户端。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 处理配额超限异常 {@link QuotaExceededException}。
     * 映射为 HTTP 429，按需求文档 10.5 返回结构化错误体：
     * 错误码 + 超限维度 + 已用量 + 上限 + 提示消息 + 恢复/重置时间。
     * Spring 会优先匹配子类异常的 @ExceptionHandler，不会落入 ApiException 分支。
     */
    @ExceptionHandler(QuotaExceededException.class)
    public ResponseEntity<QuotaExceededResponse> handleQuotaExceeded(
            QuotaExceededException exception, HttpServletRequest request) {
        log.warn("配额超限拒绝 path={} quotaKey={} used={} limit={} period={} resetTime={}",
                request.getRequestURI(), exception.getQuotaKey(), exception.getUsed(),
                exception.getLimit(), exception.getPeriod(), exception.getResetTime());
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .body(new QuotaExceededResponse(
                        QuotaExceededResponse.CODE_QUOTA_EXCEEDED,
                        exception.getQuotaKey(),
                        exception.getUsed(),
                        exception.getLimit(),
                        exception.getMessage(),
                        exception.getResetTime()));
    }

    /**
     * 处理业务异常 {@link ApiException}。
     * 直接采用异常中携带的 HTTP 状态码与消息返回，体现业务自定义错误。
     */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handleApiException(ApiException exception, HttpServletRequest request) {
        log.warn("业务异常响应 path={} status={} message={}",
                request.getRequestURI(), exception.getStatus().value(), exception.getMessage());
        return ResponseEntity
                .status(exception.getStatus())
                .body(new ErrorResponse(exception.getStatus().value(), exception.getMessage()));
    }

    /**
     * 处理参数校验失败（@Valid 注解触发）。
     * 提取首个字段错误消息返回 400；消息文案由各 DTO 的注解 message 指定（中文）。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(
            MethodArgumentNotValidException exception, HttpServletRequest request) {
        String message = exception.getBindingResult()
                .getFieldErrors()
                .stream()
                .findFirst()
                .map(error -> error.getDefaultMessage())
                .orElse("请求参数不合法");
        log.warn("参数校验失败 path={} message={}", request.getRequestURI(), message);
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse(HttpStatus.BAD_REQUEST.value(), message));
    }

    /**
     * 处理上传文件超过大小限制。
     * 返回 413 并提示文件超过 100MB 限制。
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ErrorResponse> handleMaxUploadSize(
            MaxUploadSizeExceededException exception, HttpServletRequest request) {
        log.warn("上传文件超过大小限制 path={}", request.getRequestURI());
        return ResponseEntity
                .status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(new ErrorResponse(HttpStatus.PAYLOAD_TOO_LARGE.value(), "file exceeds 100MB limit"));
    }

    /**
     * 兜底处理未被上述规则捕获的未知异常。
     * 记录完整堆栈以便排查，对客户端仅返回模糊的 500 信息，避免泄露内部细节。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleUnknown(Exception exception) {
        log.error("Unhandled exception", exception);
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse(HttpStatus.INTERNAL_SERVER_ERROR.value(), "internal server error"));
    }
}
