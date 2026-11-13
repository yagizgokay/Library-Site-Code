package com.group35.library.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Tunable circulation rules (see SRS). Values are in application.yml under {@code library.*}.
 *
 * @param loanDays BR-04 loan period in days
 * @param holdDays BR-05 pickup window for a READY reservation in calendar days (CR-02: 2)
 * @param limits   BR-03 borrowing limit per member category (CR-01, SRS v1.2)
 */
@ConfigurationProperties(prefix = "library")
public record LibraryProperties(
        @DefaultValue("14") int loanDays,
        @DefaultValue("2") int holdDays,
        @DefaultValue Limits limits) {

    /**
     * BR-03 after CR-01 (client session 2 D2-01): {@code library.limits.student} and
     * {@code library.limits.academic}. Replaces the v1.1 single {@code library.default-limit}.
     *
     * @param student  limit for {@code MemberCategory.STUDENT} (incl. postgraduates, D2-02)
     * @param academic limit for {@code MemberCategory.ACADEMIC} (academic staff incl. research assistants)
     */
    public record Limits(
            @DefaultValue("3") int student,
            @DefaultValue("5") int academic) {
    }
}
