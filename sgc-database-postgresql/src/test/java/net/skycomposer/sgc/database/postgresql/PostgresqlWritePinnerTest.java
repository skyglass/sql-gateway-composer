package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SlotKind;
import net.skycomposer.sgc.database.spi.WritePinning;

// [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
class PostgresqlWritePinnerTest {

    @Test
    void givesEachDrawnValueASlotAfterTheWritesOwnParametersAndEveryClockOneSlot() {
        final WritePinning pinned = pin("INSERT INTO bank.transfers (id, amount, booked_at, at2, share) VALUES "
                + "(gen_random_uuid(), $1, now(), CURRENT_TIMESTAMP, random())");
        assertThat(pinned.refusal()).isEmpty();
        assertThat(pinned.rewritten()).isEqualTo(
                "INSERT INTO bank.transfers (id, amount, booked_at, at2, share) VALUES ($2, $1, $3, $3, $4)");
        assertThat(pinned.slots()).containsExactly(new WritePinning.Slot(2, SlotKind.DRAWN_UUID, "gen_random_uuid()"),
                new WritePinning.Slot(3, SlotKind.ACCEPTANCE_TIME, "now(), CURRENT_TIMESTAMP"),
                new WritePinning.Slot(4, SlotKind.DRAWN_NUMBER, "random()"));
        assertThat(pinned.target()).contains(RelationName.of("bank", "transfers"));
        assertThat(pinned.privileges()).containsExactly("INSERT");
    }

    @Test
    void pinsTheSessionsValuesAndDescendsIntoAFunctionWhoseResultDependsOnlyOnItsArguments() {
        final WritePinning pinned = pin("INSERT INTO transfers (a, b, c, d) VALUES (upper(current_user), "
                + "session_user, current_schema, pg_catalog.current_schema())");
        assertThat(pinned.rewritten()).isEqualTo("INSERT INTO transfers (a, b, c, d) VALUES (upper($1), $2, $3, $4)");
        assertThat(pinned.slots()).extracting(WritePinning.Slot::kind).containsExactly(SlotKind.SESSION_LOGIN,
                SlotKind.SESSION_LOGIN, SlotKind.SESSION_SCHEMA, SlotKind.SESSION_SCHEMA);
        assertThat(pinned.target()).contains(RelationName.of(null, "transfers"));
    }

    @Test
    void aWriteWithoutValuesToPinKeepsItsText() {
        final WritePinning pinned = pin("DELETE FROM bank.transfers WHERE amount > 10");
        assertThat(pinned.rewritten()).isEqualTo("DELETE FROM bank.transfers WHERE amount > 10");
        assertThat(pinned.slots()).isEmpty();
        assertThat(pinned.privileges()).containsExactly("DELETE");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "INSERT INTO bank.t (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET id = 2 | INSERT,UPDATE",
        "INSERT INTO bank.t (id) VALUES (1) ON CONFLICT DO NOTHING                 | INSERT",
        "INSERT INTO bank.t DEFAULT VALUES                                         | INSERT",
        "UPDATE bank.t SET id = 1                                                  | UPDATE",
        "MERGE INTO bank.t USING bank.s ON t.id = s.id WHEN MATCHED THEN UPDATE SET id = 1 WHEN MATCHED AND s.id > 1 THEN DELETE WHEN NOT MATCHED THEN INSERT (id) VALUES (1) | UPDATE,DELETE,INSERT"})
    void namesThePrivilegesTheWriteNeeds(final String sql, final String privileges) {
        assertThat(pin(sql).privileges()).isEqualTo(Set.of(privileges.split(",")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "INSERT INTO bank.t (id) SELECT gen_random_uuid() FROM bank.s | E-PG-18",
        "UPDATE bank.t SET amount = random()                          | E-PG-18",
        "INSERT INTO bank.t (id) VALUES (clock_timestamp())           | E-PG-19",
        "INSERT INTO bank.t (id) VALUES (timeofday())                 | E-PG-19",
        "INSERT INTO bank.t (id) VALUES (txid_current())              | E-PG-20",
        "INSERT INTO bank.t (id) VALUES (nextval('bank.s'))           | E-PG-21",
        "INSERT INTO bank.t (id) VALUES (bank.fee(1))                 | E-PG-20",
        "INSERT INTO bank.t (id) VALUES (a.b.fee(1))                  | E-PG-20",
        "INSERT INTO bank.t (id) VALUES (current_date)                | E-PG-20",
        "INSERT INTO bank.t (id) VALUES (localtimestamp)              | E-PG-20",
        "INSERT INTO bank.t (id) VALUES (upper(txid_current()::text)) | E-PG-20"})
    void refusesAValueItCannotKeepTheSameAndSaysWhatToWriteInstead(final String sql, final String rule) {
        final WritePinning.Refusal refusal = pin(sql).refusal().orElseThrow();
        assertThat(refusal.rule()).isEqualTo(rule);
        assertThat(refusal.sqlState()).isEqualTo("0A000");
        assertThat(refusal.message()).startsWith(rule + ":").contains("instead");
    }

    @Test
    void drawsAValueOfEachRowOfAValuesListAndOfADefaultValuesWrite() {
        assertThat(pin("INSERT INTO bank.t (a) VALUES (random()), (uuidv4())").slots())
                .extracting(WritePinning.Slot::kind).containsExactly(SlotKind.DRAWN_NUMBER, SlotKind.DRAWN_UUID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT 1", "INSERT INTO a VALUES (1); INSERT INTO b VALUES (2)",
        "WITH moved AS (DELETE FROM bank.s RETURNING id) INSERT INTO bank.t SELECT id FROM moved", "INSERT INTO"})
    void aStatementThatIsNoSingleWriteCannotBePinned(final String sql) {
        assertThat(PostgresqlWritePinner.pin(sql)).isEmpty();
    }

    @Test
    void theAnalyzerPinsThroughTheWritePinner() {
        assertThat(new PostgresqlStatementAnalyzer().pin("DELETE FROM bank.t")).isPresent();
    }

    private static WritePinning pin(final String sql) {
        final Optional<WritePinning> pinned = PostgresqlWritePinner.pin(sql);
        assertThat(pinned).as(sql).isPresent();
        return pinned.get();
    }
}
