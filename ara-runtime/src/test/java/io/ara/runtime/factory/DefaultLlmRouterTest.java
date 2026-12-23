package io.ara.runtime.factory;

import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmClientFactory;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmConfig;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;
import io.ara.core.llm.LlmSelectionPolicy;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client a router resolves: a registry's client is the registered instance, and an inline
 * transport's client is built once per distinct transport and shared for the router's life —
 * the transport is the unit of sharing, and {@code LlmClientFactory} spells out the
 * once-per-transport contract this class pins.
 */
class DefaultLlmRouterTest {

    private static final class Stub implements LlmClient {
        final String id;

        Stub(String id) {
            this.id = id;
        }

        @Override public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) {
            return new LlmCompletion("ok-" + id, 1, 1, "stop", null);
        }

        @Override public String providerId() { return id; }
    }

    private static final class Registry {
        final Map<String, LlmClient> clients = new HashMap<>();

        LlmClient put(String id) {
            clients.put(id, new Stub(id));
            return clients.get(id);
        }
    }

    private static DefaultLlmRouter router(Registry registry, String defaultId, LlmClientFactory factory) {
        return new DefaultLlmRouter(registry.clients, defaultId, factory);
    }

    private static LlmConfig with(LlmProfile profile) {
        return new LlmConfig(profile, List.of(), LlmSelectionPolicy.PRIMARY_ONLY, false, 0);
    }

    private static LlmCallContext call() {
        return new LlmCallContext.Builder().agentType("test").build();
    }

    /** A profile whose inline transport points at {@code modelName} on the local endpoint. */
    private static LlmProfile inline(String modelName) {
        return LlmProfile.builder().baseUrl("http://local:8080").modelName(modelName).build();
    }

    @Test
    void anInlineTransportBuildsOneClientSharedAcrossSelects() {
        Registry registry = new Registry();
        registry.put("def");
        AtomicInteger builds = new AtomicInteger();
        DefaultLlmRouter router = router(registry, "def",
                transport -> { builds.incrementAndGet(); return new Stub("built"); });
        LlmProfile profile = inline("model-a");

        LlmClient first = router.select(with(profile), call());
        LlmClient second = router.select(with(profile), call());

        assertSame(first, second, "the same transport resolves to the same client");
        assertEquals(1, builds.get(), "create is called once per distinct transport, not per select");
    }

    @Test
    void distinctInlineTransportsGetDistinctClients() {
        Registry registry = new Registry();
        registry.put("def");
        AtomicInteger builds = new AtomicInteger();
        DefaultLlmRouter router = router(registry, "def",
                transport -> { builds.incrementAndGet(); return new Stub(transport.modelName()); });

        LlmClient a = router.select(with(inline("model-a")), call());
        LlmClient b = router.select(with(inline("model-b")), call());

        assertNotSame(a, b, "different models are different transports");
        assertEquals(2, builds.get());
    }

    @Test
    void aValueEqualTransportIsTheSameTransport() {
        Registry registry = new Registry();
        registry.put("def");
        AtomicInteger builds = new AtomicInteger();
        DefaultLlmRouter router = router(registry, "def",
                transport -> { builds.incrementAndGet(); return new Stub("built"); });

        // Two profiles built separately for the same endpoint and model: the transport is
        // content-addressed, so this is the same unit of sharing.
        LlmClient a = router.select(with(inline("model-a")), call());
        LlmClient b = router.select(with(inline("model-a")), call());

        assertSame(a, b);
        assertEquals(1, builds.get());
    }

    @Test
    void aFailedInlineBuildStoresNothing_andFailsAgain() {
        Registry registry = new Registry();
        registry.put("def");
        AtomicInteger builds = new AtomicInteger();
        DefaultLlmRouter router = router(registry, "def",
                transport -> {
                    builds.incrementAndGet();
                    throw new IllegalStateException("build failed");
                });
        LlmProfile profile = inline("model-a");

        assertThrows(IllegalStateException.class, () -> router.select(with(profile), call()));
        assertThrows(IllegalStateException.class, () -> router.select(with(profile), call()));
        assertEquals(2, builds.get(), "a failed build must not be cached: the second select tries again");
    }

    @Test
    void theRegistryPathStillReturnsTheRegisteredInstance() {
        Registry registry = new Registry();
        Stub named = (Stub) registry.put("qwen");
        AtomicInteger builds = new AtomicInteger();
        DefaultLlmRouter router = router(registry, "def",
                transport -> { builds.incrementAndGet(); return new Stub("built"); });
        LlmProfile profile = LlmProfile.builder().transportId("qwen").build();

        LlmClient first = router.select(with(profile), call());
        LlmClient second = router.select(with(profile), call());

        assertSame(named, first, "a registry client is the registered instance, not a build");
        assertSame(first, second);
        assertEquals(0, builds.get());
    }

    /**
     * The get/putIfAbsent shape under a race: several threads miss at once, several may
     * build, but every select returns the same instance and it is the one the map holds.
     */
    @Test
    void concurrentSelectsOfOneInlineTransportAgreeOnTheClient() throws Exception {
        Registry registry = new Registry();
        registry.put("def");
        AtomicInteger builds = new AtomicInteger();
        DefaultLlmRouter router = router(registry, "def",
                transport -> {
                    builds.incrementAndGet();
                    try { Thread.sleep(1); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    return new Stub("built-" + builds.get());
                });
        LlmProfile profile = inline("model-a");

        int threads = 64;
        List<LlmClient> seen = new CopyOnWriteArrayList<>();
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                    seen.add(router.select(with(profile), call()));
                } catch (Throwable t) {
                    failure.set(t);
                }
            });
        }
        go.countDown();
        for (Thread worker : workers) worker.join();

        assertNull(failure.get(), "concurrent selects must not throw: " + failure.get());
        assertEquals(threads, seen.size());
        for (LlmClient picked : seen) {
            assertSame(seen.get(0), picked, "one transport, one client, even under a build race");
        }
        assertTrue(builds.get() >= 1, "the transport was built");
        assertSame(seen.get(0), router.select(with(profile), call()),
                "and the shared client is still what the router resolves");
    }
}
