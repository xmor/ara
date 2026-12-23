package io.ara.runtime.factory;

import io.ara.core.llm.LlmConfig;
import io.ara.core.llm.LlmProfile;
import io.ara.core.llm.LlmSelectionPolicy;
import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmClientFactory;
import io.ara.core.llm.LlmRouter;
import io.ara.core.llm.LlmTransport;
import io.ara.core.telemetry.AraTelemetry;
import io.ara.runtime.llm.LoggingLlmClient;
import io.ara.runtime.llm.ProfileBoundLlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Default implementation of {@link LlmRouter} (ADR-030).
 *
 * <p>Resolves the {@link LlmClient} to use for a given call by applying the
 * agent's {@link LlmSelectionPolicy}:
 * <ul>
 *   <li>{@code PRIMARY_ONLY}       — always use the primary client; no fallback</li>
 *   <li>{@code FAILOVER}           — try primary; on exception try each fallback in order</li>
 *   <li>{@code ROUND_ROBIN}        — distribute calls sequentially across all profiles</li>
 * </ul>
 *
 * <p>Client resolution order for each profile:
 * <ol>
 *   <li>Inline transport override: {@code profile.inlineTransport() != null} → {@link LlmClientFactory}</li>
 *   <li>Registry lookup by {@code transportId}</li>
 *   <li>Default registered client</li>
 * </ol>
 */
public final class DefaultLlmRouter implements LlmRouter {

    private static final Logger log = LoggerFactory.getLogger(DefaultLlmRouter.class);

    private final Map<String, LlmClient> registry;
    /** Read on every call: a runtime born without clients adopts its first one as default later. */
    private final Supplier<String>       defaultClientId;
    private final LlmClientFactory       clientFactory;
    private final AraTelemetry           telemetry;
    private final AtomicInteger          roundRobinIndex = new AtomicInteger(0);

    /**
     * The inline-transport clients, keyed by the transport itself.
     *
     * <p>Why they are kept: {@code LlmClientFactory.create} is contracted to be called once
     * per distinct transport, the result being shared thereafter (see its javadoc), and the
     * registry path already shares that way — the client found by transportId is the
     * instance registered for the whole life of the runtime this router serves. An inline
     * transport must get the same treatment: the transport is the unit of sharing
     * ({@code LlmTransport}), so building a client on every {@link #select} — one per task,
     * one per reflection attempt — was paying that construction on the hot path for an
     * instance that never changes.
     *
     * <p>Built with get, then create, then putIfAbsent on purpose: the client is not
     * created inside {@link ConcurrentHashMap#computeIfAbsent}, because that runs the
     * mapping function while holding a bin monitor, and client construction is work that
     * must not be done holding one. Under a race two threads may build the same client
     * twice; the first stored wins and the loser is dropped — an {@code LlmClient} holds
     * no resources of its own to close.
     */
    private final Map<LlmTransport, LlmClient> inlineClients = new ConcurrentHashMap<>();

    public DefaultLlmRouter(Map<String, LlmClient> registry,
                            String defaultClientId,
                            LlmClientFactory clientFactory) {
        this(registry, defaultClientId, clientFactory, AraTelemetry.noop());
    }

    /**
     * @param telemetry records the failover chain this router builds for reflection calls
     *                  ({@link FailoverLlmClient}); {@link AraTelemetry#noop()} when the
     *                  deployment does not trace.
     */
    public DefaultLlmRouter(Map<String, LlmClient> registry,
                            String defaultClientId,
                            LlmClientFactory clientFactory,
                            AraTelemetry telemetry) {
        this(registry, fixed(defaultClientId), clientFactory, telemetry, true);
    }

    private static Supplier<String> fixed(String id) {
        Objects.requireNonNull(id);
        return () -> id;
    }

    /**
     * A router that reads {@code liveRegistry} on every call instead of a snapshot, so a client
     * added to the map later is found under its id. The caller owns the map and must make it
     * safe for concurrent reads and writes.
     */
    public static DefaultLlmRouter over(Map<String, LlmClient> liveRegistry,
                                        String defaultClientId,
                                        LlmClientFactory clientFactory,
                                        AraTelemetry telemetry) {
        Objects.requireNonNull(defaultClientId);
        return over(liveRegistry, () -> defaultClientId, clientFactory, telemetry);
    }

    /**
     * Like {@link #over(Map, String, LlmClientFactory, AraTelemetry)}, with a default id that may change: read on
     * every call, so a runtime that started without clients can make its first registered one the default.
     */
    public static DefaultLlmRouter over(Map<String, LlmClient> liveRegistry,
                                        Supplier<String> defaultClientId,
                                        LlmClientFactory clientFactory,
                                        AraTelemetry telemetry) {
        return new DefaultLlmRouter(liveRegistry, defaultClientId, clientFactory, telemetry, false);
    }

    private DefaultLlmRouter(Map<String, LlmClient> registry,
                             Supplier<String> defaultClientId,
                             LlmClientFactory clientFactory,
                             AraTelemetry telemetry,
                             boolean snapshot) {
        Objects.requireNonNull(registry);
        this.registry        = snapshot ? Map.copyOf(registry) : registry;
        this.defaultClientId = Objects.requireNonNull(defaultClientId);
        this.clientFactory   = clientFactory;
        this.telemetry       = Objects.requireNonNull(telemetry, "telemetry must not be null");
    }

    @Override
    public LlmClient select(LlmConfig config, LlmCallContext callContext) {
        Objects.requireNonNull(config, "LlmConfig must not be null");

        LlmSelectionPolicy policy   = config.policy();
        List<LlmProfile>   all      = config.allProfiles();

        LlmClient client = switch (policy) {

            case FAILOVER -> {
                // Each fallback is bound to its own profile, so it never receives options written
                // for the primary: see ProfileBoundLlmClient.
                List<LlmClient> ordered = ProfileBoundLlmClient.bindToProfiles(
                        all.stream().map(p -> resolve(p, config)).toList(), all);
                yield ordered.size() == 1
                        ? ordered.get(0)
                        : new FailoverLlmClient(ordered, telemetry);
            }

            case ROUND_ROBIN -> {
                // floorMod keeps idx non-negative even after the AtomicInteger wraps at 2^31
                int idx = Math.floorMod(roundRobinIndex.getAndIncrement(), all.size());
                LlmClient picked = resolve(all.get(idx), config);
                yield idx == 0 ? picked : ProfileBoundLlmClient.bind(picked, config.primary(), all.get(idx));
            }

            default -> resolve(config.primary(), config);
        };

        return config.logIo() ? new LoggingLlmClient(client, config.logIoMaxChars()) : client;
    }

    private LlmClient resolve(LlmProfile profile, LlmConfig config) {
        // 1. Inline transport override (ADR-039 §3 asse A)
        if (clientFactory != null && profile.inlineTransport() != null) {
            log.debug("LlmRouter: using inline override model={}", profile.inlineTransport().modelName());
            return inlineClientFor(profile.inlineTransport());
        }

        // 2. Registry lookup by transportId
        String transportId = profile.transportId();
        if (transportId != null && !transportId.isBlank()) {
            LlmClient named = registry.get(transportId);
            if (named != null) {
                log.debug("LlmRouter: resolved '{}' from registry", transportId);
                return named;
            }
        }

        // 3. Default client
        String defaultId = defaultClientId.get();
        LlmClient def = registry.get(defaultId);
        if (def != null) {
            log.debug("LlmRouter: using default client '{}'", defaultId);
            return def;
        }

        throw new IllegalStateException(
                "No LlmClient found for transportId='" + transportId
                + "' and no default registered (defaultClientId='" + defaultId + "')");
    }

    /**
     * The shared client for one inline transport: a cached instance, or a fresh build
     * stored for this router's life — {@code create} is called once per distinct
     * transport, per its contract (see {@link #inlineClients} for the get/putIfAbsent
     * shape it forces).
     */
    private LlmClient inlineClientFor(LlmTransport transport) {
        LlmClient existing = inlineClients.get(transport);
        if (existing != null) return existing;
        LlmClient built = clientFactory.create(transport);
        LlmClient previous = inlineClients.putIfAbsent(transport, built);
        return previous != null ? previous : built;
    }
}
