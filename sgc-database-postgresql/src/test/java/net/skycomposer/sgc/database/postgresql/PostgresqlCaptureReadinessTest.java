package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblem;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblemKind;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.Capture;

/** What keeps PostgreSQL from capturing a schema, each with its error code and what to do (ADR-212, ADR-213). */
class PostgresqlCaptureReadinessTest {
    private static final Capture BANK = new Capture("bank", "sgc_capture_bank");

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aDatabasePreparedAsTheGuideSaysHasNoProblem() {
        assertThat(PostgresqlCaptureReadiness.problems(new PostgresqlCaptureReadiness.Facts("logical", "10GB", true,
                false, true, List.of()), BANK, "sgc_capture")).isEmpty();
    }

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void namesEveryProblemInTheOrderTheDbaFixesThem() {
        final List<CaptureProblem> problems = PostgresqlCaptureReadiness.problems(new PostgresqlCaptureReadiness.Facts(
                "replica", "-1", false, false, false, List.of("ledger")), BANK, "sgc_capture");

        assertThat(problems).extracting(CaptureProblem::kind).containsExactly(CaptureProblemKind.LOGICAL_DECODING_OFF,
                CaptureProblemKind.NO_RIGHT_TO_CAPTURE, CaptureProblemKind.UNBOUNDED_LOG_RETENTION,
                CaptureProblemKind.PUBLICATION_MISSING, CaptureProblemKind.TABLE_WITHOUT_KEY);
        assertThat(problems).extracting(CaptureProblem::subject).containsExactly("wal_level", "sgc_capture",
                "max_slot_wal_keep_size", "sgc_capture_bank", "bank.ledger");
        assertThat(problems.getFirst().message()).startsWith("E-PG-13").contains("replica").contains("logical");
        assertThat(problems.get(1).message()).startsWith("E-PG-14").contains("REPLICATION");
        assertThat(problems.get(2).message()).startsWith("E-PG-15").contains("max_slot_wal_keep_size");
        assertThat(problems.get(3).message()).startsWith("E-PG-16")
                .contains("CREATE PUBLICATION sgc_capture_bank FOR TABLES IN SCHEMA bank");
        assertThat(problems.get(4).message()).startsWith("E-PG-17").contains("REPLICA IDENTITY");
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void aSuperuserCreatesTheMissingPublicationItself() {
        assertThat(PostgresqlCaptureReadiness.problems(new PostgresqlCaptureReadiness.Facts("logical", "32MB", true,
                true, false, List.of()), BANK, "postgres")).isEmpty();
    }
}
