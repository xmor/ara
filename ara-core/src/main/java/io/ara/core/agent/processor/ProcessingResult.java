package io.ara.core.agent.processor;

import java.util.List;
import java.util.Objects;

/**
 * Result of an {@link InputProcessor} or {@link OutputProcessor}.
 *
 * <p>Sealed so callers are forced to handle both branches exhaustively via
 * {@code switch} — no accessor that throws on the wrong branch.
 *
 * <pre>{@code
 * switch (processor.process(input)) {
 *     case ProcessingResult.Pass pass     -> input = pass.value();
 *     case ProcessingResult.Reject reject -> return AgentResponse.failure(..., reject.reason());
 * }
 * }</pre>
 *
 * <p>A {@link Reject} always carries a human-readable {@code reason}. A processor that can
 * say <em>where</em> the payload is wrong — a schema validator — also lists the individual
 * {@link Issue}s, so a caller that is not reading English prose (an HTTP client, another
 * program) gets them as data rather than by parsing the reason. {@code issues} is empty
 * for every processor that has only a sentence to offer, which is all of them but one.
 *
 * <p><b>The two have different readers.</b> The {@code issues} go to the host, through
 * {@code AgentResponse.violation()}. The model — when the contract repairs a rejected answer — is sent
 * the {@code reason}, and only that. A processor that wants the model to fix the right thing must name
 * <em>where</em> in its reason, as {@code JsonSchemaValidator}'s does ("{@code $.items[1].price: string
 * found, number expected}"); structured issues alone do not reach it.
 */
public sealed interface ProcessingResult
        permits ProcessingResult.Pass, ProcessingResult.Reject {

    record Pass(String value) implements ProcessingResult {}

    /**
     * A rejection.
     *
     * <p><b>A rejection with a fallback</b> asks for a repair but does not want the task to fail when none
     * succeeds: when the contract's repair attempts are spent, or a repair returns the answer already rejected,
     * {@code fallback} is passed on — to the next processors of the chain, as a {@link Pass} would be — instead of
     * ending the task as a violation. It is for a check that can be helped by another attempt yet whose failure is a
     * fact the caller wants to see in the answer rather than a reason to lose it: the fallback carries that fact
     * (the check's outcome written into it). Without a fallback a rejection that survives the repairs fails the task,
     * as always.
     *
     * @param reason   human-readable summary of why the payload was rejected
     * @param issues   the individual problems behind it, possibly empty; never {@code null}
     * @param fallback the value to pass on when no repair fixes the payload; {@code null} fails the task instead
     */
    record Reject(String reason, List<Issue> issues, String fallback) implements ProcessingResult {

        public Reject {
            issues = List.copyOf(Objects.requireNonNullElse(issues, List.of()));
        }

        /** A rejection with no fallback — the shape before {@code fallback}. */
        public Reject(String reason, List<Issue> issues) {
            this(reason, issues, null);
        }

        /** A rejection with a reason and no itemised issues — the shape before {@code issues}. */
        public Reject(String reason) {
            this(reason, List.of(), null);
        }
    }

    /**
     * One problem found in a payload.
     *
     * @param path    where in the payload, in JSON Path notation ({@code $.items[2].price});
     *                {@code "$"} for the payload as a whole
     * @param message what is wrong there
     */
    record Issue(String path, String message) {

        public Issue {
            Objects.requireNonNull(path, "path must not be null");
            Objects.requireNonNull(message, "message must not be null");
        }
    }

    static ProcessingResult pass(String value)    { return new Pass(value); }
    static ProcessingResult reject(String reason) { return new Reject(reason); }

    static ProcessingResult reject(String reason, List<Issue> issues) {
        return new Reject(reason, issues);
    }

    /** A rejection that asks for a repair and, when none fixes the payload, passes {@code fallback} on (see {@link Reject}). */
    static ProcessingResult rejectOrKeep(String reason, String fallback) {
        return new Reject(reason, List.of(), Objects.requireNonNull(fallback, "fallback must not be null"));
    }
}
