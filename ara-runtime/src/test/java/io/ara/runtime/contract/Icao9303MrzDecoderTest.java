package io.ara.runtime.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * The rows are the specimen documents of ICAO 9303 (state UTO), decoded against a fixed date so
 * the two-digit years resolve the same way whenever the test runs.
 */
class Icao9303MrzDecoderTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 11);

    private static JsonNode decode(String... rows) {
        return Icao9303MrzDecoder.decode(List.of(rows), TODAY);
    }

    @Test
    void thePassportSpecimen_isDecoded() {
        JsonNode fields = decode("P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<",
                "L898902C36UTO7408122F1204159ZE184226B<<<<<10");

        assertEquals("P", fields.path("document_type").asText());
        assertEquals("UTO", fields.path("issuing_state").asText());
        assertEquals("L898902C3", fields.path("document_number").asText());
        assertEquals("ERIKSSON", fields.path("surname").asText());
        assertEquals("ANNA MARIA", fields.path("given_names").asText());
        assertEquals("UTO", fields.path("nationality").asText());
        assertEquals("1974-08-12", fields.path("date_of_birth").asText());
        assertEquals("F", fields.path("sex").asText());
        assertEquals("2012-04-15", fields.path("expiry_date").asText());
        assertEquals("ZE184226B", fields.path("personal_number").asText());
        assertFalse(fields.has("optional_data"));
    }

    @Test
    void theTd1Specimen_isDecoded() {
        JsonNode fields = decode("I<UTOD231458907<<<<<<<<<<<<<<<", "7408122F1204159UTO<<<<<<<<<<<6",
                "ERIKSSON<<ANNA<MARIA<<<<<<<<<<");

        assertEquals("I", fields.path("document_type").asText());
        assertEquals("D23145890", fields.path("document_number").asText());
        assertEquals("ERIKSSON", fields.path("surname").asText());
        assertEquals("ANNA MARIA", fields.path("given_names").asText());
        assertEquals("1974-08-12", fields.path("date_of_birth").asText());
        assertEquals("2012-04-15", fields.path("expiry_date").asText());
        assertFalse(fields.has("optional_data"), "an all-filler optional data is left out");
        assertFalse(fields.has("personal_number"));
    }

    @Test
    void theTd2Specimen_isDecoded() {
        JsonNode fields = decode("I<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<", "D231458907UTO7408122F1204159<<<<<<<6");

        assertEquals("D23145890", fields.path("document_number").asText());
        assertEquals("ERIKSSON", fields.path("surname").asText());
        assertEquals("1974-08-12", fields.path("date_of_birth").asText());
        assertEquals("2012-04-15", fields.path("expiry_date").asText());
    }

    @Test
    void aDocumentNumberLongerThanNineCharacters_isJoinedAcrossTheOptionalData() {
        JsonNode fields = decode("I<UTOD23145890<7349<<<<<<<<<<<", "3407127M9507122UTO<<<<<<<<<<<2",
                "STEVENSON<<PETER<JOHN<<<<<<<<<");

        assertEquals("D23145890734", fields.path("document_number").asText());
        assertFalse(fields.has("optional_data"), "the overflow and its check digit are not optional data");
        assertEquals("PETER JOHN", fields.path("given_names").asText());
        assertEquals("M", fields.path("sex").asText());
    }

    @Test
    void theOptionalDataOfBothTd1Rows_isKept() {
        JsonNode fields = decode("I<UTOD231458907ABC<<<<<<<<<<<<", "7408122F1204159UTOXYZ<<<<<<<<6",
                "ERIKSSON<<ANNA<<<<<<<<<<<<<<<<");

        assertEquals("ABC XYZ", fields.path("optional_data").asText());
    }

    @Test
    void aBirthYearInTheFuture_isReadAsLastCentury() {
        assertEquals("2025-01-01", decode(td1WithDates("250101", "300101")).path("date_of_birth").asText());
        assertEquals("1927-01-01", decode(td1WithDates("270101", "300101")).path("date_of_birth").asText());
    }

    @Test
    void anExpiryTooFarAhead_isReadAsLastCentury() {
        assertEquals("2036-01-01", decode(td1WithDates("740812", "360101")).path("expiry_date").asText());
        assertEquals("1995-07-12", decode(td1WithDates("740812", "950712")).path("expiry_date").asText());
    }

    @Test
    void anUnknownOrImpossibleDate_isNull() {
        assertTrue(decode(td1WithDates("74<<<<", "121315")).path("date_of_birth").isNull());
        assertTrue(decode(td1WithDates("740812", "121315")).path("expiry_date").isNull());
    }

    @Test
    void anUnspecifiedSex_isNull() {
        JsonNode fields = decode("I<UTOD231458907<<<<<<<<<<<<<<<", "7408122<1204159UTO<<<<<<<<<<<6",
                "ERIKSSON<<ANNA<MARIA<<<<<<<<<<");

        assertTrue(fields.path("sex").isNull());
    }

    @Test
    void aNameFieldWithoutDoubleFiller_isAllSurname_andCompoundSurnamesKeepTheirWords() {
        assertEquals("DE LA CRUZ", decode("I<UTOD231458907<<<<<<<<<<<<<<<", "7408122F1204159UTO<<<<<<<<<<<6",
                "DE<LA<CRUZ<<<<<<<<<<<<<<<<<<<<").path("surname").asText());
        assertEquals("", decode("I<UTOD231458907<<<<<<<<<<<<<<<", "7408122F1204159UTO<<<<<<<<<<<6",
                "DE<LA<CRUZ<<<<<<<<<<<<<<<<<<<<").path("given_names").asText());
    }

    /** The TD1 specimen with its two dates replaced; check digits are irrelevant to the decoder. */
    private static String[] td1WithDates(String birth, String expiry) {
        return new String[] {"I<UTOD231458907<<<<<<<<<<<<<<<", birth + "2F" + expiry + "9UTO<<<<<<<<<<<6",
                "ERIKSSON<<ANNA<MARIA<<<<<<<<<<"};
    }
}
