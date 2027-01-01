package com.example.siteops.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PersonDirectory {

    private final JdbcClient jdbc;
    private final Clock clock;

    public PersonDirectory(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Person add(UUID orgId, String fullName, String phone, UUID managerId) {
        String digits = normalizePhone(phone);
        if (managerId != null && find(orgId, managerId).isEmpty()) {
            // Also enforced by the schema; checked here for a clear refusal.
            throw new IllegalArgumentException("superior is not in this organisation's directory");
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO person (id, org_id, full_name, phone, manager_id, active, created_at)
                VALUES (:id, :orgId, :fullName, :phone, :managerId, TRUE, :now)
                """)
                .param("id", id)
                .param("orgId", orgId)
                .param("fullName", fullName)
                .param("phone", digits)
                .param("managerId", managerId)
                .param("now", OffsetDateTime.now(clock))
                .update();
        return new Person(id, orgId, fullName, digits, managerId, true);
    }

    public Optional<Person> find(UUID orgId, UUID personId) {
        return jdbc.sql("""
                SELECT id, org_id, full_name, phone, manager_id, active
                  FROM person WHERE org_id = :orgId AND id = :id
                """)
                .param("orgId", orgId)
                .param("id", personId)
                .query(PersonDirectory::map)
                .optional();
    }

    /** Whether this person may add people to the organisation's directory. */
    public boolean isAdmin(UUID orgId, UUID personId) {
        return jdbc.sql("SELECT admin FROM person WHERE org_id = :orgId AND id = :id AND active = TRUE")
                .param("orgId", orgId)
                .param("id", personId)
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    /** Gives or takes away the right to add people. */
    public void setAdmin(UUID orgId, UUID personId, boolean admin) {
        int rows = jdbc.sql("UPDATE person SET admin = :admin WHERE org_id = :orgId AND id = :id")
                .param("admin", admin)
                .param("orgId", orgId)
                .param("id", personId)
                .update();
        if (rows != 1) {
            throw new IllegalArgumentException("person is not in this organisation's directory");
        }
    }

    /** The people who decide on requests and add to the directory, by name. */
    public List<Person> listAdmins(UUID orgId) {
        return jdbc.sql("""
                SELECT id, org_id, full_name, phone, manager_id, active
                  FROM person WHERE org_id = :orgId AND active = TRUE AND admin = TRUE
                 ORDER BY full_name, id
                """)
                .param("orgId", orgId)
                .query(PersonDirectory::map)
                .list();
    }

    /** Everybody in the organisation who has not left, by name. */
    public List<Person> listActive(UUID orgId) {
        return jdbc.sql("""
                SELECT id, org_id, full_name, phone, manager_id, active
                  FROM person WHERE org_id = :orgId AND active = TRUE
                 ORDER BY full_name, id
                """)
                .param("orgId", orgId)
                .query(PersonDirectory::map)
                .list();
    }

    /** Marks a person as having left or returned. Their history stays. */
    public void setActive(UUID orgId, UUID personId, boolean active) {
        int rows = jdbc.sql("UPDATE person SET active = :active WHERE org_id = :orgId AND id = :id")
                .param("active", active)
                .param("orgId", orgId)
                .param("id", personId)
                .update();
        if (rows != 1) {
            throw new IllegalArgumentException("person is not in this organisation's directory");
        }
    }

    /**
     * The nearest superior who is still active, looking up the chain past
     * people who have left. Empty when there is nobody above.
     *
     * <p>The chain is data and can be edited into a loop (A reports to B,
     * B to A). Nobody inside a loop is above anybody, so the walk stops the
     * moment it meets a person it has already seen, the starting person
     * included, and reports nobody rather than handing back one of them.
     */
    public Optional<Person> findActiveSuperior(UUID orgId, UUID personId) {
        Set<UUID> seen = new HashSet<>();
        seen.add(personId);
        Optional<Person> current = find(orgId, personId);
        while (current.isPresent()) {
            UUID managerId = current.get().managerId();
            if (managerId == null || !seen.add(managerId)) {
                return Optional.empty();
            }
            current = find(orgId, managerId);
            if (current.isPresent() && current.get().active()) {
                return current;
            }
        }
        return Optional.empty();
    }

    /**
     * Looks a person up by a number that is already complete: digits only,
     * country code first, as a messaging provider reports it. Nothing is
     * guessed or completed here — "5016223344" is a number in country 50, not
     * a Turkish mobile missing its prefix, and must not match "905016223344".
     */
    public Optional<Person> findByInternationalPhone(UUID orgId, String digits) {
        if (digits == null || !digits.matches("[0-9]{10,15}")) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT id, org_id, full_name, phone, manager_id, active
                  FROM person WHERE org_id = :orgId AND phone = :phone
                """)
                .param("orgId", orgId)
                .param("phone", digits)
                .query(PersonDirectory::map)
                .optional();
    }

    /**
     * Looks a person up by a number as a human wrote it; see
     * {@link #normalizePhone}. Not for numbers reported by a provider.
     */
    public Optional<Person> findByPhone(UUID orgId, String phone) {
        return jdbc.sql("""
                SELECT id, org_id, full_name, phone, manager_id, active
                  FROM person WHERE org_id = :orgId AND phone = :phone
                """)
                .param("orgId", orgId)
                .param("phone", normalizePhone(phone))
                .query(PersonDirectory::map)
                .optional();
    }

    private static Person map(ResultSet rs, int row) throws SQLException {
        return new Person(
                rs.getObject("id", UUID.class),
                rs.getObject("org_id", UUID.class),
                rs.getString("full_name"),
                rs.getString("phone"),
                rs.getObject("manager_id", UUID.class),
                rs.getBoolean("active"));
    }

    /**
     * Digits only, country code first, from what a person typed.
     *
     * <p>A number written as international — starting with "+" or "00" — is
     * complete as it stands and is only stripped of punctuation: "+501 6223344"
     * is a number in country 501 and stays "5016223344". Only a number written
     * the national way ("0532 123 45 67", "532 123 45 67") is completed with
     * Turkey's country code. Mixing the two would turn one person's number
     * into somebody else's.
     *
     * <p>For the same reason nothing unexpected is quietly dropped. Only
     * digits, plain spaces and {@code + ( ) - . /} are accepted, and "+" only
     * in front. A no-break space or a full-width plus pasted from a document
     * is refused rather than ignored: ignoring it would hide the "+" and the
     * number would be completed as a local one.
     */
    public static String normalizePhone(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("phone is required");
        }
        if (!raw.matches("[0-9 +()./-]*")) {
            throw new IllegalArgumentException("phone contains characters that are not accepted");
        }
        // "+44 (0) 20 …" means "drop this zero when dialling from abroad".
        // Which digits to drop depends on the country, so it is not guessed:
        // a bracket that opens with zero after the number has started is
        // refused, and the number has to be written without it.
        // Every bracket is looked at, not only the first: any digit anywhere
        // before a "(0" makes it one of these.
        if (raw.replace(" ", "").matches(".*[0-9].*\\(0.*")) {
            throw new IllegalArgumentException("phone has a bracketed zero; write it without");
        }
        String compact = raw.replaceAll("[ ()./-]", "");
        boolean international = compact.startsWith("+");
        String digits = international ? compact.substring(1) : compact;
        if (digits.indexOf('+') >= 0) {
            throw new IllegalArgumentException("phone has a plus sign in the wrong place");
        }
        if (!international && digits.startsWith("00")) {
            digits = digits.substring(2);
            international = true;
        }
        if (!international) {
            if (digits.length() == 11 && digits.startsWith("0")) {
                // Turkish national format: 0 + 10 digits.
                digits = "90" + digits.substring(1);
            } else if (digits.length() == 10 && digits.startsWith("5")) {
                // Turkish mobile typed without the leading zero.
                digits = "90" + digits;
            }
        }
        // A country code never starts with zero, so neither does the result.
        if (!digits.matches("[1-9][0-9]{9,14}")) {
            throw new IllegalArgumentException("phone does not look like a full number");
        }
        return digits;
    }
}
