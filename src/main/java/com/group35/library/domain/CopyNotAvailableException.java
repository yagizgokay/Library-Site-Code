package com.group35.library.domain;

public class CopyNotAvailableException extends LibraryException {
    public CopyNotAvailableException(String message) {
        super("COPY_NOT_AVAILABLE", message);
    }
}
