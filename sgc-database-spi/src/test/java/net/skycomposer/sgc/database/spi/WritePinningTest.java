package net.skycomposer.sgc.database.spi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

// [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
class WritePinningTest {

    @Test
    void aPinnedWriteNamesItsTableAndARefusedWriteOnlyItsRefusal() {
        final WritePinning pinned = WritePinning.pinned("INSERT INTO bank.t VALUES ($1)",
                List.of(new WritePinning.Slot(1, SlotKind.ACCEPTANCE_TIME, "now()")), RelationName.of("bank", "t"),
                Set.of("INSERT"));
        assertThat(pinned.target()).contains(RelationName.of("bank", "t"));
        assertThat(pinned.refusal()).isEmpty();
        final WritePinning refused = WritePinning.refused(new WritePinning.Refusal("E-PG-19", "0A000", "E-PG-19: no"));
        assertThat(refused.target()).isEmpty();
        assertThat(refused.slots()).isEmpty();
        assertThat(refused.refusal()).hasValueSatisfying(refusal -> assertThat(refusal.rule()).isEqualTo("E-PG-19"));
    }

    @Test
    void theSessionsSettingsAreListedByName() {
        final SessionSettings settings = SessionSettings.of(Map.of("TimeZone", "UTC", "DateStyle", "ISO, MDY"));
        assertThat(settings.text()).isEqualTo("DateStyle=ISO, MDY; TimeZone=UTC");
        assertThat(settings.values()).containsOnlyKeys("DateStyle", "TimeZone");
        assertThat(SessionSettings.none().text()).isEmpty();
    }
}
