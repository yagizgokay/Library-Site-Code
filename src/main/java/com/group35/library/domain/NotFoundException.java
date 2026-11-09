package com.group35.library.domain;

public class NotFoundException extends LibraryException {
    public NotFoundException(String message) {
        super("NOT_FOUND", message);
    }
}
