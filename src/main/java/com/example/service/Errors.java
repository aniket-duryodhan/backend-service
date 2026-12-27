package com.example.service;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Parser and database messages can quote member data, so only the error type is logged or returned. */
@RestControllerAdvice
public class Errors {

    private static final Logger log = LoggerFactory.getLogger(Errors.class);

    @ExceptionHandler
    ResponseEntity<Map<String, Object>> handle(Exception e) {
        if (e instanceof ApiException a) return body(a.status, a.code);
        if (e instanceof HttpMessageNotReadableException) return body(400, "BODY_NOT_READABLE");
        if (e instanceof ErrorResponse r) return body(r.getStatusCode().value(), "REQUEST_NOT_VALID");
        StackTraceElement at = e.getStackTrace().length > 0 ? e.getStackTrace()[0] : null;
        log.atError().addKeyValue("error_type", e.getClass().getName()).addKeyValue("at", String.valueOf(at)).log("request_failed");
        return body(500, "INTERNAL_ERROR");
    }

    private static ResponseEntity<Map<String, Object>> body(int status, String code) {
        return ResponseEntity.status(status).body(Map.of("error", code, "request_id", String.valueOf(MDC.get("request_id"))));
    }
}
