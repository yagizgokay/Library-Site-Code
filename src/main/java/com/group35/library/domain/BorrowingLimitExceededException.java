package com.group35.library.domain;

public class BorrowingLimitExceededException extends LibraryException {
    public BorrowingLimitExceededException(String message) {
        super("BORROWING_LIMIT_EXCEEDED", message);
    }
}
