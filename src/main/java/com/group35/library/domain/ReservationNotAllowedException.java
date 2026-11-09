package com.group35.library.domain;

public class ReservationNotAllowedException extends LibraryException {
    public ReservationNotAllowedException(String message) {
        super("RESERVATION_NOT_ALLOWED", message);
    }
}
