package com.group35.library.domain;

public class ConcurrentLoanException extends LibraryException {
    public ConcurrentLoanException(String message) {
        super("CONCURRENT_LOAN", message);
    }

    public ConcurrentLoanException(String message, Throwable cause) {
        super("CONCURRENT_LOAN", message, cause);
    }
}
