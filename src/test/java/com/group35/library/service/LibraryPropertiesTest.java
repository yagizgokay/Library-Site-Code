package com.group35.library.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

/** The {@code @DefaultValue}s used when a property is missing from the configuration. */
class LibraryPropertiesTest {

    @Test
    @DisplayName("CR-02: with library.hold-days not set, the bound default pickup window is 2 days")
    void defaultHoldDaysIsTwo() {
        LibraryProperties props = new Binder(new MapConfigurationPropertySource())
                .bindOrCreate("library", LibraryProperties.class);

        assertThat(props.holdDays()).isEqualTo(2);
    }
}
