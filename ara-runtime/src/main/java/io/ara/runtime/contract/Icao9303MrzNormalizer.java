package io.ara.runtime.contract;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Turns the MRZ rows a model transcribed into the characters the MRZ can actually hold, from the
 * rules of ICAO 9303 alone: no knowledge of any single misreading. Stateless and thread-safe.
 *
 * <h2>The approach</h2>
 * <p>A model reading an MRZ makes the mistakes an OCR engine makes, and for the same reason: the
 * MRZ font draws some letters and digits almost alike (O and 0, I and 1, B and 8...), and the
 * model also writes characters no MRZ holds (an accented letter copied from the printed name, a
 * lower-case letter). Correcting each mistake seen is a list that never ends. The standard,
 * though, fixes what every position may hold, and that is enough to undo most of them at once:
 * <ol>
 *   <li><b>Outside the alphabet.</b> An accented or lower-case letter is written as the plain
 *       capital it stands for ({@link #withPlainLetters}).</li>
 *   <li><b>By position.</b> {@link #LAYOUTS} gives, for each format, the kind of every position:
 *       digits only (dates, check digits), letters only (codes, names, sex), or either (document
 *       number, optional data). In a digits-only position a letter that looks like a digit becomes
 *       that digit, and the other way round in a letters-only position ({@link #byPosition}).</li>
 *   <li><b>National formats.</b> A position of either kind can still be pinned down where a state
 *       fixes the shape of its document number. {@link #NATIONAL_NUMBERS} holds those shapes as
 *       data, applied the same way and only when the whole number then fits its shape.</li>
 * </ol>
 *
 * <h2>Why it cannot make a wrong MRZ pass</h2>
 * <p>Every rule comes from the standard or from a published number format, and is applied once,
 * before any check digit is computed: nothing here tries characters until a check digit matches
 * (with one check digit, one random change in ten would). A correctly read MRZ is never changed,
 * since it holds no letter where a digit must be, and the other way round. The check digits are
 * then computed on the result as an independent test. A rule that were wrong would turn a right
 * character into a wrong one, the check would fail, and the document would be reported failed:
 * a false alarm, never a wrong value accepted. Every change is listed for the caller.
 *
 * <p>Discarded: correcting each misreading where it was seen (an O in the Italian card number, an
 * accent in a name). It worked for those cases and taught nothing about the next one.
 *
 * <p>Checklist: the layouts restate positions that {@link Icao9303MrzValidator}'s checks and
 * {@link Icao9303MrzDecoder} also slice by index; a change to one format must be made in all three.
 */
final class Icao9303MrzNormalizer {

    /**
     * The kind of each position, per format and row: {@code N} digits only, {@code A} letters only,
     * {@code X} either. A filler {@code <} may stand anywhere and is never changed.
     */
    private static final Map<Integer, List<String>> LAYOUTS = Map.of(
            // TD1, 3x30: code, state, document number, check, optional data /
            // birth, check, sex, expiry, check, nationality, optional data, composite / names
            30, List.of("AA" + "AAA" + "X".repeat(9) + "N" + "X".repeat(15),
                    "N".repeat(6) + "N" + "A" + "N".repeat(6) + "N" + "AAA" + "X".repeat(11) + "N",
                    "A".repeat(30)),
            // TD2, 2x36: code, state, names / document number, check, nationality, birth, check,
            // sex, expiry, check, optional data, composite
            36, List.of("A".repeat(36),
                    "X".repeat(9) + "N" + "AAA" + "N".repeat(6) + "N" + "A" + "N".repeat(6) + "N" + "X".repeat(7) + "N"),
            // TD3, 2x44: as TD2, with a personal number and its check digit before the composite
            44, List.of("A".repeat(44),
                    "X".repeat(9) + "N" + "AAA" + "N".repeat(6) + "N" + "A" + "N".repeat(6) + "N" + "X".repeat(14) + "NN"));

    /**
     * Document number shapes fixed by an issuing state, keyed by {@code <first letter of the
     * document code>:<issuing state>} of a TD1 card. Same letters as {@link #LAYOUTS}. Adding a
     * state is a line here. The Italian electronic identity card (CIE): two letters, five digits,
     * two letters, as in {@code CA00000AA}.
     */
    private static final Map<String, String> NATIONAL_NUMBERS = Map.of(
            "C:ITA", "AANNNNNAA");

    /** Letters that look like a digit, and the digit they stand for. */
    private static final Map<Character, Character> AS_DIGIT = Map.of(
            'O', '0', 'Q', '0', 'D', '0', 'I', '1', 'L', '1', 'Z', '2', 'S', '5', 'G', '6', 'B', '8');

    /** Digits that look like a letter, and the letter they stand for. */
    private static final Map<Character, Character> AS_LETTER = Map.of(
            '0', 'O', '1', 'I', '2', 'Z', '5', 'S', '6', 'G', '8', 'B');

    private Icao9303MrzNormalizer() {
    }

    /**
     * {@code rows} with every accented or lower-case letter written as the plain capital it stands
     * for ({@code Ò} as {@code O}), each change added to {@code corrections}. Runs before the rows
     * are brought to length, so it takes rows of any length.
     */
    static List<String> withPlainLetters(List<String> rows, List<String> corrections) {
        List<String> plain = new ArrayList<>(rows.size());
        for (int r = 0; r < rows.size(); r++) {
            StringBuilder row = new StringBuilder(rows.get(r));
            for (int i = 0; i < row.length(); i++) {
                char c = row.charAt(i);
                String base = Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFD)
                        .replaceAll("\\p{M}", "").toUpperCase(Locale.ROOT);
                if (base.length() == 1 && base.charAt(0) >= 'A' && base.charAt(0) <= 'Z' && base.charAt(0) != c) {
                    change(row, r, i, base.charAt(0), corrections);
                }
            }
            plain.add(row.toString());
        }
        return plain;
    }

    /**
     * {@code rows}, already of the exact length of their format, with every character made of the
     * kind its position requires where a look-alike allows it, then the document number made to
     * fit its national shape where one is known. Each change is added to {@code corrections}.
     */
    static List<String> byPosition(List<String> rows, List<String> corrections) {
        List<String> layout = LAYOUTS.get(rows.get(0).length());
        if (layout == null || layout.size() != rows.size()) {
            return rows;
        }
        List<String> out = new ArrayList<>(rows.size());
        for (int r = 0; r < rows.size(); r++) {
            StringBuilder row = new StringBuilder(rows.get(r));
            toKinds(row, r, 0, layout.get(r), corrections);
            out.add(row.toString());
        }
        return withNationalNumber(out, corrections);
    }

    /** The TD1 document number made to fit its state's shape, when one is known and the whole number then fits it. */
    private static List<String> withNationalNumber(List<String> rows, List<String> corrections) {
        if (rows.size() != 3) {
            return rows;
        }
        String upper = rows.get(0);
        String shape = NATIONAL_NUMBERS.get(upper.charAt(0) + ":" + upper.substring(2, 5));
        if (shape == null) {
            return rows;
        }
        StringBuilder row = new StringBuilder(upper);
        List<String> changes = new ArrayList<>();
        toKinds(row, 0, 5, shape, changes);
        if (!fits(row.substring(5, 5 + shape.length()), shape)) {
            return rows;   // not this format after all (a repeated prefix, a longer number): left as read
        }
        corrections.addAll(changes);
        return List.of(row.toString(), rows.get(1), rows.get(2));
    }

    /** Changes, from {@code offset} on, each character the {@code kinds} string says is of the wrong kind, if a look-alike exists. */
    private static void toKinds(StringBuilder row, int rowIndex, int offset, String kinds, List<String> corrections) {
        for (int i = 0; i < kinds.length(); i++) {
            char c = row.charAt(offset + i);
            Character replacement = switch (kinds.charAt(i)) {
                case 'N' -> Character.isLetter(c) ? AS_DIGIT.get(c) : null;
                case 'A' -> Character.isDigit(c) ? AS_LETTER.get(c) : null;
                default -> null;
            };
            if (replacement != null) {
                change(row, rowIndex, offset + i, replacement, corrections);
            }
        }
    }

    private static boolean fits(String value, String kinds) {
        for (int i = 0; i < kinds.length(); i++) {
            char c = value.charAt(i);
            boolean ok = kinds.charAt(i) == 'N' ? Character.isDigit(c) : kinds.charAt(i) != 'A' || Character.isLetter(c);
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** ICAO counts MRZ rows and positions from 1, so the listed change does too. */
    private static void change(StringBuilder row, int rowIndex, int position, char replacement, List<String> corrections) {
        corrections.add("row " + (rowIndex + 1) + ", position " + (position + 1) + ": " + row.charAt(position)
                + " -> " + replacement);
        row.setCharAt(position, replacement);
    }
}
