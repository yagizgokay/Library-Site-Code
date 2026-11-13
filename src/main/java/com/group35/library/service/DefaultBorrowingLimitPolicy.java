package com.group35.library.service;

import com.group35.library.domain.Member;
import org.springframework.stereotype.Component;

/**
 * BR-03 after CR-01 (SRS v1.2 SR-03, SR-04; client session 2 D2-01–D2-03): the limit depends on the
 * member's category: {@code library.limits.student} (3) and {@code library.limits.academic} (5).
 * This is the only {@link BorrowingLimitPolicy} bean. A changed value applies to the next limit check
 * only; existing loans are never touched (SR-04).
 */
@Component
public class DefaultBorrowingLimitPolicy implements BorrowingLimitPolicy {

    private final LibraryProperties props;

    public DefaultBorrowingLimitPolicy(LibraryProperties props) {
        this.props = props;
    }

    @Override
    public int maxActiveLoans(Member member) {
        LibraryProperties.Limits limits = props.limits();
        return switch (member.getCategory()) {
            case STUDENT -> limits.student();
            case ACADEMIC -> limits.academic();
        };
    }
}
