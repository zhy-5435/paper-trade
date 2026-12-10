package com.stocksim.common.properties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MatchPropertiesTest {

    @Test
    void bindsPerformanceRoundDefaults() {
        MatchProperties properties = bind(Map.of());

        assertThat(properties.getEngine()).isEqualTo("striped");
        assertThat(properties.getStripes()).isBetween(1, 4);
        assertThat(properties.getQueueCapacity()).isEqualTo(10000);
        assertThat(properties.getJournal().getBatchSize()).isEqualTo(64);
        assertThat(properties.getJournal().getLingerMs()).isEqualTo(2);
        assertThat(properties.isTestMode()).isFalse();
    }

    @Test
    void bindsNestedJournalConfiguration() {
        MatchProperties properties = bind(Map.of(
                "stocksim.match.engine", "striped",
                "stocksim.match.stripes", "8",
                "stocksim.match.journal.batch-size", "128",
                "stocksim.match.journal.retry", "2"));

        assertThat(properties.getEngine()).isEqualTo("striped");
        assertThat(properties.getStripes()).isEqualTo(8);
        assertThat(properties.getJournal().getBatchSize()).isEqualTo(128);
        assertThat(properties.getJournal().getRetry()).isEqualTo(2);
    }

    @Test
    void rejectsUnknownEngineAndInvalidCapacity() {
        assertThatThrownBy(() -> bind(Map.of("stocksim.match.engine", "unknown")))
                .isInstanceOf(org.springframework.boot.context.properties.bind.BindException.class)
                .hasMessageContaining("stocksim.match");
        assertThatThrownBy(() -> bind(Map.of("stocksim.match.queue-capacity", "0")))
                .isInstanceOf(org.springframework.boot.context.properties.bind.BindException.class)
                .hasMessageContaining("stocksim.match");
    }

    private MatchProperties bind(Map<String, Object> values) {
        return values.isEmpty() ? new MatchProperties()
                : new Binder(new MapConfigurationPropertySource(values))
                        .bind("stocksim.match", MatchProperties.class).get();
    }
}
