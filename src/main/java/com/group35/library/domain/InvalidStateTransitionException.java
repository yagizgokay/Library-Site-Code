package com.group35.library.domain;

public class InvalidStateTransitionException extends LibraryException {
    public InvalidStateTransitionException(String message) {
        super("INVALID_STATE_TRANSITION", message);
    }
}
