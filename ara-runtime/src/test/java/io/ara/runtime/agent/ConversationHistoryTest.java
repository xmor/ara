package io.ara.runtime.agent;

import io.ara.core.agent.ConversationTurn;
import io.ara.core.agent.SessionId;
import io.ara.core.agent.SessionStore;
import io.ara.core.agent.ToolExchange;
import io.ara.core.media.MediaRef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ConversationHistoryTest {

    @Test
    void seedsFromStore_atConstruction() {
        SessionStore store = SessionStore.inMemory();
        SessionId id = SessionId.of("s1");
        store.appendTurn(id, new ConversationTurn("earlier", "reply"));

        ConversationHistory history = new ConversationHistory(store, id);

        assertEquals(1, history.size());
        assertEquals("earlier", history.allTurns().get(0).userInput());
    }

    @Test
    void addTurn_writesThroughToStore() {
        SessionStore store = SessionStore.inMemory();
        SessionId id = SessionId.of("s1");
        ConversationHistory history = new ConversationHistory(store, id);

        history.addTurn("hi", "hello");

        List<ConversationTurn> persisted = store.loadTurns(id);
        assertEquals(1, persisted.size());
        assertEquals("hi", persisted.get(0).userInput());
        assertEquals("hello", persisted.get(0).assistantOutput());
    }

    @Test
    void noopStore_behavesExactlyAsBeforePersistenceExisted() {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));

        history.addTurn("hi", "hello");

        assertEquals(1, history.size(), "the in-process list still works — only the store side-channel is a no-op");
    }

    @Test
    void recentTurns_boundedByMaxTurns_stillWorksAfterSeeding() {
        SessionStore store = SessionStore.inMemory();
        SessionId id = SessionId.of("s1");
        store.appendTurn(id, new ConversationTurn("t1", "r1"));
        store.appendTurn(id, new ConversationTurn("t2", "r2"));
        store.appendTurn(id, new ConversationTurn("t3", "r3"));

        ConversationHistory history = new ConversationHistory(store, id);

        List<ConversationTurn> recent = history.recentTurns(2);
        assertEquals(List.of("t2", "t3"), recent.stream().map(ConversationTurn::userInput).toList());
    }

    /**
     * Regression: {@code allTurns()}/{@code recentTurns()} used to hand back {@code
     * Collections.unmodifiableList} views over the live backing {@code ArrayList}. Those are
     * read-only observability APIs reachable from any thread (e.g. {@code
     * AraRuntime.conversationHistory}) while the task thread appends turns, so iterating one
     * raced the writer straight into a {@link java.util.ConcurrentModificationException}.
     */
    @Test
    void readsAreSafeWhileAnotherThreadAppends() throws Exception {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        int writes = 2_000;

        AtomicReference<Throwable> readerFailure = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);

        Thread reader = Thread.ofVirtual().start(() -> {
            try {
                started.await();
                for (int i = 0; i < writes; i++) {
                    // Every accessor must survive concurrent structural modification.
                    history.allTurns().forEach(ConversationTurn::userInput);
                    history.recentTurns(5).forEach(ConversationTurn::userInput);
                    history.size();
                    history.mediaSeen().size();
                }
            } catch (Throwable t) {
                readerFailure.set(t);
            }
        });

        started.countDown();
        for (int i = 0; i < writes; i++) {
            history.addTurn("u" + i, "a" + i,
                    List.of(new MediaRef("id-" + i, "image/png", "m" + i, 1L, null)), List.of());
        }
        reader.join();

        assertNull(readerFailure.get(), "concurrent reads must not throw: " + readerFailure.get());
        assertEquals(writes, history.size());
    }

    @Test
    void returnedListsAreImmutableSnapshots_notLiveViews() {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        history.addTurn("first", "r1");

        List<ConversationTurn> snapshot = history.allTurns();
        history.addTurn("second", "r2");

        assertEquals(1, snapshot.size(), "a snapshot must not observe turns added after it was taken");
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.add(new ConversationTurn("x", "y")));
    }

    /**
     * The read side of the immutable-snapshot storage: a budget that covers the whole history
     * returns it as-is (the read paid no copy), the tail that does not fit is a separate
     * immutable list, and a later write swaps the reference so no earlier view moves.
     */
    @Test
    void recentTurns_copiesNothing_whenTheHistoryFits_andSnapshotsDoNotMove() {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        history.addTurn("t1", "r1");
        history.addTurn("t2", "r2");
        history.addTurn("t3", "r3");

        assertSame(history.allTurns(), history.recentTurns(3),
                "a budget that covers the whole history returns it as-is: the read paid no copy");
        List<ConversationTurn> whole = history.recentTurns(10);
        List<ConversationTurn> tail = history.recentTurns(2);
        assertNotSame(history.allTurns(), tail);
        assertEquals(List.of("t2", "t3"), tail.stream().map(ConversationTurn::userInput).toList());
        assertThrows(UnsupportedOperationException.class,
                () -> tail.add(new ConversationTurn("x", "y")));

        history.addTurn("t4", "r4");
        assertEquals(3, whole.size(), "a snapshot taken before a write is not disturbed by it");
        assertEquals(2, tail.size());
        assertEquals(List.of("t2", "t3", "t4"),
                history.recentTurns(3).stream().map(ConversationTurn::userInput).toList(),
                "and the new turn is visible to new reads");
    }

    /**
     * A read racing {@code clear()} sees either a consistent prefix of the history-so-far or
     * nothing — never a torn list: the snapshot is an immutable reference a writer swaps, so a
     * half-cleared state is unrepresentable. This is the canary for the swap: a rewrite that
     * mutated the backing list in place would let a reader observe, or throw on, a partial
     * clear.
     */
    @Test
    void readsRacingClear_neverSeeAPartialHistory() throws Exception {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        int fill = 1_000;
        int rounds = 5;

        AtomicReference<Throwable> readerFailure = new AtomicReference<>();
        AtomicBoolean done = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);

        Thread reader = Thread.ofVirtual().start(() -> {
            try {
                started.await();
                while (!done.get()) {
                    List<ConversationTurn> list = history.allTurns();
                    for (int i = 0; i < list.size(); i++) {
                        if (!("u" + i).equals(list.get(i).userInput())) {
                            readerFailure.set(new AssertionError("torn history: position " + i
                                    + " holds " + list.get(i).userInput()));
                            return;
                        }
                    }
                }
            } catch (Throwable t) {
                readerFailure.set(t);
            }
        });

        started.countDown();
        for (int round = 0; round < rounds; round++) {
            for (int i = 0; i < fill; i++) {
                history.addTurn("u" + i, "a" + i);
            }
            history.clear();
        }
        done.set(true);
        reader.join();

        assertNull(readerFailure.get(), "concurrent reads must see whole histories only: " + readerFailure.get());
        assertEquals(0, history.size(), "the last clear won");
    }

    @Test
    void truncate_keepsTheFirstTurns_inMemoryAndInTheStore() {
        SessionStore store = SessionStore.inMemory();
        SessionId id = SessionId.of("s1");
        store.saveState(id, java.util.Map.of("k", "v"));
        ConversationHistory history = new ConversationHistory(store, id);
        history.addTurn("t1", "r1");
        history.addTurn("t2", "r2");
        history.addTurn("t3", "r3");

        assertEquals(2, history.truncate(1));

        assertEquals(List.of("t1"), history.allTurns().stream().map(ConversationTurn::userInput).toList());
        assertEquals(List.of("t1"), store.loadTurns(id).stream().map(ConversationTurn::userInput).toList());
        assertEquals("v", store.loadState(id).get("k"), "the session state is not lost with the turns");
        history.addTurn("t2b", "r2b");
        assertEquals(List.of("t1", "t2b"), store.loadTurns(id).stream().map(ConversationTurn::userInput).toList());
    }

    @Test
    void truncate_withNothingToDrop_changesNothing() {
        ConversationHistory history = new ConversationHistory(SessionStore.inMemory(), SessionId.of("s1"));
        history.addTurn("t1", "r1");

        assertEquals(0, history.truncate(1));
        assertEquals(0, history.truncate(5));
        assertEquals(1, history.size());
        assertEquals(1, history.truncate(0));
        assertEquals(0, history.size());
    }

    @Test
    void mediaSeen_tracksTurnAttachmentsAndToolCallMedia() {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        MediaRef attached = new MediaRef("id-attached", "image/png", "attached.png", 1L, null);
        MediaRef fromTool = new MediaRef("id-tool", "image/png", "from-tool.png", 1L, null);

        history.addTurn("hi", "hello", List.of(attached),
                List.of(new ToolExchange("crop", "{}", "ok", List.of(fromTool))));

        assertEquals(List.of(attached, fromTool), history.mediaSeen(),
                "the turn's attachments first, then the media its tool calls returned");
    }

    @Test
    void mediaSeen_seededFromStoreLikeTheTurnsAre() {
        SessionStore store = SessionStore.inMemory();
        SessionId id = SessionId.of("s1");
        MediaRef earlier = new MediaRef("id-earlier", "image/png", "earlier.png", 1L, null);
        store.appendTurn(id, new ConversationTurn("u", "a", List.of(earlier), List.of()));

        ConversationHistory history = new ConversationHistory(store, id);

        assertEquals(List.of(earlier), history.mediaSeen());
    }

    @Test
    void mediaSeen_forgetsTheMediaOfTruncatedTurns() {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        MediaRef keep = new MediaRef("id-keep", "image/png", "keep.png", 1L, null);
        MediaRef drop = new MediaRef("id-drop", "image/png", "drop.png", 1L, null);
        MediaRef dropFromTool = new MediaRef("id-drop-tool", "image/png", "drop-tool.png", 1L, null);
        history.addTurn("t1", "r1", List.of(keep), List.of());
        history.addTurn("t2", "r2", List.of(drop),
                List.of(new ToolExchange("t", "{}", "ok", List.of(dropFromTool))));

        assertEquals(1, history.truncate(1));

        assertEquals(List.of(keep), history.mediaSeen(),
                "a truncated turn's attachments and tool media stop being visible");

        MediaRef later = new MediaRef("id-later", "image/png", "later.png", 1L, null);
        history.addTurn("t2b", "r2b", List.of(later), List.of());
        assertEquals(List.of(keep, later), history.mediaSeen(),
                "and new turns keep extending what is visible");
    }

    @Test
    void mediaSeen_resetByClear() {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        history.addTurn("t", "r", List.of(new MediaRef("id", "image/png", "a.png", 1L, null)), List.of());

        history.clear();

        assertEquals(List.of(), history.mediaSeen());
    }

    /**
     * The read side of the media mirror: the snapshot is an immutable reference the writer
     * swaps, so a read taken before a write is not disturbed by it and cannot be mutated
     * either — the same contract {@link #allTurns()} has (see
     * returnedListsAreImmutableSnapshots_notLiveViews).
     */
    @Test
    void mediaSeen_snapshotsAreImmutableAndDoNotMove() {
        ConversationHistory history = new ConversationHistory(SessionStore.noop(), SessionId.of("s1"));
        history.addTurn("t1", "r1", List.of(new MediaRef("id-1", "image/png", "a.png", 1L, null)), List.of());

        List<MediaRef> snapshot = history.mediaSeen();
        history.addTurn("t2", "r2", List.of(new MediaRef("id-2", "image/png", "b.png", 1L, null)), List.of());

        assertEquals(1, snapshot.size(), "a snapshot must not observe media added after it was taken");
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.add(new MediaRef("id-3", "image/png", "c.png", 1L, null)));
        assertEquals(2, history.mediaSeen().size(), "and the new media is visible to new reads");
    }
}
