package io.ara.runtime.contract;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.ara.core.agent.processor.OutputProcessor;
import io.ara.core.agent.processor.ProcessingResult;

/**
 * Verifies the ICAO 9303 check digits of the machine readable zone an agent transcribed, and
 * adds the outcome to the answer as {@code mrz_check}. Stateless and thread-safe: one instance
 * can serve every contract.
 *
 * <p>Expected payload: {@code {"mrz": {"present": true, "lines": ["...", "..."]}}}, where
 * {@code lines} are the raw MRZ rows (TD1 3x30, TD2 2x36, TD3 2x44). The raw rows are required
 * because the check digits are not part of the decoded fields.
 *
 * <p>The outcome, added at the top level of the answer:
 * <ul>
 *   <li>{@code {"status": "passed"}}: every check digit matches the transcribed rows;</li>
 *   <li>{@code {"status": "failed", "fields": [...]}}: the check digits of these fields do not
 *       match, so at least one character of them was misread (or the document is not genuine);</li>
 *   <li>{@code {"status": "failed", "reason": "..."}}: the rows are not an ICAO 9303 MRZ at all;</li>
 *   <li>{@code {"status": "absent"}}: the agent saw no MRZ ({@code "present": false}), so nothing
 *       was verified. Whether such a document is acceptable is the caller's decision.</li>
 * </ul>
 *
 * <p>When the check passed, the fields read by position from the MRZ are added as well, under
 * {@code mrz_fields} (see {@link Icao9303MrzDecoder} for the keys and for which of them the check
 * digits actually vouch for). They sit beside the fields the model read from the visual zone and
 * do not replace them: a caller can compare the two, and a mismatch on the document number or a
 * date means the model misread the visual zone, since those MRZ fields are covered by a check
 * digit. A failed MRZ is not decoded: one of its covered fields is wrong, and which character is
 * unknown.
 *
 * <h2>Report or reject</h2>
 * <p>Two behaviours, chosen per instance. Both keep the outcome in the answer under
 * {@code mrz_check}; they differ when the check digits of covered fields do not match.
 *
 * <p><b>Reporting</b> (the default of the no-arg constructor) answers with the outcome in it and
 * nothing more. It exists because rejecting was tried and, when the only repair was reading the
 * <em>same</em> image again, it never helped: a model at temperature 0 gives the same reading every
 * time, so all the repair attempts failed alike and the task ended with no answer at all, correct
 * fields included. The misreading is a fact about the scan, not about the answer's form, so it
 * belongs in the answer, where the caller can accept the document, discard it or send it to a
 * person. Only an answer that is not a JSON object is rejected, since there is nothing to add the
 * outcome to. A markdown fence around the object is tolerated and dropped.
 *
 * <p><b>Rejecting</b> (see {@link #rejecting()}) turns a check-digit failure of covered fields into
 * a rejection, which opens a repair attempt when the contract allows one. It is only usable where a
 * repair can change the input the model reads from — an agent with a zoom tool over the original
 * document ({@code zoom_region}) — because that is the one thing that changes a misreading: the
 * same image read again does not. The rejection reason never tells the model to adopt an MRZ value:
 * it orders a re-read of the printed field at higher resolution, so the value that comes back is
 * still a transcription of the visual zone, read better; and it orders the MRZ rows re-read one at a
 * time and copied as printed, since a model shown a whole zone tends to rebuild rows from the fields
 * it already read instead of copying them.
 *
 * <p>When no repair makes the check pass — the attempts are spent, or one returns the answer already
 * rejected — the answer is not lost: the rejection carries, as its fallback, the answer with the failed
 * outcome in it, the one the reporting behaviour gives, and the contract passes that on. A caller
 * therefore always gets the fields that were read, with {@code mrz_check} saying which of them the check
 * digits could not vouch for. An earlier version ended such a run as a violation with no content: on a
 * document whose printed fields were read correctly and whose MRZ rows the model could not copy, every
 * field was lost.
 *
 * <p>Language models miscount long runs of {@code <}, so a row of the wrong length is repaired
 * by resizing its filler run; like every correction, it reaches the answer only if the check passes.
 * This cannot make a misread document pass: a filler is worth 0 in every check digit, and the
 * run resized is one that no check covers beyond the positions it must keep.
 *
 * <h2>Characters the MRZ cannot hold</h2>
 * <p>Before the check digits, the rows go through {@link Icao9303MrzNormalizer}, which applies
 * the rules of ICAO 9303 alone: an accented or lower-case letter becomes its plain capital, a
 * letter in a digits-only position becomes the digit it looks like (O as 0) and the other way
 * round, and a document number with a known national shape (the Italian identity card) is made
 * to fit it. A correctly read MRZ is never changed, nothing is tried until a check matches, and
 * the check digits then test the result independently. Only when they pass do the corrected
 * rows replace the transcribed ones, with every change listed in the outcome under
 * {@code corrected}; when they fail, the answer keeps the rows as the model read them.
 */
public final class Icao9303MrzValidator implements OutputProcessor {

    /** The name every runtime registers it under, for an agent definition to ask for it. */
    public static final String NAME = "icao9303-mrz";

    /** The key the outcome is written under, at the top level of the answer. */
    public static final String RESULT_KEY = "mrz_check";

    /** The key the decoded MRZ fields are written under, at the top level, when the check passed. */
    public static final String FIELDS_KEY = "mrz_fields";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int[] WEIGHTS = {7, 3, 1};

    /** Whether a check-digit failure of covered fields rejects the answer (see {@link #rejecting()}). */
    private final boolean rejectOnCoveredFieldFailure;

    /** Reports the outcome in the answer; a check-digit failure does not reject it. */
    public Icao9303MrzValidator() {
        this(false);
    }

    private Icao9303MrzValidator(boolean rejectOnCoveredFieldFailure) {
        this.rejectOnCoveredFieldFailure = rejectOnCoveredFieldFailure;
    }

    /**
     * An instance whose check-digit failure on covered fields (document number, dates, composite,
     * personal number) rejects the answer, opening a repair attempt when the contract allows one.
     * The rejection reason orders a re-read of the printed field and of the MRZ rows through the zoom
     * tool the agent must have for this to help; when no repair makes the check pass, the answer is kept
     * with the failed outcome in it, as the reporting behaviour gives it. Use it only for agents whose
     * repair can change what the model reads from: elsewhere it costs repair turns for the same result.
     */
    public static Icao9303MrzValidator rejecting() {
        // The fallback each rejection carries is the reported answer: see the class description.
        return new Icao9303MrzValidator(true);
    }

    @Override
    public ProcessingResult process(String content) {
        JsonNode parsed;
        try {
            parsed = MAPPER.readTree(withoutFence(content));
        } catch (JsonProcessingException e) {
            return ProcessingResult.reject("MRZ check: the answer is not valid JSON");
        }
        if (!(parsed instanceof ObjectNode root)) {
            return ProcessingResult.reject("MRZ check: the answer must be a JSON object");
        }
        JsonNode mrz = root.path("mrz");
        JsonNode present = mrz.path("present");
        if (present.isBoolean() && !present.booleanValue()) {
            root.putObject(RESULT_KEY).put("status", "absent");
            return ProcessingResult.pass(root.toString());
        }

        List<String> read = new ArrayList<>();
        mrz.path("lines").forEach(row -> read.add(row.asText()));
        List<String> corrections = new ArrayList<>();
        List<String> rows = withFillersResized(Icao9303MrzNormalizer.withPlainLetters(read, corrections));
        ObjectNode outcome = root.putObject(RESULT_KEY);
        String problem = shapeProblem(rows, read);
        if (problem != null) {
            outcome.put("status", "failed").put("reason", problem);
            if (rejectOnCoveredFieldFailure && mrz.path("present").asBoolean(false)) {
                return ProcessingResult.rejectOrKeep(shapeRejectionReason(), root.toString());
            }
            return ProcessingResult.pass(root.toString());
        }
        rows = Icao9303MrzNormalizer.byPosition(rows, corrections);

        // The rows in the answer change only when the corrected rows pass: then the check digits
        // vouch for every change. When they fail, the corrections were made on a guess about the
        // format that may be wrong (a TD1 card transcribed as two rows is read as a TD2, and its
        // positions are all shifted), so the answer keeps the model's own reading.
        List<String> failed = failedFields(rows);
        if (failed.isEmpty()) {
            outcome.put("status", "passed");
            putCorrections(outcome, corrections);
            if (!rows.equals(read) && mrz instanceof ObjectNode mrzObject) {
                withRows(mrzObject, rows);
            }
            JsonNode decoded = Icao9303MrzDecoder.decode(rows, LocalDate.now());
            root.set(FIELDS_KEY, decoded);
            // The check digits passed, so mrz_fields is what the zone prints; a covered field of the
            // visual zone that disagrees with it is a misreading of the print — the same situation a
            // check-digit failure is, seen from the other side. The zoom decides, never the MRZ value.
            if (rejectOnCoveredFieldFailure) {
                List<String> divergent = divergentCoveredFields(root, decoded);
                boolean surnameCut = surnameMissesWords(root, decoded);
                if (!divergent.isEmpty() || surnameCut) {
                    ArrayNode fields = outcome.put("status", "failed").putArray("fields");
                    divergent.forEach(fields::add);
                    List<String> reasons = new ArrayList<>();
                    if (!divergent.isEmpty()) {
                        reasons.add(divergenceReason(divergent));
                    }
                    if (surnameCut) {
                        fields.add(SURNAME);
                        reasons.add(surnameReason());
                    }
                    return ProcessingResult.rejectOrKeep(String.join(" Also: ", reasons), root.toString());
                }
            }
        } else {
            ArrayNode fields = outcome.put("status", "failed").putArray("fields");
            failed.forEach(fields::add);
            if (rejectOnCoveredFieldFailure) {
                return ProcessingResult.rejectOrKeep(rejectionReason(failed), root.toString());
            }
        }
        return ProcessingResult.pass(root.toString());
    }

    /**
     * Why the answer was rejected: the fields whose check digits do not match, and the one action
     * that can change a misreading — re-reading the printed field at a higher resolution, never
     * adopting the MRZ value. The model cannot see this instance's outcome; this reason is the
     * only instruction it gets, so it names both readings it must reconcile and the tool to call.
     */
    private static String rejectionReason(List<String> failed) {
        return "the MRZ rows you transcribed are not self-consistent: the ICAO 9303 check digits of "
                + failed + " do not match, so at least one character was misread — in the MRZ rows or in the "
                + "printed field, and the check digits cannot say which. Do not copy the MRZ value over the "
                + "printed field. If the zoom_region tool is available to you, whether the document is a PDF or an image, call it "
                + "on the region of each failed printed field (date of birth and expiry date sit in the date row, "
                + "the document number in its own row) and read the crop; then call it on each MRZ row alone — a "
                + "thin band holding one row — and copy that row character by character exactly as printed, "
                + ROW_RULE + " Then answer again, reporting what the zoomed crops print. If zoom_region is not "
                + "available, re-transcribe the failed printed fields and the MRZ rows from the images as "
                + "carefully as you can, keeping the printed reading.";
    }

    /**
     * How a row must be copied, in every rejection: a model shown a whole MRZ zone tends to rebuild rows from the
     * fields it has read (a document number where the name row is), so the count and the source are spelled out.
     */
    private static final String ROW_RULE = "never rebuilding it from the fields you read elsewhere: an ICAO 9303 MRZ "
            + "has 3 rows of 30 characters, 2 of 36 or 2 of 44, and every '<' counts.";

    /** The covered fields whose printed reading and MRZ reading can disagree. */
    private static final List<String> COVERED_FIELDS = List.of("document_number", "date_of_birth", "expiry_date");

    /**
     * The covered fields (check digits vouch for them) whose printed value in the answer differs from
     * the one the MRZ reads. A {@code null} or absent printed field is not a disagreement: nothing was
     * read, and marking it doubtful is the model's business, not a misreading to repair.
     */
    private static List<String> divergentCoveredFields(ObjectNode root, JsonNode decoded) {
        List<String> divergent = new ArrayList<>();
        for (String field : COVERED_FIELDS) {
            JsonNode printed = root.path(field);
            JsonNode mrz = decoded.path(field);
            if (printed.isValueNode() && !printed.isNull() && mrz.isValueNode()
                    && !printed.asText().equals(mrz.asText())) {
                divergent.add(field);
            }
        }
        return divergent;
    }

    private static final String SURNAME = "surname";

    /**
     * Whether the printed surname in the answer is only the beginning of the one in the MRZ: a
     * person with two surnames, of which the model read the first. Names carry no check digit and
     * the MRZ writes them transliterated and sometimes truncated, so comparing them for equality
     * would reject good answers over an accent or a cut-off name. This is the one difference that
     * none of those produce: the printed words are all there, in order, and the MRZ has more.
     *
     * <p>Where the surname of the MRZ ends is told by the {@code <<} before the given names, and a
     * model copying the row often writes a single {@code <} there. The decoder then reads the whole
     * row as surname, so the end is found from the other side: the given names printed on the
     * document, when the row ends with them. A row that shows neither is not judged, since its
     * given names would look like surnames the answer missed.
     */
    private static boolean surnameMissesWords(ObjectNode root, JsonNode decoded) {
        JsonNode printed = root.path(SURNAME);
        if (!printed.isTextual()) {
            return false;
        }
        List<String> printedWords = nameWords(printed.asText());
        List<String> mrzWords = mrzSurnameWords(root, decoded);
        return !printedWords.isEmpty() && printedWords.size() < mrzWords.size()
                && mrzWords.subList(0, printedWords.size()).equals(printedWords);
    }

    /** The words of the MRZ's surname, empty when the name row does not show where the surname ends. */
    private static List<String> mrzSurnameWords(ObjectNode root, JsonNode decoded) {
        List<String> words = nameWords(decoded.path(SURNAME).asText(""));
        if (!decoded.path("given_names").asText("").isEmpty()) {
            return words;
        }
        List<String> givenNames = nameWords(root.path("name").asText(""));
        int end = words.size() - givenNames.size();
        boolean endsWithThem = !givenNames.isEmpty() && end > 0 && words.subList(end, words.size()).equals(givenNames);
        return endsWithThem ? words.subList(0, end) : List.of();
    }

    /** The words of a name as an MRZ would hold them: no accents, no apostrophes, a hyphen between words. */
    private static List<String> nameWords(String name) {
        String plain = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "")
                .replaceAll("['\u2019`]", "")
                .toUpperCase(java.util.Locale.ROOT);
        return java.util.Arrays.stream(plain.split("[^A-Z]+")).filter(word -> !word.isEmpty()).toList();
    }

    /**
     * Why a surname shorter than the MRZ's rejects the answer. Unlike a covered field there is no
     * check digit to say who is right, so the reason asks for a look and allows the same answer.
     */
    private static String surnameReason() {
        return "the surname you reported is only the first part of the one in the MRZ, so you may have missed "
                + "a second surname, printed after the first or on the line below. Do not copy it from the MRZ. "
                + "If the zoom_region tool is available to you, whether the document is a PDF or an image, call "
                + "it on the printed surname, with a region tall enough for two lines, and report the whole "
                + "surname as printed. If the print really holds only what you reported, keep it.";
    }

    /**
     * Why a divergence between the printed field and the MRZ rejects the answer: the check digits say
     * the MRZ reading is right, so the print was misread — but the value to answer with is still the
     * print's, read better, never the MRZ's.
     */
    private static String divergenceReason(List<String> divergent) {
        return "the MRZ check digits pass, so the MRZ reads its fields correctly, and on " + divergent
                + " the printed field you reported disagrees with it: the print was misread. Do not copy the "
                + "MRZ value over the printed field. If the zoom_region tool is available to you, whether the "
                + "document is a PDF or an image, call it on the region of each divergent printed field (date of birth and "
                + "expiry date sit in the date row, the document number in its own row) and read the crop; then "
                + "answer again, reporting what the zoomed crop prints. If zoom_region is not available, "
                + "re-transcribe the divergent printed fields from the images as carefully as you can, keeping "
                + "the printed reading.";
    }

    /**
     * The rejection when the rows are not even MRZ-shaped: one zoom on the MRZ zone replaces the
     * whole transcription, and the check digits that the shape would carry do the rest. Also here
     * the reason orders a re-read of the print, never a value taken from anywhere else.
     */
    private static String shapeRejectionReason() {
        return "the MRZ rows you transcribed have the wrong shape (an ICAO 9303 MRZ is 3 rows of 30, "
                + "2 of 36 or 2 of 44 characters), so the zone was misread — possibly because the rows were too "
                + "small to read. If the zoom_region tool is available to you, whether the document is a PDF or an image, "
                + "call it on each MRZ row alone (the strip of monospaced characters, usually the lower part of the "
                + "document: a thin band holding one row) and copy that row character by character exactly as "
                + "printed, " + ROW_RULE + " Then answer again. If zoom_region is not available, re-transcribe the "
                + "MRZ rows from the images as carefully as you can, counting their characters.";
    }

    /**
     * The answer without the markdown fence models often wrap JSON in. The check reads the answer
     * itself, so it does not rely on a {@link MarkdownFenceStripper} placed before it: the answer it
     * passes on is the bare JSON object, fence or not.
     */
    private static String withoutFence(String content) {
        return ((ProcessingResult.Pass) MarkdownFenceStripper.instance().process(content)).value();
    }

    private static void putCorrections(ObjectNode outcome, List<String> corrections) {
        if (!corrections.isEmpty()) {
            ArrayNode corrected = outcome.putArray("corrected");
            corrections.forEach(corrected::add);
        }
    }

    /**
     * Why {@code rows} are not an ICAO 9303 MRZ, or {@code null} when they are one. A character an
     * MRZ never holds is named before the lengths, since it is the more useful thing to know: the
     * lengths of rows that hold one are rarely the problem.
     */
    private static String shapeProblem(List<String> rows, List<String> read) {
        if (rows.isEmpty()) {
            return "'mrz.lines' holds no rows";
        }
        for (int r = 0; r < rows.size(); r++) {
            String foreign = rows.get(r).replaceAll("[A-Z0-9<]", "");
            if (!foreign.isEmpty()) {
                return "row " + (r + 1) + " holds characters an MRZ never has (only A-Z, 0-9 and '<'): '"
                        + foreign + "'";
            }
        }
        if (hasIcaoShape(rows)) {
            return null;
        }
        return "the rows are not an ICAO 9303 MRZ (3 rows of 30, 2 of 36 or 2 of 44 characters): received rows of "
                + read.stream().map(String::length).toList() + " characters";
    }

    private static void withRows(ObjectNode mrz, List<String> rows) {
        ArrayNode lines = mrz.putArray("lines");
        rows.forEach(lines::add);
    }

    /** Brings each row to the length of its format; rows that cannot be are returned as they are. */
    private static List<String> withFillersResized(List<String> rows) {
        if (rows.size() == 3) {
            return List.of(resized(rows.get(0), 30, 0), resized(rows.get(1), 30, 1), resized(rows.get(2), 30, 0));
        }
        if (rows.size() != 2) {
            return rows;
        }
        // Passports are the 44-character format; their data row ends with two check digits.
        boolean passport = rows.get(0).startsWith("P");
        int length = passport ? 44 : 36;
        return List.of(resized(rows.get(0), length, 0), resized(rows.get(1), length, passport ? 2 : 1));
    }

    /**
     * Lengthens or shortens the run of {@code <} that precedes the last {@code tail} characters.
     * Without such a run there is nothing safe to change, and the row is returned untouched.
     */
    private static String resized(String row, int length, int tail) {
        int end = row.length() - tail;
        if (row.length() == length || end < 1 || row.charAt(end - 1) != '<') {
            return row;
        }
        int start = end;
        while (start > 0 && row.charAt(start - 1) == '<') {
            start--;
        }
        int fillers = length - tail - start;
        return fillers < 0 ? row : row.substring(0, start) + "<".repeat(fillers) + row.substring(end);
    }

    private static boolean hasIcaoShape(List<String> rows) {
        if (rows.isEmpty() || !rows.stream().allMatch(row -> row.matches("[A-Z0-9<]+"))) {
            return false;
        }
        int length = rows.get(0).length();
        boolean sameLength = rows.stream().allMatch(row -> row.length() == length);
        return sameLength && (rows.size() == 3 && length == 30
                || rows.size() == 2 && (length == 36 || length == 44));
    }

    private static List<String> failedFields(List<String> rows) {
        List<String> failed = new ArrayList<>();
        if (rows.size() == 3) {
            checkTd1(rows.get(0), rows.get(1), failed);
        } else {
            checkTd2OrTd3(rows.get(1), failed);
        }
        return failed;
    }

    private static void checkTd1(String upper, String middle, List<String> failed) {
        checkDocumentNumber(upper.substring(5, 14), upper.charAt(14), upper.substring(15), failed);
        check("date of birth", middle.substring(0, 6), middle.charAt(6), failed);
        check("expiry date", middle.substring(8, 14), middle.charAt(14), failed);
        check("composite", upper.substring(5) + middle.substring(0, 7) + middle.substring(8, 15)
                + middle.substring(18, 29), middle.charAt(29), failed);
    }

    /** TD2 and TD3 share the layout of the second row up to position 28. */
    private static void checkTd2OrTd3(String row, List<String> failed) {
        boolean passport = row.length() == 44;
        // Only TD2 can overflow a long document number into the optional data.
        checkDocumentNumber(row.substring(0, 9), row.charAt(9), passport ? "" : row.substring(28, 35), failed);
        check("date of birth", row.substring(13, 19), row.charAt(19), failed);
        check("expiry date", row.substring(21, 27), row.charAt(27), failed);
        if (passport) {
            String personalNumber = row.substring(28, 42);
            // An unused personal number may carry '<' instead of the digit 0.
            boolean unused = row.charAt(42) == '<' && personalNumber.chars().allMatch(c -> c == '<');
            if (!unused) {
                check("personal number", personalNumber, row.charAt(42), failed);
            }
        }
        int last = row.length() - 1;
        check("composite", row.substring(0, 10) + row.substring(13, 20) + row.substring(21, last),
                row.charAt(last), failed);
    }

    /**
     * A document number longer than nine characters puts {@code <} where the check digit goes,
     * and continues in the optional data, followed by its check digit and a filler. If you change
     * this rule, change the same one in {@code Icao9303MrzDecoder.documentNumber}.
     */
    private static void checkDocumentNumber(String number, char digit, String optional, List<String> failed) {
        int end = optional.indexOf('<');
        String overflow = end < 0 ? optional : optional.substring(0, end);
        if (digit == '<' && overflow.length() > 1) {
            int last = overflow.length() - 1;
            check("document number", number + overflow.substring(0, last), overflow.charAt(last), failed);
        } else {
            check("document number", number, digit, failed);
        }
    }

    private static void check(String field, String value, char digit, List<String> failed) {
        if (digit != checkDigit(value)) {
            failed.add(field);
        }
    }

    /** ICAO 9303 part 3: weights 7-3-1, '&lt;' = 0, A = 10 ... Z = 35, modulo 10. */
    static char checkDigit(String value) {
        int sum = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            int v = c == '<' ? 0 : Character.digit(c, 36);
            sum += v * WEIGHTS[i % WEIGHTS.length];
        }
        return (char) ('0' + sum % 10);
    }
}
