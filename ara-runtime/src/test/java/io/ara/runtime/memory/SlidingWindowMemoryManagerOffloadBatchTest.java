package io.ara.runtime.memory;

import io.ara.core.memory.EmbeddingClient;
import io.ara.core.memory.MemoryEntry;
import io.ara.core.memory.SemanticEntry;
import io.ara.core.memory.SemanticStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The batched embedding of {@code offloadBeforeDiscard}: the evicted range goes out in
 * groups of 32 through {@code embedAll} — one provider round trip per group with a batched
 * adapter, the per-entry {@code embed()} loop is gone, the vectors zip back onto the right
 * entries, a failed group drops only its own entries, and the interrupt check between
 * groups still stops an already-interrupted thread before its next round trip.
 *
 * <p>The window is built so the eviction range is a single tool-call group — a
 * {@code assistant_tool_call} header plus its tool results, which DROP_MIDDLE evicts as one
 * unit per pass: two small anchors, the header, 40 small tool entries, and one large tool
 * entry that overflows the budget. Tool appends do not trigger eviction (the group may still
 * be receiving results), so a final user entry closes the group and fires the pass: the
 * overflow evicts the 42-entry group in one {@code offloadBeforeDiscard} call — two embed
 * groups (32 + 10) and one {@code upsertAll}.
 */
class SlidingWindowMemoryManagerOffloadBatchTest {

    private static final int MAX_TOKENS = 1_000;
    private static final int SMALL_TOOLS = 40;

    /** Records every upsertAll call and every entry within it, per call. */
    private static final class RecordingStore implements SemanticStore {
        final List<List<SemanticEntry>> batches = new ArrayList<>();
        final AtomicInteger upsertCalls = new AtomicInteger();

        @Override public void upsert(String agentId, String role, String type, String content, List<Float> vector) {
            upsertCalls.incrementAndGet();
        }
        @Override public void upsertAll(String agentId, List<SemanticEntry> entries) {
            batches.add(List.copyOf(entries));
        }
        @Override public List<MemoryEntry> search(String agentId, List<Float> queryVector, int limit) {
            return List.of();
        }

        List<SemanticEntry> all() {
            List<SemanticEntry> all = new ArrayList<>();
            batches.forEach(all::addAll);
            return all;
        }
    }

    /**
     * A batch-aware embed client. {@code embedAll} records each call's texts (one call per
     * group) and returns one vector per text derived from the text itself, so a test can
     * verify the zip; {@code embed} counts per-text calls and fails loudly — the offload
     * must no longer use it. The group index (1-based) at which to throw, or to set the
     * calling thread's interrupt flag, is configurable for the failure and interrupt tests.
     */
    private static final class GroupingEmbed implements EmbeddingClient {
        final List<List<String>> groups = new ArrayList<>();
        final AtomicInteger embedCalls = new AtomicInteger();
        int failGroup = -1;
        int interruptAfterGroup = -1;

        @Override public List<Float> embed(String text) {
            embedCalls.incrementAndGet();
            throw new UnsupportedOperationException("the per-entry embed() loop is gone");
        }
        @Override public List<List<Float>> embedAll(List<String> texts) {
            int call = groups.size() + 1;
            groups.add(List.copyOf(texts));
            if (call == failGroup) {
                throw new RuntimeException("simulated provider failure for group " + call);
            }
            if (call == interruptAfterGroup) {
                Thread.currentThread().interrupt();
            }
            List<List<Float>> vectors = new ArrayList<>(texts.size());
            for (String text : texts) vectors.add(vectorFor(text));
            return vectors;
        }
        @Override public int dimensions() { return 2; }
    }

    /** Derived from the text itself: a mis-zipped vector is detectable. */
    private static List<Float> vectorFor(String text) {
        return List.of((float) text.hashCode(), (float) text.length());
    }

    /**
     * Two anchors, a tool-call header, {@link #SMALL_TOOLS} small tools, then one large
     * tool that overflows the budget, and a final user entry that closes the group and
     * fires the eviction: the eviction range is the whole 42-entry group, in one offload
     * call.
     */
    private static void buildOverBudget(SlidingWindowMemoryManager m) {
        m.appendToWorkingMemory("user", "anchor one");
        m.appendToWorkingMemory("user", "anchor two");
        m.appendToWorkingMemory("assistant_tool_call", "header");
        for (int i = 0; i < SMALL_TOOLS; i++) {
            m.appendToWorkingMemory("tool", "t" + i + " " + "x".repeat(20));
        }
        m.appendToWorkingMemory("tool", "large " + "z".repeat(8_000));
        m.appendToWorkingMemory("user", "next");
    }

    private static SlidingWindowMemoryManager manager(SemanticStore store, EmbeddingClient embed) {
        return new SlidingWindowMemoryManager(MAX_TOKENS, EvictionPolicy.DROP_MIDDLE, null, store, embed, "agent-1");
    }

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();   // test hygiene: never leak an interrupt into the next test
    }

    @Test
    void offload_embedsTheRangeInGroupsOfThirtyTwo_andZipsVectorsOntoTheirEntries() {
        GroupingEmbed embed = new GroupingEmbed();
        RecordingStore store = new RecordingStore();

        buildOverBudget(manager(store, embed));

        assertEquals(List.of(32, 10), embed.groups.stream().map(List::size).toList(),
                "the 42-entry range is one offload call: two embed groups of at most 32");
        assertEquals(1, store.batches.size(), "the range still goes out as a single upsertAll per eviction");
        assertEquals(0, store.upsertCalls.get(), "never a per-entry upsert");
        assertEquals(0, embed.embedCalls.get(), "the per-entry embed() loop is gone");
        List<String> contents = store.all().stream().map(SemanticEntry::content).toList();
        for (int i = 0; i < contents.size(); i++) {
            String expected = i == 0 ? "header"
                    : i <= SMALL_TOOLS ? "t" + (i - 1) + " " + "x".repeat(20)
                    : "large " + "z".repeat(8_000);
            assertEquals(expected, contents.get(i), "window order must survive to the store");
        }
        for (SemanticEntry e : store.all()) {
            assertEquals(vectorFor(e.content()), e.vector(), "each vector must belong to its own entry's content");
        }
    }

    @Test
    void offload_aFailedGroupDropsOnlyItsOwnEntries() {
        GroupingEmbed embed = new GroupingEmbed();
        embed.failGroup = 1;
        RecordingStore store = new RecordingStore();

        buildOverBudget(manager(store, embed));

        assertEquals(List.of(32, 10), embed.groups.stream().map(List::size).toList(),
                "the failure must not stop the remaining groups");
        List<String> upserted = store.all().stream().map(SemanticEntry::content).toList();
        assertEquals(embed.groups.get(1), upserted, "the surviving group goes out in order");
        Set<String> failedGroup = Set.copyOf(embed.groups.get(0));
        assertTrue(upserted.stream().noneMatch(failedGroup::contains), "the failed group's entries are dropped");
    }

    @Test
    void offload_anInterruptBeforeAGroup_stopsTheEmbeddingAndTheUpsert() {
        GroupingEmbed embed = new GroupingEmbed();
        embed.interruptAfterGroup = 1;
        RecordingStore store = new RecordingStore();

        buildOverBudget(manager(store, embed));

        assertEquals(List.of(32), embed.groups.stream().map(List::size).toList(),
                "an interrupted thread must not start its second group");
        assertEquals(0, store.batches.size(), "the collected entries must not be upserted either");
        assertTrue(Thread.currentThread().isInterrupted(), "the interrupt flag itself must be left alone, not swallowed");
    }
}
