package net.skycomposer.sgc.database.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblem;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblemKind;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.Capture;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CaptureHealth;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CaptureState;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedChange;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedTransaction;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedValue;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.ChangeKind;

/** The values of change capture (ADR-213): names that reach the database are identifiers, and nothing is shared. */
class NativeTransactionLogReaderTest {
    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void aCaptureTakesOnlyLowerCaseIdentifiers() {
        assertThat(new Capture("bank", "sgc_capture_bank").name()).isEqualTo("sgc_capture_bank");
        assertThatThrownBy(() -> new Capture("Bank", "capture")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("schema 'Bank'");
        assertThatThrownBy(() -> new Capture("bank", "drop table; --")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("name");
        final String tooLong = "x".repeat(64);
        assertThatThrownBy(() -> new Capture("bank", tooLong)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Capture(null, "capture")).isInstanceOf(NullPointerException.class);
    }

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aTransactionIsTheGatewaysOnlyWithItsMark() {
        final CapturedTransaction own = transaction(Optional.of("sgc_gateway"));
        final CapturedTransaction direct = transaction(Optional.empty());
        final CapturedTransaction other = transaction(Optional.of("another_replicator"));

        assertThat(own.madeBy("sgc_gateway")).isTrue();
        assertThat(direct.madeBy("sgc_gateway")).isFalse();
        assertThat(other.madeBy("sgc_gateway")).isFalse();
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void aTransactionCopiesItsChangesAndAChangeKeepsANullValue() {
        final List<CapturedValue> values = new ArrayList<>(Arrays.asList(new CapturedValue("id", "1"),
                new CapturedValue("note", null)));
        final List<CapturedChange> changes = new ArrayList<>(List.of(new CapturedChange(ChangeKind.INSERT, "bank",
                "account", values)));
        final CapturedTransaction transaction = new CapturedTransaction("0/16B3748", Instant.EPOCH, Optional.empty(),
                changes);
        values.clear();
        changes.clear();

        assertThat(transaction.changes()).singleElement().satisfies(change -> assertThat(change.values())
                .containsExactly(new CapturedValue("id", "1"), new CapturedValue("note", null)));
        final List<CapturedValue> kept = transaction.changes().getFirst().values();
        assertThatThrownBy(kept::clear)
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> new CapturedValue(null, "1")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CapturedChange(null, "bank", "account", List.of()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CapturedTransaction("0/1", Instant.EPOCH, null, List.of()))
                .isInstanceOf(NullPointerException.class);
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void aHealthAndAProblemNameWhatTheyAreAbout() {
        assertThat(new CaptureHealth(CaptureState.LOST, 0).state()).isEqualTo(CaptureState.LOST);
        assertThatThrownBy(() -> new CaptureHealth(null, 0)).isInstanceOf(NullPointerException.class);
        final CaptureProblem problem = new CaptureProblem(CaptureProblemKind.TABLE_WITHOUT_KEY, "bank.ledger",
                "E-PG-17: ...");
        assertThat(problem.subject()).isEqualTo("bank.ledger");
        assertThatThrownBy(() -> new CaptureProblem(CaptureProblemKind.TABLE_WITHOUT_KEY, null, ""))
                .isInstanceOf(NullPointerException.class);
    }

    private static CapturedTransaction transaction(final Optional<String> mark) {
        return new CapturedTransaction("0/16B3748", Instant.parse("2026-12-20T10:00:00Z"), mark, List.of());
    }
}
