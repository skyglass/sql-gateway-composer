package net.skycomposer.sgc.database.spi;

import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The settings of a client's session that change how a database turns values into text, such as PostgreSQL's
 * {@code TimeZone}, {@code DateStyle}, and {@code IntervalStyle}; a pinned write keeps them, so that every database
 * applies it with the same (ADR-214).
 *
 * @param values each setting's value by its name
 */
public record SessionSettings(SortedMap<String, String> values) {

    /** Copies the values, sorted by name. */
    public SessionSettings {
        values = new TreeMap<>(values);
    }

    /**
     * @param values each setting's value by its name
     * @return the settings
     */
    public static SessionSettings of(final Map<String, String> values) {
        return new SessionSettings(new TreeMap<>(values));
    }

    /** @return no settings, for a session whose settings are not known */
    public static SessionSettings none() {
        return new SessionSettings(new TreeMap<>());
    }

    /** @return the settings as {@code name=value}, separated by semicolons, in the order of their names */
    public String text() {
        return this.values.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining("; "));
    }

    @Override
    public SortedMap<String, String> values() {
        return new TreeMap<>(this.values);
    }
}
