package com.example.epmmformquery.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ContextPrefixTest {

    @Test
    void anEmptyPrefixMeansTheRootPathNotNoPath() {
        assertThat(ContextPrefix.cookiePath("")).isEqualTo("/");
        assertThat(ContextPrefix.cookiePath(null)).isEqualTo("/");
    }

    @Test
    void aRealPrefixIsUsedAsIs() {
        assertThat(ContextPrefix.cookiePath("/gui_epmmFormQuery")).isEqualTo("/gui_epmmFormQuery");
    }
}
