package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

import net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase;

// [utest -> dsn~exclusive-replicable-virtual-schemas~1]
class ExclusiveSchemasHealthIndicatorTest {
    private final ExclusiveSchemaDeclarerUseCase declarer = mock(ExclusiveSchemaDeclarerUseCase.class);
    private final ExclusiveSchemasHealthIndicator indicator = new ExclusiveSchemasHealthIndicator(this.declarer);

    @Test
    void isUpWhileEveryDatabaseIsReadyAndDownNamingEachOtherOne() {
        when(this.declarer.checkReadiness()).thenReturn(List.of())
                .thenReturn(List.of("E-SGC-158: bank on rewind-bank-copy"));
        assertThat(this.indicator.health().getStatus()).isEqualTo(Status.UP);
        assertThat(this.indicator.health().getDetails()).containsEntry("databases",
                List.of("E-SGC-158: bank on rewind-bank-copy"));
    }
}
