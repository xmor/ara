package io.ara.runtime.event;

import io.ara.core.agent.AgentResponse;
import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgents;
import io.ara.core.common.AgentId;
import io.ara.core.event.AraEvent;
import io.ara.core.event.EventFilter;
import io.ara.core.event.EventTrigger;
import io.ara.core.media.MediaRef;
import io.ara.core.media.MediaStore;
import io.ara.runtime.agent.AgentRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.ara.runtime.event.EventFixtures.mail;
import static io.ara.runtime.event.EventFixtures.pdf;
import static io.ara.runtime.event.EventFixtures.trigger;
import static io.ara.runtime.event.EventFixtures.waitFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TriggerDispatcherTest {

    private final AgentRegistry registry = new AgentRegistry();
    private final MediaStore media = MediaStore.inMemory();
    private final List<AgentTask> received = new CopyOnWriteArrayList<>();
    private final CountDownLatch gate = new CountDownLatch(1);
    private TriggerDispatcher dispatcher = new TriggerDispatcher(registry, media, AttachmentPolicy.AS_IS);

    @AfterEach
    void close() {
        gate.countDown();
        dispatcher.close();
    }

    /** An agent that records its task and, when {@code held}, waits for the gate before answering. */
    private void agent(String id, boolean held) {
        registry.register(AraAgents.deterministic(AgentId.of(id), task -> {
            received.add(task);
            if (held) {
                try {
                    gate.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return "done";
        }));
    }

    @Test
    void anEventBecomesATaskWithItsRenderedInputAndItsAttachments() throws Exception {
        agent("reader", false);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        List<byte[]> seenBytes = new CopyOnWriteArrayList<>();
        registry.replace(AraAgents.deterministic(AgentId.of("reader"), task -> {
            received.add(task);
            task.media().forEach(ref -> seenBytes.add(media.get(ref.mediaId()).orElseThrow()));
            return "done";
        }));

        dispatcher.dispatch(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.SKIP),
                mail("1", "anna@example.com", "Invoice", "pay", pdf("a.pdf")), recorder);

        waitFor(() -> recorder.completions.size() == 1);
        assertTrue(recorder.completions.get(0).isSuccess());
        assertTrue(received.get(0).input().endsWith("Read: ⟦Invoice⟧"));
        assertEquals(1, seenBytes.size(), "the agent reads the attachment from the media store");
        MediaRef ref = received.get(0).media().get(0);
        assertEquals("a.pdf", ref.name());
        assertTrue(media.get(ref.mediaId()).isEmpty(), "the attachment is released after the run");
    }

    @Test
    void skipDropsAnEventThatFindsTheTriggerBusy() throws Exception {
        agent("slow", true);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", EventFilter.ANY, "slow", EventTrigger.Concurrency.SKIP);

        dispatcher.dispatch(trigger, mail("1", "a@x", "one", ""), recorder);
        waitFor(() -> received.size() == 1);
        dispatcher.dispatch(trigger, mail("2", "a@x", "two", ""), recorder);
        assertEquals(1, recorder.skipped());

        gate.countDown();
        waitFor(() -> recorder.completions.size() == 2);
        assertEquals(1, received.size(), "the dropped event never ran");
    }

    @Test
    void queueRunsWaitingEventsOneAfterTheOtherInArrivalOrder() throws Exception {
        agent("slow", true);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", EventFilter.ANY, "slow", EventTrigger.Concurrency.QUEUE);

        dispatcher.dispatch(trigger, mail("1", "a@x", "one", ""), recorder);
        waitFor(() -> received.size() == 1);
        dispatcher.dispatch(trigger, mail("2", "a@x", "two", ""), recorder);
        dispatcher.dispatch(trigger, mail("3", "a@x", "three", ""), recorder);
        assertEquals(1, received.size(), "no second run while the first is going");

        gate.countDown();
        waitFor(() -> recorder.completions.size() == 3);
        assertEquals(0, recorder.skipped());
        assertEquals(List.of("one", "two", "three"),
                received.stream().map(task -> task.input().substring(task.input().lastIndexOf('⟦') + 1).replace("⟧", "")).toList());
    }

    @Test
    void aFullQueueDropsTheEventsPastItsLimit() throws Exception {
        agent("slow", true);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", EventFilter.ANY, "slow", EventTrigger.Concurrency.QUEUE);
        dispatcher.dispatch(trigger, mail("first", "a@x", "first", ""), recorder);
        waitFor(() -> received.size() == 1);

        for (int i = 0; i < TriggerDispatcher.QUEUE_LIMIT + 2; i++) {
            dispatcher.dispatch(trigger, mail("e" + i, "a@x", "s", ""), recorder);
        }

        assertEquals(2, recorder.skipped());
    }

    @Test
    void forgettingATriggerSkipsWhatWaitsForIt() throws Exception {
        agent("slow", true);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", EventFilter.ANY, "slow", EventTrigger.Concurrency.QUEUE);
        dispatcher.dispatch(trigger, mail("1", "a@x", "one", ""), recorder);
        waitFor(() -> received.size() == 1);
        dispatcher.dispatch(trigger, mail("2", "a@x", "two", ""), recorder);

        dispatcher.forget("t");

        assertEquals(1, recorder.skipped());
    }

    @Test
    void aRunNowIgnoresTheLane() throws Exception {
        agent("slow", true);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", EventFilter.ANY, "slow", EventTrigger.Concurrency.SKIP);
        dispatcher.dispatch(trigger, mail("1", "a@x", "one", ""), recorder);
        waitFor(() -> received.size() == 1);

        dispatcher.dispatchNow(trigger, mail("2", "a@x", "two", ""), recorder);

        waitFor(() -> received.size() == 2);
        assertEquals(2, received.size());
        assertEquals(0, recorder.skipped());
    }

    @Test
    void aMissingAgentIsReportedAndFreesTheLane() throws Exception {
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", EventFilter.ANY, "ghost", EventTrigger.Concurrency.SKIP);

        dispatcher.dispatch(trigger, mail("1", "a@x", "one", ""), recorder);
        dispatcher.dispatch(trigger, mail("2", "a@x", "two", ""), recorder);

        assertEquals(List.of("t:1", "t:2"), recorder.fires);
        assertEquals(2, recorder.completions.stream()
                .filter(r -> "agent not found".equals(r.failureReason())).count());
    }

    @Test
    void aPolicyThatRefusesTheEventIsADispatchFailure() throws Exception {
        agent("reader", false);
        dispatcher.close();
        dispatcher = new TriggerDispatcher(registry, media, (event, target) -> {
            throw new IllegalArgumentException("too many files");
        });
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();

        dispatcher.dispatch(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.SKIP),
                mail("1", "a@x", "one", "", pdf("a.pdf")), recorder);

        AgentResponse response = recorder.completions.get(0);
        assertFalse(response.isSuccess());
        assertEquals("failed to dispatch: too many files", response.failureReason());
        assertTrue(received.isEmpty());
    }

    @Test
    void aRunPastItsMaxDurationIsReportedAsTimedOut() throws Exception {
        agent("slow", true);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();

        dispatcher.dispatch(trigger("t", "slow", Duration.ofMillis(50)), mail("1", "a@x", "one", ""), recorder);

        waitFor(() -> recorder.completions.size() == 1);
        assertTrue(recorder.completions.get(0).failureReason().startsWith("timed out after PT0.05S"));
    }

    @Test
    void aTimeoutFreesTheLaneButKeepsTheMediaUntilTheRunReallyEnds() throws Exception {
        String pdfId = MediaStore.digestOf(pdf("a.pdf").content());
        CountDownLatch runMayReadItsMedia = new CountDownLatch(1);
        List<Boolean> mediaStillThere = new CopyOnWriteArrayList<>();
        registry.register(AraAgents.deterministic(AgentId.of("slow"), task -> {
            received.add(task);
            if (task.input().contains("⟦one⟧")) {
                // The run outlives its own maxDuration and reads the media only after the
                // deadline has rung: a model client resolves the refs at each LLM call it makes.
                try {
                    runMayReadItsMedia.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                task.media().forEach(ref -> mediaStillThere.add(media.get(ref.mediaId()).isPresent()));
            }
            return "done";
        }));
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", "slow", Duration.ofMillis(200));
        dispatcher.dispatch(trigger, mail("1", "a@x", "one", "", pdf("a.pdf")), recorder);

        waitFor(() -> received.size() == 1);
        waitFor(() -> recorder.completions.size() == 1);
        assertTrue(recorder.completions.get(0).failureReason().startsWith("timed out"),
                "the deadline is reported to the listener");
        assertTrue(media.get(pdfId).isPresent(),
                "the run still executes underneath, so its media stay in the store past the deadline");

        // The lane was freed at the deadline: the next event runs while the first run still goes.
        dispatcher.dispatch(trigger, mail("2", "a@x", "two", ""), recorder);
        waitFor(() -> received.size() == 2);

        runMayReadItsMedia.countDown();
        waitFor(() -> media.get(pdfId).isEmpty());
        assertEquals(List.of(true), mediaStillThere,
                "the run could still read its own media after the deadline rang");
    }

    @Test
    void aRunThatFinishesBeforeItsMaxDurationIsUnaffectedByTheBell() throws Exception {
        List<byte[]> seen = new CopyOnWriteArrayList<>();
        registry.register(AraAgents.deterministic(AgentId.of("reader"), task -> {
            task.media().forEach(ref -> seen.add(media.get(ref.mediaId()).orElseThrow()));
            return "done";
        }));
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        String pdfId = MediaStore.digestOf(pdf("a.pdf").content());

        dispatcher.dispatch(trigger("t", "reader", Duration.ofSeconds(10)),
                mail("1", "a@x", "one", "", pdf("a.pdf")), recorder);

        waitFor(() -> recorder.completions.size() == 1);
        assertTrue(recorder.completions.get(0).isSuccess());
        assertEquals(1, seen.size(), "the agent read the attachment from the media store");
        assertTrue(media.get(pdfId).isEmpty(), "the media are released once the run really ended");
    }

    @Test
    void theBellOfARunThatEndedInTimeLeavesTheQueueAndTheEventWithIt() throws Exception {
        agent("reader", false);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", "reader", Duration.ofHours(1));

        for (int i = 0; i < 20; i++) {
            dispatcher.dispatch(trigger, mail(Integer.toString(i), "a@x", "m" + i, "", pdf("a.pdf")), recorder);
        }

        waitFor(() -> recorder.completions.size() == 20);
        // A cancelled bell left in the queue would hold its event, attachments included, for the hour.
        waitFor(() -> dispatcher.pendingBells() == 0);
        assertEquals(0, dispatcher.pendingBells(), "no cancelled bell is left waiting for its hour");
    }

    @Test
    void aQueuedEventStartsOnlyAfterThePreviousOutcomeIsReported() throws Exception {
        agent("slow", true);
        EventFixtures.Recorder recorder = new EventFixtures.Recorder();
        EventTrigger trigger = trigger("t", EventFilter.ANY, "slow", EventTrigger.Concurrency.QUEUE);

        dispatcher.dispatch(trigger, mail("1", "a@x", "one", ""), recorder);
        waitFor(() -> received.size() == 1);
        dispatcher.dispatch(trigger, mail("2", "a@x", "two", ""), recorder);

        gate.countDown();
        waitFor(() -> recorder.completions.size() == 2);
        assertEquals(List.of("fire t:1", "complete t:1", "fire t:2", "complete t:2"), recorder.order,
                "through the lane the listener sees onFire/onComplete pairs strictly in order");
    }

    @Test
    void aThrowingListenerDoesNotBreakTheRun() throws Exception {
        agent("reader", false);
        TriggerListener throwing = new TriggerListener() {
            @Override
            public void onFire(EventTrigger trigger, AraEvent event) {
                throw new IllegalStateException("boom");
            }
        };

        dispatcher.dispatch(trigger("t", EventFilter.ANY, "reader", EventTrigger.Concurrency.SKIP),
                mail("1", "a@x", "one", ""), throwing);

        waitFor(() -> received.size() == 1);
        assertEquals(1, received.size());
    }
}
