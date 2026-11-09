package com.group35.library.domain;

/** An inactive (suspended / left) member may not borrow. */
public class MemberInactiveException extends LibraryException {
    public MemberInactiveException(String message) {
        super("MEMBER_INACTIVE", message);
    }
}
