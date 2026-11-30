package io.ara.core.event;

import java.time.Duration;
import java.util.List;

/**
 * Something the broker asks, at a regular interval, for the events that happened since the last
 * time: a mailbox, and later a folder or a queue.
 *
 * <p><b>Contract.</b> {@link #poll()} returns the events not yet acknowledged; the broker stores
 * each one and only then calls {@link #acknowledge(AraEvent)}, so an event is never lost between
 * "read" and "stored" (a crash in between makes the source return it again, and the broker's
 * deduplication by {@link AraEvent#key()} drops the repeat). Acknowledging is the source's own
 * business: a mailbox marks the message read.
 *
 * <p>Only the polling shape exists. A push source (a webhook, IMAP IDLE) would hand events to the
 * broker as they come instead of being asked; it is left out until one is written, because the
 * shape of its lifecycle — who owns the listening thread, how it reports a broken connection — is
 * best decided with a real one in hand. A schedule is not an {@code EventSource}: its clock lives
 * in the scheduler, which hands each tick straight to the same dispatcher.
 *
 * <p>Implementations are called from one broker thread at a time per source; they need not be
 * thread-safe, but {@link #close()} may come from another thread while a poll is running.
 */
public interface EventSource extends AutoCloseable {

    /**
     * The events not yet acknowledged, oldest first. A source bounds the batch itself (a mailbox
     * reads at most N messages per poll). An exception means "could not reach the source this
     * time": the broker logs it and polls again at the next interval.
     */
    List<AraEvent> poll() throws Exception;

    /** Confirms that {@code event} is stored and will not be lost. Called once per event, after storage. */
    void acknowledge(AraEvent event) throws Exception;

    /** How long the broker waits between two polls. */
    Duration interval();

    /** Releases connections. Called once, when the source is removed or the broker stops. */
    @Override
    void close() throws Exception;
}
