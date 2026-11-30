package io.ara.runtime.event;

import io.ara.core.agent.AraAgent;
import io.ara.core.event.AraEvent;

/**
 * Adapts an event's attachments to the agent that is about to read them, right before the run.
 *
 * <p>Whether a file can reach an agent depends on the agent, not on the event: a workflow whose
 * models read PDFs takes the PDF as it is, one that reads only text needs the PDF's text instead,
 * and every deployment has its own limits on size and count. So the decision is made per run, by
 * the application that knows its agents, and returned as the same event with its {@code text}
 * and {@code attachments} rewritten ({@link AraEvent#withContent}). A policy that cannot accept
 * the event at all throws {@link IllegalArgumentException}: the run is reported as a dispatch
 * failure with that message.
 *
 * <p>Implementations must be thread-safe: runs of different triggers prepare concurrently.
 */
@FunctionalInterface
public interface AttachmentPolicy {

    /** Passes every attachment through unchanged. */
    AttachmentPolicy AS_IS = (event, target) -> event;

    AraEvent prepare(AraEvent event, AraAgent target);
}
