package com.traceguard.datasource;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

@RestControllerAdvice(assignableTypes = {DataSourceController.class, SchemaDiscoveryController.class})
public class DataSourceApiAdvice extends RequestBodyAdviceAdapter {
    public static final int MAX_BODY_BYTES = 2048;

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) {
        return (parameter.getContainingClass() == DataSourceController.class
                || parameter.getContainingClass() == SchemaDiscoveryController.class)
                && (parameter.getParameterType() == ConnectionValidationRequest.class
                        || parameter.getParameterType() == SchemaDiscoveryRequest.class);
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage inputMessage, MethodParameter parameter,
            Type targetType, Class<? extends HttpMessageConverter<?>> converterType) throws IOException {
        long declaredLength = inputMessage.getHeaders().getContentLength();
        if (declaredLength > MAX_BODY_BYTES) throw new PayloadTooLargeException();
        return new HttpInputMessage() {
            @Override public HttpHeaders getHeaders() { return inputMessage.getHeaders(); }
            @Override public InputStream getBody() throws IOException { return new LimitedInputStream(inputMessage.getBody(), MAX_BODY_BYTES); }
        };
    }

    @ExceptionHandler(PayloadTooLargeException.class)
    public ResponseEntity<DataSourceErrorResponse> tooLarge() {
        return ResponseEntity.status(413).body(new DataSourceErrorResponse("request_too_large", "Connection validation request is too large"));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<DataSourceErrorResponse> malformed(HttpMessageNotReadableException exception) {
        if (hasPayloadLimit(exception)) return tooLarge();
        return ResponseEntity.badRequest().body(new DataSourceErrorResponse("invalid_request", "Request body is invalid"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<DataSourceErrorResponse> invalid(MethodArgumentNotValidException exception) {
        return ResponseEntity.badRequest().body(new DataSourceErrorResponse("invalid_request", "One or more request fields are invalid"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<DataSourceErrorResponse> status(ResponseStatusException exception) {
        HttpStatus status = HttpStatus.valueOf(exception.getStatusCode().value());
        String code = status.is4xxClientError() ? "request_rejected" : "target_connection_failed";
        String message = exception.getReason() == null ? "Target validation failed" : exception.getReason();
        return ResponseEntity.status(status).body(new DataSourceErrorResponse(code, message));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<DataSourceErrorResponse> unexpected(Exception exception) {
        return ResponseEntity.internalServerError().body(new DataSourceErrorResponse("internal_error", "Connection validation failed"));
    }

    private boolean hasPayloadLimit(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause())
            if (current instanceof PayloadTooLargeException) return true;
        return false;
    }

    private static final class LimitedInputStream extends FilterInputStream {
        private final int limit;
        private int count;
        LimitedInputStream(InputStream input, int limit) { super(input); this.limit = limit; }

        @Override public int read() throws IOException {
            if (count >= limit) {
                if (super.read() >= 0) throw new PayloadTooLargeException();
                return -1;
            }
            int value = super.read();
            if (value >= 0) count++;
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            int remaining = limit - count;
            if (remaining <= 0) return read() < 0 ? -1 : throwTooLarge();
            int read = super.read(bytes, offset, Math.min(length, remaining + 1));
            if (read > remaining) throw new PayloadTooLargeException();
            if (read > 0) count += read;
            return read;
        }

        private int throwTooLarge() { throw new PayloadTooLargeException(); }
    }
}
