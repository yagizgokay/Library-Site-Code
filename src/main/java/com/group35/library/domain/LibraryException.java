package com.group35.library.domain;

/** Base type for every business-rule violation. {@code code} is shown to users and logged. */
public class LibraryException extends RuntimeException {
    private final String code;

    public LibraryException(String code, String message) {
        super(message);
        this.code = code;
    }

    /** Keeps the technical cause for the log; the message stays the plain-language sentence (NFR-08). */
    public LibraryException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
