package com.group35.library.domain;

public class NotAuthorizedException extends LibraryException {
    public NotAuthorizedException(String message) {
        super("NOT_AUTHORIZED", message);
    }
}
