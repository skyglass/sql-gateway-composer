package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;

class ProviderReadPositionsTest {
    private final List<String> opened = new ArrayList<>();
    private final LoggedAsynchronousWrites log = mock(LoggedAsynchronousWrites.class);

    private ProviderReadPositions positions(final LogApplier.ApplySession... sessions) {
        final java.util.Deque<LogApplier.ApplySession> next = new java.util.ArrayDeque<>(List.of(sessions));
        return new ProviderReadPositions(database -> {
            this.opened.add(database);
            return next.isEmpty() ? Optional.empty() : Optional.of(next.poll());
        }, this.log);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsEachPositionOnTheOneApplySessionItKeepsPerDatabase() throws ProviderException {
        final LogApplier.ApplySession session = mock(LogApplier.ApplySession.class);
        when(session.appliedPosition("bank")).thenReturn(4L, 5L);
        final ProviderReadPositions positions = positions(session);

        assertThat(positions.applied("rewind-bank-copy", "bank")).isEqualTo(4);
        assertThat(positions.applied("rewind-bank-copy", "bank")).isEqualTo(5);
        assertThat(this.opened).containsExactly("rewind-bank-copy");

        positions.close();
        verify(session).close();
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void opensTheSessionAgainOnceItsConnectionIsLost() throws ProviderException {
        final LogApplier.ApplySession lost = mock(LogApplier.ApplySession.class);
        when(lost.appliedPosition("bank")).thenReturn(3L)
                .thenThrow(new ProviderException("57P01", "terminating connection", null));
        final LogApplier.ApplySession fresh = mock(LogApplier.ApplySession.class);
        when(fresh.appliedPosition("bank")).thenReturn(6L);
        final ProviderReadPositions positions = positions(lost, fresh);

        assertThat(positions.applied("rewind-bank", "bank")).isEqualTo(3);
        assertThat(positions.applied("rewind-bank", "bank")).isEqualTo(6);

        verify(lost).close();
        assertThat(this.opened).containsExactly("rewind-bank", "rewind-bank");
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void refusesADatabaseWithoutAnApplyLogin() {
        final ProviderException refused = catchThrowableOfType(ProviderException.class,
                () -> positions().applied("branch", "bank"));

        assertThat(refused.sqlState()).isEqualTo("08001");
        assertThat(refused.getMessage()).contains("branch");
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void takesTheHeadOfTheSchemasLogOnItsReferenceAndZeroForNoLog() {
        when(this.log.logs()).thenReturn(List.of(new LoggedAsynchronousWrites.SchemaLog("rewind-bank", "bank", 9),
                new LoggedAsynchronousWrites.SchemaLog("branch", "bank", 20),
                new LoggedAsynchronousWrites.SchemaLog("rewind-bank", "ledger", 30)));

        assertThat(positions().head("rewind-bank", "bank")).isEqualTo(9);
        assertThat(positions().head("rewind-bank", "cards")).isZero();
    }
}
