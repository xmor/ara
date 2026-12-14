package io.ara.runtime.contract;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.List;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Reads the fields of an ICAO 9303 machine readable zone by position (TD1 3x30, TD2 2x36,
 * TD3 2x44). Stateless and thread-safe.
 *
 * <p>The positions are fixed by the standard, so decoding needs no model: it is plain slicing of
 * rows the validator has already brought to their length and checked. It is meant for rows whose
 * check digits passed, and that guarantee is narrower than it looks. The check digits cover the
 * document number, the dates, the personal number and the optional data, but not the names, the
 * sex, the nationality or the issuing state: in a passed MRZ those are only as reliable as the
 * reading of the model. Names are also transliterated (no accents) and truncated when long.
 *
 * <p>Output keys, snake_case like the rest of an agent's answer: {@code document_type},
 * {@code issuing_state}, {@code document_number}, {@code surname}, {@code given_names},
 * {@code nationality}, {@code date_of_birth}, {@code sex}, {@code expiry_date}, and, when not
 * empty, {@code optional_data} (TD1, TD2) or {@code personal_number} (TD3). Dates are ISO
 * {@code yyyy-MM-dd}; a date the MRZ leaves unknown ({@code <} in place of digits) or that is not
 * a calendar day is {@code null}, and so is a sex given as {@code <} (unspecified). The raw rows
 * stay in the answer, so nothing is lost by a {@code null}.
 */
final class Icao9303MrzDecoder {

    /** An expiry further ahead than this is read as the previous century: no document lasts that long. */
    private static final int MAX_YEARS_TO_EXPIRY = 20;

    private Icao9303MrzDecoder() {
    }

    /**
     * Decodes rows of a valid ICAO 9303 shape.
     *
     * @param rows  2 or 3 rows, already of the exact length of their format
     * @param today the date the two-digit years are resolved against
     */
    static ObjectNode decode(List<String> rows, LocalDate today) {
        return rows.size() == 3 ? decodeTd1(rows, today) : decodeTd2OrTd3(rows, today);
    }

    private static ObjectNode decodeTd1(List<String> rows, LocalDate today) {
        String upper = rows.get(0);
        String middle = rows.get(1);
        ObjectNode fields = header(upper);
        DocumentNumber number = documentNumber(upper.substring(5, 14), upper.charAt(14), upper.substring(15));
        fields.put("document_number", number.value());
        putNames(fields, rows.get(2));
        putPerson(fields, middle.substring(15, 18), middle.substring(0, 6), middle.charAt(7),
                middle.substring(8, 14), today);
        putIfNotEmpty(fields, "optional_data", joined(number.optionalData(), middle.substring(18, 29)));
        return fields;
    }

    /** TD2 and TD3 share the layout of the second row up to position 28. */
    private static ObjectNode decodeTd2OrTd3(List<String> rows, LocalDate today) {
        String upper = rows.get(0);
        String lower = rows.get(1);
        boolean passport = lower.length() == 44;
        ObjectNode fields = header(upper);
        DocumentNumber number = documentNumber(lower.substring(0, 9), lower.charAt(9),
                passport ? "" : lower.substring(28, 35));
        fields.put("document_number", number.value());
        putNames(fields, upper.substring(5));
        putPerson(fields, lower.substring(10, 13), lower.substring(13, 19), lower.charAt(20),
                lower.substring(21, 27), today);
        if (passport) {
            putIfNotEmpty(fields, "personal_number", withoutFillers(lower.substring(28, 42)));
        } else {
            putIfNotEmpty(fields, "optional_data", number.optionalData());
        }
        return fields;
    }

    private static ObjectNode header(String upper) {
        ObjectNode fields = JsonNodeFactory.instance.objectNode();
        fields.put("document_type", withoutFillers(upper.substring(0, 2)));
        fields.put("issuing_state", withoutFillers(upper.substring(2, 5)));
        return fields;
    }

    private static void putPerson(ObjectNode fields, String nationality, String birth, char sex, String expiry,
                                  LocalDate today) {
        fields.put("nationality", withoutFillers(nationality));
        fields.put("date_of_birth", dateOfBirth(birth, today));
        fields.put("sex", sex == '<' ? null : String.valueOf(sex));
        fields.put("expiry_date", expiryDate(expiry, today));
    }

    /**
     * {@code SURNAME<<GIVEN<NAMES}: the double filler separates the two, a single one separates
     * the words within each. A name field with no double filler is all surname.
     */
    private static void putNames(ObjectNode fields, String names) {
        String trimmed = withoutFillers(names);
        int separator = trimmed.indexOf("<<");
        String surname = separator < 0 ? trimmed : trimmed.substring(0, separator);
        String given = separator < 0 ? "" : trimmed.substring(separator + 2);
        fields.put("surname", surname.replace('<', ' ').strip());
        fields.put("given_names", given.replace('<', ' ').strip());
    }

    private record DocumentNumber(String value, String optionalData) {
    }

    /**
     * A document number longer than nine characters puts {@code <} where its check digit goes and
     * continues in the optional data, followed by its check digit and a filler; what comes after is
     * the issuer's optional data. If you change this rule, change the same one in
     * {@code Icao9303MrzValidator.checkDocumentNumber}.
     */
    private static DocumentNumber documentNumber(String number, char digit, String optional) {
        int end = optional.indexOf('<');
        String overflow = end < 0 ? optional : optional.substring(0, end);
        if (digit == '<' && overflow.length() > 1) {
            String rest = optional.substring(Math.min(overflow.length() + 1, optional.length()));
            return new DocumentNumber(withoutFillers(number) + overflow.substring(0, overflow.length() - 1),
                    withoutFillers(rest));
        }
        return new DocumentNumber(withoutFillers(number), withoutFillers(optional));
    }

    /**
     * Born this century unless that would be in the future. It cannot tell a centenarian from a
     * child, which the MRZ itself cannot either: only the visual zone has the four-digit year.
     */
    private static String dateOfBirth(String yymmdd, LocalDate today) {
        LocalDate date = date(yymmdd);
        if (date != null && date.isAfter(today)) {
            date = date.minusYears(100);
        }
        return date == null ? null : date.toString();
    }

    /** This century, unless that is further ahead than any document lasts (an expired old document). */
    private static String expiryDate(String yymmdd, LocalDate today) {
        LocalDate date = date(yymmdd);
        if (date != null && date.isAfter(today.plusYears(MAX_YEARS_TO_EXPIRY))) {
            date = date.minusYears(100);
        }
        return date == null ? null : date.toString();
    }

    /**
     * {@code YYMMDD} read as 20YY, or {@code null} when it is not six digits or not a calendar day.
     * The callers move it back a century when 20YY cannot be right for their field.
     */
    private static LocalDate date(String yymmdd) {
        if (!yymmdd.matches("\\d{6}")) {
            return null;
        }
        try {
            return LocalDate.of(2000 + Integer.parseInt(yymmdd.substring(0, 2)),
                    Integer.parseInt(yymmdd.substring(2, 4)), Integer.parseInt(yymmdd.substring(4, 6)));
        } catch (DateTimeException e) {
            // Six digits that are no calendar day (month 13, 30 February): a misreading the check
            // digit did not catch, or an issuer's placeholder; either way there is no date to give.
            return null;
        }
    }

    /** The two optional-data segments of a TD1, space-separated when both are present. */
    private static String joined(String first, String second) {
        String tail = withoutFillers(second);
        if (first.isEmpty()) {
            return tail;
        }
        if (tail.isEmpty()) {
            return first;
        }
        return first + " " + tail;
    }

    private static void putIfNotEmpty(ObjectNode fields, String key, String value) {
        if (!value.isEmpty()) {
            fields.put(key, value);
        }
    }

    private static String withoutFillers(String value) {
        return value.replaceAll("<+$", "");
    }
}
