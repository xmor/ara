package io.ara.runtime.agent;

import io.ara.core.agent.ConversationTurn;
import io.ara.core.agent.SessionId;
import io.ara.core.agent.SessionStore;
import io.ara.core.agent.ToolExchange;
import io.ara.core.media.MediaRef;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Ordered log of {@link ConversationTurn}s for a single agent session.
 *
 * <p>Turns are stored oldest-first. {@link #recentTurns(int)} returns a
 * tail view bounded by {@code maxTurns} so callers can enforce a token budget
 * without knowing the full history length.
 *
 * <p>Seeded from {@code store.loadTurns(sessionId)} at construction, and every {@link
 * #addTurn} also writes through to {@code store} — with {@link SessionStore#noop()}
 * (the default), this degrades to exactly today's in-memory-only behavior at the cost
 * of one no-op call per turn.
 *
 * <p>The history is unbounded on purpose: callers replay up to their own budget and
 * nothing less. What bounds it in practice is the session's idle TTL — an evicted
 * session's history is garbage — and no cap is added, because a cap would change what
 * {@code AgentInstance.mediaSeenBy} can still resolve (media of older turns would stop
 * being visible to the run) and how far back {@link #truncate} can walk.
 *
 * <p><strong>Thread-safe.</strong> Writes ({@link #addTurn}, {@link #clear}, {@link
 * #truncate}) are serialised by {@link #writeLock} — a {@link ReentrantLock} rather than
 * a monitor, so a slow {@link SessionStore#appendTurn} call pins the writer's carrier
 * thread only while it holds the lock, and never any reader's. Reads ({@link
 * #recentTurns}, {@link #allTurns}, {@link #size}, {@link #mediaSeen}) never take any
 * lock at all: they take the {@code turns}/{@code seenMedia} references and see an
 * <em>immutable</em> list no writer can ever
 * mutate — no copying, no locking, no risk of {@link
 * java.util.ConcurrentModificationException}. A read observes the history as of one
 * instant: everything before or everything after a concurrent write, never a mix.
 *
 * <p><b>N1/U27, 2026-09-22:</b> this used to be one {@code synchronized(this)} shared by every
 * reader and writer alike. {@code AraRuntime.conversationHistory(...)}/{@code
 * SessionManager.listActive()} are read-only observability APIs callable from any thread while
 * a task is running, and on this project's JDK 21 target a reader merely <em>waiting to enter</em>
 * a monitor contended by a slow {@link SessionStore#appendTurn} call pins its own carrier exactly
 * as the writer holding it does — not just the writer's, every concurrent reader's too. Splitting
 * reads onto a lock-free path removes that multiplier entirely; {@link #writeLock} being a {@link
 * ReentrantLock} rather than a monitor means the writer itself no longer pins either — but neither
 * change makes a genuinely slow {@code store} implementation free of contention, only of pinning:
 * see {@link SessionStore}'s own javadoc for the non-blocking constraint a real implementation
 * must uphold.
 *
 * <p><b>Storage: an immutable snapshot, not a copy-on-write list.</b> Until now the
 * snapshot was a {@code CopyOnWriteArrayList}, chosen for exactly the lock-free reads the
 * reference above describes. But a COW list's stable snapshot <em>is</em> the whole array:
 * every {@link #recentTurns} and {@link #allTurns} copied the entire history even though
 * {@code recentTurns} returns only its tail and {@code allTurns}' callers only walk it —
 * an O(turns) copy per task for every session older than its replay budget, paid on the
 * hot path. An {@link AtomicReference} to an immutable list keeps the same write cost
 * (one O(turns) copy per {@code addTurn} — what a COW add already paid) and cuts the
 * reads: {@code allTurns} hands out the reference itself, O(1), and {@code recentTurns}
 * copies only the tail it returns. The safety argument gets simpler at the same time: an
 * immutable list cannot be disturbed by a concurrent writer, so there is no snapshot
 * mechanics left to reason about — and the pinning concern of N1/U27 stays resolved, since
 * a reader still never blocks on anything.
 */
public final class ConversationHistory {

    /** The turns, oldest first: readers take the reference, writers swap it under {@link #writeLock}. */
    private final AtomicReference<List<ConversationTurn>> turns;
    /**
     * The media every recorded turn has carried — its attachments, then the media of each of
     * its tool calls — in recording order, kept in step with {@link #turns}.
     *
     * <p>Why it exists: the per-task visible-media set ({@code AgentInstance.mediaSeenBy})
     * used to derive exactly this by walking every turn and tool exchange on every task —
     * O(turns + exchanges) per task, O(n²) over a session's life, and paid under the
     * session's execution lock. Keeping the flat list in step with the turns turns that walk
     * into a single immutable reference: the per-task cost drops to populating the access
     * map, which is proportional to the media actually present, not to the turn count.
     *
     * <p>A list, not a set, on purpose: a media id can recur across turns (the same
     * attachment sent again), the consumer deduplicates by id into a map anyway, and a set
     * would hash every add and every read for a deduplication this class does not need.
     *
     * <p>Swapped under {@link #writeLock} together with {@link #turns}, so a write to one is
     * never committed without the other. A reader takes the two references separately, so
     * across two reads it may see the media list from one instant and the turns from
     * another — each half is a valid snapshot of the history, never a torn one, and no
     * caller consumes the two together.
     */
    private final AtomicReference<List<MediaRef>> seenMedia;
    private final SessionStore store;
    private final SessionId sessionId;
    /** Serialises {@link #addTurn}/{@link #clear}/{@link #truncate} against each other. Dedicated object so callers cannot lock on us. */
    private final ReentrantLock writeLock = new ReentrantLock();

    public ConversationHistory(SessionStore store, SessionId sessionId) {
        this.store     = Objects.requireNonNull(store, "store must not be null");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId must not be null");
        // copyOf: the store contract does not promise the returned list is immutable, and
        // the reference this seeds is held for the session's whole life.
        this.turns     = new AtomicReference<>(List.copyOf(store.loadTurns(sessionId)));
        this.seenMedia = new AtomicReference<>(
                Collections.unmodifiableList(mediaOfAll(this.turns.get())));
    }

    /** The flat media of every turn in order: each turn's attachments, then its tool calls' media. */
    private static List<MediaRef> mediaOfAll(List<ConversationTurn> turns) {
        List<MediaRef> media = new ArrayList<>();
        for (ConversationTurn turn : turns) {
            media.addAll(mediaOf(turn));
        }
        return media;
    }

    /** The flat media of one turn: its attachments, then the media of each recorded tool call. */
    private static List<MediaRef> mediaOf(ConversationTurn turn) {
        List<MediaRef> media = new ArrayList<>(turn.media());
        for (ToolExchange exchange : turn.toolCalls()) {
            media.addAll(exchange.media());
        }
        return media;
    }

    /**
     * Appends a new turn at the end of the history and writes it through to the store.
     * The store write stays inside the lock so that the in-memory order and the persisted
     * order can never diverge.
     */
    public void addTurn(String userInput, String assistantOutput) {
        addTurn(userInput, assistantOutput, List.of());
    }

    /**
     * Appends a turn that carried attachments, recording their references. Same write-through
     * contract as {@link #addTurn(String, String)}; only references are stored, never bytes,
     * so a session's persisted history stays small however large the documents were.
     */
    public void addTurn(String userInput, String assistantOutput, List<MediaRef> media) {
        addTurn(userInput, assistantOutput, media, List.of());
    }

    /**
     * Appends a turn with the tool calls the agent made on it, when its memory configuration keeps them. Same
     * write-through contract as {@link #addTurn(String, String)}.
     */
    public void addTurn(String userInput, String assistantOutput, List<MediaRef> media, List<ToolExchange> toolCalls) {
        ConversationTurn turn = new ConversationTurn(userInput, assistantOutput, media, toolCalls);
        writeLock.lock();
        try {
            List<ConversationTurn> current = turns.get();
            List<ConversationTurn> next = new ArrayList<>(current.size() + 1);
            next.addAll(current);
            next.add(turn);
            turns.set(Collections.unmodifiableList(next));
            seenMedia.set(appendMedia(seenMedia.get(), mediaOf(turn)));
            store.appendTurn(sessionId, turn);
        } finally {
            writeLock.unlock();
        }
    }

    /** The media of {@code current} plus {@code added}, as a fresh immutable list — the same O(size) copy the turn list already pays. */
    private static List<MediaRef> appendMedia(List<MediaRef> current, List<MediaRef> added) {
        List<MediaRef> next = new ArrayList<>(current.size() + added.size());
        next.addAll(current);
        next.addAll(added);
        return Collections.unmodifiableList(next);
    }

    /**
     * Returns an immutable snapshot of the most recent {@code maxTurns} turns, ordered
     * oldest-first. If {@code maxTurns <= 0} or the history is empty, returns an empty list.
     */
    public List<ConversationTurn> recentTurns(int maxTurns) {
        if (maxTurns <= 0) return List.of();
        List<ConversationTurn> all = turns.get();
        if (all.size() <= maxTurns) return all;   // the whole history fits: it is the snapshot, no copy
        int from = all.size() - maxTurns;
        return List.copyOf(all.subList(from, all.size()));
    }

    /**
     * Returns an immutable snapshot of every recorded turn, oldest-first. The snapshot is the
     * reference itself — immutable lists need no copy — so this is O(1) no matter how long
     * the session has been running.
     */
    public List<ConversationTurn> allTurns() {
        return turns.get();
    }

    /** Total number of turns recorded so far. */
    public int size() {
        return turns.get().size();
    }

    /**
     * Keeps the first {@code keepTurns} turns and drops the rest, in memory and in the store: the way back to an earlier
     * point of a conversation, so that a message can be asked again as if the later ones had not happened. Does nothing
     * when there are not more turns than that. The store has no "cut", so the turns that stay are written again under
     * the session, next to the state it already held.
     *
     * @return how many turns were dropped
     */
    public int truncate(int keepTurns) {
        int keep = Math.max(0, keepTurns);
        writeLock.lock();
        try {
            List<ConversationTurn> current = turns.get();
            int dropped = current.size() - keep;
            if (dropped <= 0) return 0;
            List<ConversationTurn> kept = List.copyOf(current.subList(0, keep));
            if (store != SessionStore.noop()) {
                var state = store.loadState(sessionId);
                store.delete(sessionId);
                if (!state.isEmpty()) store.saveState(sessionId, state);
                kept.forEach(turn -> store.appendTurn(sessionId, turn));
            }
            turns.set(kept);
            // The dropped turns' media must stop being visible: rebuild from what stayed.
            // Truncate is a rare user action, so this walk is paid only then.
            seenMedia.set(Collections.unmodifiableList(mediaOfAll(kept)));
            return dropped;
        } finally {
            writeLock.unlock();
        }
    }

    /** Resets the in-memory history (e.g. on explicit session invalidation). */
    public void clear() {
        writeLock.lock();
        try {
            turns.set(List.of());
            seenMedia.set(List.of());
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * The media every recorded turn has carried, oldest first — the flat set the per-task
     * visible-media view is built from. The reference itself, like {@link #allTurns()}:
     * immutable, O(1), and lock-free.
     */
    public List<MediaRef> mediaSeen() {
        return seenMedia.get();
    }
}
