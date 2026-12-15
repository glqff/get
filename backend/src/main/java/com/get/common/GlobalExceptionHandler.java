package com.get.common;

import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 显式指定 JSON：事件流接口（produces = text/event-stream）在鉴权失败时也要能把错误写回去，
     * 否则内容协商失败，异常会漏到容器里变成 500 和一段堆栈。
     */
    @ExceptionHandler(BizException.class)
    public ResponseEntity<R<Void>> biz(BizException e) {
        int c = e.getCode();
        return ResponseEntity.status(c == 401 || c == 403 || c == 404 || c == 413 ? c : 200)
                .contentType(MediaType.APPLICATION_JSON).body(R.fail(e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public R<Void> invalid(MethodArgumentNotValidException e) {
        var fe = e.getBindingResult().getFieldError();
        return R.fail(400, fe == null ? "参数错误" : fe.getField() + " " + fe.getDefaultMessage());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public R<Void> dup(DuplicateKeyException e) {
        return R.fail(409, "名称、编码或标识已存在");
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public R<Void> tooLarge(MaxUploadSizeExceededException e) {
        return R.fail(413, "文件超过 100MB 限制");
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void clientGone(AsyncRequestNotUsableException e) {
        // SSE 客户端断开，忽略
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public R<Void> notFound(Exception e, HttpServletResponse resp) {
        resp.setStatus(404);
        return R.fail(404, "接口不存在");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public R<Void> method(Exception e, HttpServletResponse resp) {
        resp.setStatus(405);
        return R.fail(405, "不支持的请求方法");
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class,
            HttpMessageNotReadableException.class, MissingServletRequestPartException.class})
    public R<Void> badRequest(Exception e, HttpServletResponse resp) {
        resp.setStatus(400);
        return R.fail(400, "请求参数错误");
    }

    @ExceptionHandler(Exception.class)
    public R<Void> other(Exception e, HttpServletResponse resp) {
        log.error("unhandled error", e);
        resp.setStatus(500);
        return R.fail(500, "服务器错误: " + e.getMessage());
    }
}
