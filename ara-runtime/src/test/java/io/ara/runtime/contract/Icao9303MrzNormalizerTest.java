package io.ara.runtime.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * The ICAO 9303 rules the normalizer applies, on the specimen documents of the standard (state
 * UTO): a correct MRZ is never changed, and a look-alike in a position of the other kind is.
 */
class Icao9303MrzNormalizerTest {

    private static final List<String> TD1 = List.of("I<UTOD231458907<<<<<<<<<<<<<<<", "7408122F1204159UTO<<<<<<<<<<<6",
            "ERIKSSON<<ANNA<MARIA<<<<<<<<<<");
    private static final List<String> TD2 = List.of("I<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<",
            "D231458907UTO7408122F1204159<<<<<<<6");
    private static final List<String> TD3 = List.of("P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<",
            "L898902C36UTO7408122F1204159ZE184226B<<<<<10");

    @Test
    void aCorrectMrz_isNeverChanged() {
        for (List<String> rows : List.of(TD1, TD2, TD3)) {
            List<String> corrections = new ArrayList<>();
            assertEquals(rows, Icao9303MrzNormalizer.byPosition(rows, corrections));
            assertTrue(corrections.isEmpty(), corrections.toString());
        }
    }

    @Test
    void aLetterInADigitsOnlyPosition_becomesTheDigitItLooksLike() {
        List<String> corrections = new ArrayList<>();
        // date of birth 740812 read as 74O8I2, expiry check digit 9 left alone
        List<String> read = List.of(TD3.get(0), TD3.get(1).replace("7408122", "74O8I22"));

        assertEquals(TD3, Icao9303MrzNormalizer.byPosition(read, corrections));
        assertEquals(List.of("row 2, position 16: O -> 0", "row 2, position 18: I -> 1"), corrections);
    }

    @Test
    void aDigitInALettersOnlyPosition_becomesTheLetterItLooksLike() {
        List<String> corrections = new ArrayList<>();
        // nationality UTO read as UT0, surname ERIKSSON read as ERIKSS0N
        List<String> read = List.of(TD3.get(0).replace("ERIKSSON", "ERIKSS0N"), TD3.get(1).replace("UTO7", "UT07"));

        assertEquals(TD3, Icao9303MrzNormalizer.byPosition(read, corrections));
        assertEquals(2, corrections.size());
    }

    @Test
    void positionsThatTakeBoth_areLeftAlone_withoutANationalShape() {
        List<String> corrections = new ArrayList<>();
        // the document number may hold letters and digits alike: an O there is not a misreading by rule
        List<String> read = List.of(TD1.get(0).replace("D23145890", "D2314589O"), TD1.get(1), TD1.get(2));

        assertEquals(read, Icao9303MrzNormalizer.byPosition(read, corrections));
        assertTrue(corrections.isEmpty());
    }

    @Test
    void accentedAndLowerCaseLetters_becomePlainCapitals() {
        List<String> corrections = new ArrayList<>();

        assertEquals(List.of("ERIKSSON<<ANNA"), Icao9303MrzNormalizer.withPlainLetters(List.of("ERIKSSÒN<<anna"), corrections));
        assertEquals(5, corrections.size());
    }

    @Test
    void rowsOfAnUnknownLength_areLeftAlone() {
        List<String> rows = List.of("ABC", "DEF");

        assertEquals(rows, Icao9303MrzNormalizer.byPosition(rows, new ArrayList<>()));
    }
}
