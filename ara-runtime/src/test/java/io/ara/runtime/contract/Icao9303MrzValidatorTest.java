package io.ara.runtime.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.ara.core.agent.processor.ProcessingResult;

/**
 * The rows are the specimen documents of ICAO 9303 (state UTO), and made-up Italian identity
 * cards built by {@link #cie}. Every reading is passed on, with the outcome of the check added as
 * {@code mrz_check}.
 */
class Icao9303MrzValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String TD3_NAME = "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<";
    private static final String TD3_DATA = "L898902C36UTO7408122F1204159ZE184226B<<<<<10";

    private static final String TD1_UPPER = "I<UTOD231458907<<<<<<<<<<<<<<<";
    private static final String TD1_MIDDLE = "7408122F1204159UTO<<<<<<<<<<<6";
    private static final String TD1_LOWER = "ERIKSSON<<ANNA<MARIA<<<<<<<<<<";

    /** The answer the validator passes on, for a present MRZ with these rows. */
    private static JsonNode check(String... rows) throws Exception {
        return passed(new Icao9303MrzValidator().process(
                "{\"surname\": \"ERIKSSON\", \"mrz\": {\"present\": true, \"lines\": [\""
                        + String.join("\", \"", rows) + "\"]}}"));
    }

    private static JsonNode passed(ProcessingResult result) throws Exception {
        assertTrue(result instanceof ProcessingResult.Pass, "a reading is never rejected: " + result);
        return MAPPER.readTree(((ProcessingResult.Pass) result).value());
    }

    private static String status(JsonNode answer) {
        return answer.path("mrz_check").path("status").asText();
    }

    private static List<String> failedFields(JsonNode answer) {
        List<String> fields = new ArrayList<>();
        answer.path("mrz_check").path("fields").forEach(field -> fields.add(field.asText()));
        return fields;
    }

    @Test
    void thePassportSpecimen_passes() throws Exception {
        assertEquals("passed", status(check(TD3_NAME, TD3_DATA)));
    }

    @Test
    void theTd1Specimen_passes() throws Exception {
        assertEquals("passed", status(check(TD1_UPPER, TD1_MIDDLE, TD1_LOWER)));
    }

    @Test
    void theTd2Specimen_passes() throws Exception {
        assertEquals("passed",
                status(check("I<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<", "D231458907UTO7408122F1204159<<<<<<<6")));
    }

    @Test
    void aDocumentNumberLongerThanNineCharacters_passes() throws Exception {
        assertEquals("passed", status(check("I<UTOD23145890<7349<<<<<<<<<<<", "3407127M9507122UTO<<<<<<<<<<<2",
                "STEVENSON<<PETER<JOHN<<<<<<<<<")));
    }

    @Test
    void aMisreadCharacter_failsNamingTheFields_andKeepsTheRestOfTheAnswer() throws Exception {
        // One misread character of the date of birth.
        JsonNode answer = check(TD3_NAME, TD3_DATA.replace("740812", "740872"));

        assertEquals("failed", status(answer));
        assertEquals(List.of("date of birth", "composite"), failedFields(answer));
        assertEquals("ERIKSSON", answer.path("surname").asText(), "the extracted fields are not lost");
    }

    @Test
    void aPassedMrz_addsItsDecodedFields_besideTheModelsOwn() throws Exception {
        JsonNode answer = check(TD1_UPPER, TD1_MIDDLE, TD1_LOWER);

        assertEquals("D23145890", answer.path("mrz_fields").path("document_number").asText());
        assertEquals("1974-08-12", answer.path("mrz_fields").path("date_of_birth").asText());
        assertEquals("ERIKSSON", answer.path("surname").asText(), "the model's fields are left as they are");
    }

    @Test
    void aFailedMrz_isNotDecoded() throws Exception {
        assertFalse(check(TD3_NAME, TD3_DATA.replace("740812", "740872")).has("mrz_fields"));
        assertFalse(passed(new Icao9303MrzValidator().process("{\"mrz\": {\"present\": false}}")).has("mrz_fields"));
    }

    /**
     * The strict behaviour: on a check-digit failure of covered fields the answer is rejected, with a
     * reason that orders a re-read of the printed field — never the adoption of the MRZ value.
     */
    @Test
    void rejectingInstance_rejectsOnCoveredFieldFailure_withAReasonThatOrdersAReRead() {
        ProcessingResult result = Icao9303MrzValidator.rejecting().process(
                "{\"mrz\": {\"present\": true, \"lines\": [\"" + TD3_NAME + "\", \""
                        + TD3_DATA.replace("740812", "740872") + "\"]}}");

        assertTrue(result instanceof ProcessingResult.Reject, "a covered-field failure rejects: " + result);
        String reason = ((ProcessingResult.Reject) result).reason();
        assertTrue(reason.contains("check digits"), reason);
        assertTrue(reason.contains("zoom_region"), "the reason names the tool that changes a misreading: " + reason);
        assertTrue(reason.toLowerCase().contains("printed"), "the reason orders re-reading the print: " + reason);
        assertFalse(reason.contains("use the MRZ value"), reason);
        assertTrue(reason.contains("each MRZ row alone") && reason.contains("never rebuilding it"),
                "the rows are re-read one at a time and copied, not rebuilt: " + reason);
    }

    @Test
    void rejectingInstance_keepsTheReportedAnswerAsItsFallback_soNoFieldIsLostWhenNoRepairHelps() throws Exception {
        String payload = "{\"surname\": \"ERIKSSON\", \"mrz\": {\"present\": true, \"lines\": [\"" + TD3_NAME + "\", \""
                + TD3_DATA.replace("740812", "740872") + "\"]}}";

        ProcessingResult.Reject reject = (ProcessingResult.Reject) Icao9303MrzValidator.rejecting().process(payload);
        JsonNode fallback = MAPPER.readTree(reject.fallback());
        String reported = ((ProcessingResult.Pass) new Icao9303MrzValidator().process(payload)).value();

        assertEquals("ERIKSSON", fallback.path("surname").asText(), "the fields read stay");
        assertEquals("failed", fallback.path("mrz_check").path("status").asText());
        assertEquals(MAPPER.readTree(reported), fallback, "the fallback is what the reporting behaviour answers");

        ProcessingResult.Reject shape = (ProcessingResult.Reject) Icao9303MrzValidator.rejecting().process(
                "{\"mrz\": {\"present\": true, \"lines\": [\"not an mrz at all!\"]}}");
        assertEquals("failed", MAPPER.readTree(shape.fallback()).path("mrz_check").path("status").asText());
    }

    @Test
    void rejectingInstance_stillPassesWhenTheCheckPasses_andRejectsGarbageRowsOfAPresentMrz() throws Exception {
        String strictPayload = "{\"mrz\": {\"present\": true, \"lines\": [\"" + TD3_NAME + "\", \"" + TD3_DATA + "\"]}}";
        assertTrue(Icao9303MrzValidator.rejecting().process(strictPayload) instanceof ProcessingResult.Pass,
                "a passing check is answered with mrz_check: passed, strict or not");

        ProcessingResult garbage = Icao9303MrzValidator.rejecting().process(
                "{\"mrz\": {\"present\": true, \"lines\": [\"not an mrz at all!\"]}}");
        assertTrue(garbage instanceof ProcessingResult.Reject,
                "mis-shaped rows of an MRZ the model says is present are a misreading zoom can fix");
        String reason = ((ProcessingResult.Reject) garbage).reason();
        assertTrue(reason.contains("zoom_region"), reason);
    }

    /**
     * The check digits pass, so the MRZ fields are right; a covered printed field disagreeing with them
     * is a misreading of the print — the Brunacci case: the printed expiry read 2023 where the zone,
     * check-digit verified, prints 2029. The rejection orders a zoom re-read of the print, never the
     * adoption of the MRZ value.
     */
    @Test
    void rejectingInstance_rejectsADivergentCoveredField_withAReasonThatOrdersAReRead() {
        String diverging = "{\"document_type\":\"idcard\",\"mrz\":{\"present\":true,\"lines\":[\""
                + TD3_NAME + "\",\"" + TD3_DATA + "\"]},\"surname\":\"ERIKSSON\",\"expiry_date\":\"2029-05-25\"}";
        ProcessingResult result = Icao9303MrzValidator.rejecting().process(diverging);

        assertTrue(result instanceof ProcessingResult.Reject, "a divergent covered field rejects: " + result);
        String reason = ((ProcessingResult.Reject) result).reason();
        assertTrue(reason.contains("zoom_region"), reason);
        assertTrue(reason.toLowerCase().contains("printed"), reason);
        // the reported outcome now names the divergence
        String kept = ((ProcessingResult.Reject) result).fallback();
        assertTrue(kept.contains("expiry_date"), kept);
    }

    @Test
    void rejectingInstance_passesWhenTheCoveredFieldsAgree_andWhenThePrintedOneIsNull() {
        String agreeing = "{\"document_type\":\"idcard\",\"mrz\":{\"present\":true,\"lines\":[\""
                + TD3_NAME + "\",\"" + TD3_DATA + "\"]},\"surname\":\"ERIKSSON\",\"expiry_date\":\"2012-04-15\""
                .replace("\"2012-04-15\"", "\"" + mrzExpiry() + "\"") + "}";
        assertTrue(Icao9303MrzValidator.rejecting().process(agreeing) instanceof ProcessingResult.Pass,
                "printed expiry equal to the MRZ's: nothing to repair");

        String nulled = "{\"document_type\":\"idcard\",\"mrz\":{\"present\":true,\"lines\":[\""
                + TD3_NAME + "\",\"" + TD3_DATA + "\"]},\"expiry_date\":null}";
        assertTrue(Icao9303MrzValidator.rejecting().process(nulled) instanceof ProcessingResult.Pass,
                "a printed field not read at all is not a misreading to repair");
    }

    private static String mrzExpiry() {
        // TD3_DATA expiry: 120415 → 2012-04-15
        return "2012-04-15";
    }

    @Test
    void rejectingInstance_reportsGarbageRowsWhenTheModelSaysThereIsNoMrz() throws Exception {
        // present: false is the old-card / no-MRZ case: there is no zone to re-read, and the rows
        // the model may have jotted down are not checked at all — the outcome stays absent.
        ProcessingResult result = Icao9303MrzValidator.rejecting().process(
                "{\"mrz\": {\"present\": false, \"lines\": [\"not an mrz at all!\"]}}");
        assertTrue(result instanceof ProcessingResult.Pass);
        assertEquals("absent", status(MAPPER.readTree(((ProcessingResult.Pass) result).value())));
    }

    @Test
    void rejectingInstance_stillPassesAnAbsentMrz() throws Exception {
        JsonNode answer = MAPPER.readTree(((ProcessingResult.Pass) Icao9303MrzValidator.rejecting()
                .process("{\"mrz\": {\"present\": false}}")).value());
        assertEquals("absent", status(answer));
    }

    @Test
    void miscountedFillers_areRepaired_andTheRepairedRowsReturned() throws Exception {
        JsonNode answer = check("I<UTOD231458907<<<<<<<<<<<<<", "7408122F1204159UTO<<<<<<<<<<<<<6",
                "ERIKSSON<<ANNA<MARIA<<<<<<<<");

        assertEquals("passed", status(answer));
        assertEquals(TD1_UPPER, answer.path("mrz").path("lines").get(0).asText());
        assertEquals(TD1_MIDDLE, answer.path("mrz").path("lines").get(1).asText());
    }

    @Test
    void thePassportDataRow_isRepairedAroundItsTwoCheckDigits() throws Exception {
        assertEquals("passed", status(check(TD3_NAME.substring(0, 40), TD3_DATA.replace("<<<<<10", "<<<10"))));
    }

    @Test
    void aMisreadCharacter_inARepairedRow_stillFails() throws Exception {
        assertEquals("failed",
                status(check("I<UTOD231458807<<<<<<<<<<<<<", TD1_MIDDLE, TD1_LOWER)));
    }

    @Test
    void rowsThatAreNotAnMrz_failWithTheirLengths() throws Exception {
        // A data character is missing and there is no filler run to resize.
        JsonNode answer = check(TD3_NAME, TD3_DATA.substring(1).replace("<", "A"));

        assertEquals("failed", status(answer));
        assertTrue(answer.path("mrz_check").path("reason").asText().contains("[44, 43]"), answer.toString());
    }

    @Test
    void anAnswerInAMarkdownFence_isChecked_andPassedOnBare() throws Exception {
        String fenced = "```json\n{\"mrz\": {\"present\": true, \"lines\": [\"" + TD3_NAME + "\", \"" + TD3_DATA
                + "\"]}}\n```";

        JsonNode answer = passed(new Icao9303MrzValidator().process(fenced));

        assertEquals("passed", status(answer));
    }

    @Test
    void aPresentMrzWithoutRows_fails() throws Exception {
        assertEquals("failed", status(passed(new Icao9303MrzValidator().process("{\"mrz\": {\"present\": true}}"))));
    }

    @Test
    void aDocumentDeclaredWithoutMrz_isReportedAbsent() throws Exception {
        assertEquals("absent", status(passed(new Icao9303MrzValidator().process("{\"mrz\": {\"present\": false}}"))));
    }

    @Test
    void anAnswerThatIsNotAJsonObject_isRejected_sinceThereIsNothingToReportIn() {
        assertTrue(new Icao9303MrzValidator().process("not json") instanceof ProcessingResult.Reject);
        assertTrue(new Icao9303MrzValidator().process("[1, 2]") instanceof ProcessingResult.Reject);
        assertFalse(new Icao9303MrzValidator().process("{}") instanceof ProcessingResult.Reject);
    }

    // ── O and 0 in the number of an Italian identity card ─────────────────────────────────

    /**
     * A consistent Italian CIE MRZ for {@code number}, every check digit computed on it. Numbers,
     * dates and name are made up (the name is the ICAO specimen's); none belongs to a real card.
     */
    private static String[] cie(String number) {
        String upper = "C<ITA" + number + Icao9303MrzValidator.checkDigit(number) + "<".repeat(15);
        String dob = "850315", expiry = "300315";
        String middleNoComposite = dob + Icao9303MrzValidator.checkDigit(dob) + "F" + expiry
                + Icao9303MrzValidator.checkDigit(expiry) + "ITA" + "<".repeat(11);
        char composite = Icao9303MrzValidator.checkDigit(upper.substring(5) + middleNoComposite.substring(0, 7)
                + middleNoComposite.substring(8, 15) + middleNoComposite.substring(18, 29));
        return new String[] {upper, middleNoComposite + composite, TD1_LOWER};
    }

    /** {@code rows} with the document number in row 1 written as {@code misread}. */
    private static String[] misreading(String[] rows, String misread) {
        return new String[] {rows[0].substring(0, 5) + misread + rows[0].substring(14), rows[1], rows[2]};
    }

    @Test
    void aZeroWhereTheCieNumberWantsALetter_isReadAsO_andTheDocumentPasses() throws Exception {
        JsonNode answer = check(misreading(cie("CA12345XO"), "CA12345X0"));

        assertEquals("passed", status(answer));
        assertEquals("C<ITACA12345XO", answer.path("mrz").path("lines").get(0).asText().substring(0, 14),
                "the corrected row replaces the one read");
        assertEquals("[\"row 1, position 14: 0 -> O\"]", answer.path("mrz_check").path("corrected").toString());
    }

    @Test
    void anOWhereTheCieNumberWantsADigit_isReadAsZero() throws Exception {
        JsonNode answer = check(misreading(cie("CA10234PB"), "CA1O234PB"));

        assertEquals("passed", status(answer));
        assertEquals("[\"row 1, position 9: O -> 0\"]", answer.path("mrz_check").path("corrected").toString());
    }

    @Test
    void aCorrectedNumberThatStillFailsItsCheck_isReportedFailed_andTheReadingIsKept() throws Exception {
        // The correction fixes the O but another character was misread too: 9 for 5.
        String[] read = misreading(cie("CA12345XO"), "CA12349X0");
        JsonNode answer = check(read);

        assertEquals("failed", status(answer));
        assertTrue(failedFields(answer).contains("document number"));
        assertTrue(answer.path("mrz_check").path("corrected").isMissingNode(),
                "a correction the check digits did not confirm is not reported as made");
        assertEquals(read[0], answer.path("mrz").path("lines").get(0).asText(), "the model's reading stays");
    }

    @Test
    void aWellReadCieNumber_isLeftAlone_withNoCorrection() throws Exception {
        JsonNode answer = check(cie("CA67890DE"));

        assertEquals("passed", status(answer));
        assertTrue(answer.path("mrz_check").path("corrected").isMissingNode());
    }

    @Test
    void aNumberThatDoesNotFitTheShape_isLeftAsRead() {
        List<String> corrections = new ArrayList<>();
        List<String> rows = List.of(misreading(cie("CA12345XO"), "CAC12345X"));   // the stutter: shape broken

        assertEquals(rows, Icao9303MrzNormalizer.byPosition(rows, corrections));
        assertTrue(corrections.isEmpty());
    }

    @Test
    void anotherStatesCard_isNeverCorrected() {
        List<String> corrections = new ArrayList<>();
        List<String> rows = List.of(TD1_UPPER.replace("D231458907", "D2314589O7"), TD1_MIDDLE, TD1_LOWER);

        assertEquals(rows, Icao9303MrzNormalizer.byPosition(rows, corrections));
        assertTrue(corrections.isEmpty());
    }

    // ── letters an MRZ never holds ────────────────────────────────────────────────────────

    @Test
    void anAccentedLetterInTheNameRow_isReadPlain_andTheOtherRowsAreChecked() throws Exception {
        // A reading as models give it back: a filler missing in every row, an accent in the name.
        // The card is cie("CA67890DE"), written out so the misreading is visible.
        JsonNode answer = check("C<ITACA67890DE5<<<<<<<<<<<<<<", "8503150F3003150ITA<<<<<<<<<<2",
                "ERIKSSON<<ANNA<MARÌA<<<<<<<<<");

        assertEquals("passed", status(answer));
        assertEquals(TD1_LOWER, answer.path("mrz").path("lines").get(2).asText());
        assertEquals("[\"row 3, position 19: Ì -> I\"]", answer.path("mrz_check").path("corrected").toString());
    }

    @Test
    void aLowerCaseLetter_isReadAsItsCapital() throws Exception {
        assertEquals("passed", status(check(TD1_UPPER, TD1_MIDDLE, "Eriksson<<ANNA<MARIA<<<<<<<<<<")));
    }

    @Test
    void aCharacterThatIsNoLetter_isNamedInTheReason() throws Exception {
        JsonNode answer = check(TD1_UPPER, TD1_MIDDLE.replace("UTO", "U*O"), TD1_LOWER);

        assertEquals("failed", status(answer));
        assertEquals("row 2 holds characters an MRZ never has (only A-Z, 0-9 and '<'): '*'",
                answer.path("mrz_check").path("reason").asText());
    }

    /**
     * Scans and phone photos arrive as jpg or png, and {@code zoom_region} crops those too: a
     * rejection that offered the tool only for a PDF would tell the model not to look closer.
     */
    @Test
    void everyRejectionOffersTheZoomForImagesAsWellAsPdfs() {
        String checkDigits = rejectionOf("""
                {"mrz":{"present":true,"lines":[
                "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<",
                "L898902C36UTO7408122F1204150ZE184226B<<<<<10"]}}""");
        String divergence = rejectionOf("""
                {"expiry_date":"1999-01-01","mrz":{"present":true,"lines":[
                "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<",
                "L898902C36UTO7408122F1204159ZE184226B<<<<<10"]}}""");
        String shape = rejectionOf("""
                {"mrz":{"present":true,"lines":["TOO SHORT"]}}""");

        for (String reason : java.util.List.of(checkDigits, divergence, shape)) {
            org.junit.jupiter.api.Assertions.assertTrue(
                    reason.contains("zoom_region tool is available to you, whether the document is a PDF or an image"),
                    reason);
        }
    }

    private static String rejectionOf(String answer) {
        io.ara.core.agent.processor.ProcessingResult result = Icao9303MrzValidator.rejecting().process(answer);
        return ((io.ara.core.agent.processor.ProcessingResult.Reject) result).reason();
    }

    // ── A surname read only in part ────────────────────────────────────────────────────────────────

    @Test
    void aSecondSurnameMissingFromThePrintedReading_isRejected_namingTheSurname() {
        io.ara.core.agent.processor.ProcessingResult result = withSurname("ERIKSSON", "ERIKSSON<LINDQVIST<<ANNA<MARIA");

        io.ara.core.agent.processor.ProcessingResult.Reject reject =
                (io.ara.core.agent.processor.ProcessingResult.Reject) result;
        org.junit.jupiter.api.Assertions.assertTrue(reject.reason().contains("second surname"), reject.reason());
        org.junit.jupiter.api.Assertions.assertFalse(reject.reason().contains("LINDQVIST"),
                "the MRZ value is never handed to the model");
        org.junit.jupiter.api.Assertions.assertTrue(reject.fallback().contains("\"fields\":[\"surname\"]"), reject.fallback());
    }

    @Test
    void theWholeSurname_passes_howeverItsWordsAreJoined() {
        assertSurnameAccepted("ERIKSSON LINDQVIST", "ERIKSSON<LINDQVIST<<ANNA<MARIA");
        assertSurnameAccepted("Eriksson-Lindqvist", "ERIKSSON<LINDQVIST<<ANNA<MARIA");
        assertSurnameAccepted("D'ERIKSSON", "DERIKSSON<<ANNA<MARIA");
        assertSurnameAccepted("\u00c9RIKSSON", "ERIKSSON<<ANNA<MARIA");
    }

    @Test
    void differencesATransliterationOrATruncationCanCause_areNotRejected() {
        assertSurnameAccepted("M\u00dcLLER", "MUELLER<<ANNA<MARIA");
        assertSurnameAccepted("ERIKSSON LINDQVIST", "ERIKSSON<LINDQ<<ANNA<MARIA");
        assertSurnameAccepted("ERIK", "ERIKSSON<<ANNA<MARIA");
    }

    @Test
    void aNameRowWithoutTheDoubleFiller_isNotReadAsMissingSurnames() {
        assertSurnameAccepted("ERIKSSON", "ERIKSSON<ANNA<MARIA");
    }

    @Test
    void withoutTheDoubleFiller_thePrintedGivenNamesTellWhereTheSurnameEnds() {
        io.ara.core.agent.processor.ProcessingResult result = Icao9303MrzValidator.rejecting().process(
                specimenAnswer("\"surname\":\"ERIKSSON\",\"name\":\"ANNA MARIA\",", "ERIKSSON<LINDQVIST<ANNA<MARIA"));

        io.ara.core.agent.processor.ProcessingResult.Reject reject =
                org.junit.jupiter.api.Assertions.assertInstanceOf(
                        io.ara.core.agent.processor.ProcessingResult.Reject.class, result);
        org.junit.jupiter.api.Assertions.assertTrue(reject.reason().contains("second surname"), reject.reason());
    }

    @Test
    void withoutTheDoubleFiller_aCompleteSurnameOrAnUnknownEnd_isNotRejected() {
        for (String printed : java.util.List.of(
                "\"surname\":\"ERIKSSON LINDQVIST\",\"name\":\"ANNA MARIA\",",
                "\"surname\":\"ERIKSSON\",\"name\":\"SOFIA\",",
                "\"surname\":\"ERIKSSON\",\"name\":null,")) {
            org.junit.jupiter.api.Assertions.assertInstanceOf(io.ara.core.agent.processor.ProcessingResult.Pass.class,
                    Icao9303MrzValidator.rejecting().process(specimenAnswer(printed, "ERIKSSON<LINDQVIST<ANNA<MARIA")),
                    printed);
        }
    }

    @Test
    void aSurnameThatWasNotRead_isNotRejected() {
        assertSurnameAccepted(null, "ERIKSSON<LINDQVIST<<ANNA<MARIA");
    }

    @Test
    void aMissingSecondSurnameAndAWrongDate_areReportedTogether() {
        io.ara.core.agent.processor.ProcessingResult.Reject reject =
                (io.ara.core.agent.processor.ProcessingResult.Reject) Icao9303MrzValidator.rejecting().process(
                        specimenAnswer("\"surname\":\"ERIKSSON\",\"expiry_date\":\"1999-01-01\",",
                                "ERIKSSON<LINDQVIST<<ANNA<MARIA"));
        org.junit.jupiter.api.Assertions.assertTrue(reject.reason().contains("expiry_date"), reject.reason());
        org.junit.jupiter.api.Assertions.assertTrue(reject.reason().contains("second surname"), reject.reason());
        org.junit.jupiter.api.Assertions.assertTrue(
                reject.fallback().contains("\"fields\":[\"expiry_date\",\"surname\"]"), reject.fallback());
    }

    @Test
    void theReportingValidator_doesNotRejectAShortSurname() {
        org.junit.jupiter.api.Assertions.assertInstanceOf(io.ara.core.agent.processor.ProcessingResult.Pass.class,
                new Icao9303MrzValidator().process(
                        specimenAnswer("\"surname\":\"ERIKSSON\",", "ERIKSSON<LINDQVIST<<ANNA<MARIA")));
    }

    private static void assertSurnameAccepted(String printed, String mrzNames) {
        org.junit.jupiter.api.Assertions.assertInstanceOf(io.ara.core.agent.processor.ProcessingResult.Pass.class,
                withSurname(printed, mrzNames), printed + " against " + mrzNames);
    }

    private static io.ara.core.agent.processor.ProcessingResult withSurname(String printed, String mrzNames) {
        String field = printed == null ? "\"surname\":null," : "\"surname\":\"" + printed + "\",";
        return Icao9303MrzValidator.rejecting().process(specimenAnswer(field, mrzNames));
    }

    /** The ICAO specimen passport, with the given printed fields and name row: names have no check digit. */
    private static String specimenAnswer(String printedFields, String mrzNames) {
        String names = "P<UTO" + mrzNames;
        return "{" + printedFields + "\"mrz\":{\"present\":true,\"lines\":[\"" + names + "<".repeat(44 - names.length())
                + "\",\"L898902C36UTO7408122F1204159ZE184226B<<<<<10\"]}}";
    }
}
