package com.example.service;

/** An error the caller can act on. The code is safe to return and log. */
public class ApiException extends RuntimeException {
    final int status;
    final String code;

    public ApiException(int status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }
}
