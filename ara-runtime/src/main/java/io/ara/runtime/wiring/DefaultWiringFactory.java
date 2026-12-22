package io.ara.runtime.wiring;

import io.ara.core.artifact.ArtifactExtractor;
import io.ara.runtime.artifact.ArtifactSink;
import io.ara.core.agent.AgentConfig;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmConfig;
import io.ara.core.llm.LlmProfile;
import io.ara.core.llm.LlmTransport;
import io.ara.core.mcp.McpClient;
import io.ara.core.media.MediaStore;
import io.ara.core.telemetry.AraTelemetry;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.runtime.factory.CircuitBreakerLlmClient;
import io.ara.runtime.factory.CircuitStateRegistry;
import io.ara.runtime.factory.FailoverLlmClient;
import io.ara.runtime.llm.LoggingLlmClient;
import io.ara.runtime.llm.ImageFitLlmClient;
import io.ara.runtime.llm.MediaResolvingLlmClient;
import io.ara.runtime.llm.ProfileBoundLlmClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Default {@link WiringFactory}: resolves the LLM transport(s) for a config's profiles
 * from a shared {@link ResourceRegistry}, resolves the selection policy once at build
 * time (ADR-039 §"Forma di design" — {@code LlmSelectionPolicy} used to be re-applied
 * per call in {@code DefaultLlmRouter}; here it becomes a build-time step), and composes
 * the resulting {@link AgentWiring}.
 *
 * <p>Transport resolution mirrors {@code DefaultLlmRouter.resolve}'s three-step order
 * (inline override → registry lookup by {@code transportId} → default client), routed
 * through {@code llmTransports} — keyed by {@link LlmTransport} (ADR-039 §3's "asse A")
 * — so the resolved client becomes a ref-counted, versioned {@link Lease} instead of a
 * live map read (inline overrides) or a permanently-shared instance with no lifecycle
 * at all (named clients).
 */
public final class DefaultWiringFactory implements WiringFactory {

    private final ResourceRegistry<LlmTransport, LlmClient> llmTransports;
    private final String defaultLlmClientId;
    /** {@code null} when no MCP server was ever registered — the MCP step below is then a no-op. */
    private final ResourceRegistry<Supplier<McpClient>, McpClient> mcpTransports;
    private final Map<String, McpServerBinding> mcpServers;
    private final Function<AgentConfig, ToolRegistry> statelessToolRegistryFactory;
    /**
     * Wraps a session's complete tool registry — the stateless one and the MCP tools leased for
     * the session — in the runtime's policies (scope filter, approval gate, telemetry). Applied
     * last, on top of the MCP tools, so no tool reaches the model without passing them: applied
     * inside {@code statelessToolRegistryFactory} instead, as it used to be, they sat underneath
     * the MCP tools, which then ran with no scope check, no approval and no span.
     */
    private final BiFunction<AgentConfig, ToolRegistry, ToolRegistry> toolPolicies;
    private final MediaStore mediaStore;
    private final AraTelemetry telemetry;
    private final ArtifactSink artifactSink;
    /** Per-endpoint circuit health, keyed by {@code transportId} — see {@link CircuitStateRegistry}. */
    private final CircuitStateRegistry circuitStates;

    /**
     * The single entry point for constructing this factory: the three arguments every
     * deployment has (the LLM transport registry, the default client id, the stateless tool
     * registry factory), plus the optional pieces each deployment does not — MCP servers,
     * media, telemetry, artifacts, shared circuit health, tool policies.
     *
     * <p>Why a builder and not the seven telescoping constructors this class used to have —
     * one per optional dependency, each delegating to the next with one more positional
     * argument: the telescopes forced every call site to know the 10-argument order (the
     * 6-, 8- and 9-argument overloads had no direct caller anywhere in the repo — they
     * existed only as relay points in the delegation chain), and every new optional meant a
     * new constructor plus re-plumbing of every shorter one. A builder names each option at
     * the call site, and a new optional is one new setter with a sensible default and no
     * ripple. The defaults are exactly the ones the old shorter constructors applied (see
     * each setter below).
     */
    public static Builder builder(
            ResourceRegistry<LlmTransport, LlmClient> llmTransports,
            String defaultLlmClientId,
            Function<AgentConfig, ToolRegistry> statelessToolRegistryFactory
    ) {
        return new Builder(llmTransports, defaultLlmClientId, statelessToolRegistryFactory);
    }

    private DefaultWiringFactory(
            ResourceRegistry<LlmTransport, LlmClient> llmTransports,
            String defaultLlmClientId,
            ResourceRegistry<Supplier<McpClient>, McpClient> mcpTransports,
            Map<String, McpServerBinding> mcpServers,
            Function<AgentConfig, ToolRegistry> statelessToolRegistryFactory,
            MediaStore mediaStore,
            AraTelemetry telemetry,
            ArtifactExtractor artifactExtractor,
            CircuitStateRegistry circuitStates,
            BiFunction<AgentConfig, ToolRegistry, ToolRegistry> toolPolicies
    ) {
        this.toolPolicies                  = Objects.requireNonNull(toolPolicies, "toolPolicies must not be null");
        this.mediaStore                    = Objects.requireNonNull(mediaStore, "mediaStore must not be null");
        this.artifactSink                  = ArtifactSink.of(artifactExtractor, mediaStore);
        this.llmTransports                = Objects.requireNonNull(llmTransports, "llmTransports must not be null");
        this.defaultLlmClientId            = Objects.requireNonNull(defaultLlmClientId, "defaultLlmClientId must not be null");
        this.mcpTransports                 = mcpTransports;
        this.mcpServers                    = Map.copyOf(Objects.requireNonNull(mcpServers, "mcpServers must not be null"));
        this.statelessToolRegistryFactory  = Objects.requireNonNull(statelessToolRegistryFactory, "statelessToolRegistryFactory must not be null");
        this.telemetry                     = Objects.requireNonNull(telemetry, "telemetry must not be null");
        this.circuitStates                 = Objects.requireNonNull(circuitStates, "circuitStates must not be null");
    }

    /**
     * Fluent builder for {@link DefaultWiringFactory}: the three arguments of
     * {@link #builder(ResourceRegistry, String, Function)} are mandatory, every other piece
     * defaults to the "deployment without it" value stated on its setter. The produced
     * factory is immutable; the builder holds no shared state — configure it on one thread,
     * as any builder.
     */
    public static final class Builder {

        private final ResourceRegistry<LlmTransport, LlmClient> llmTransports;
        private final String defaultLlmClientId;
        private final Function<AgentConfig, ToolRegistry> statelessToolRegistryFactory;
        // null = no ARA-managed MCP servers: the MCP step in build() is then a no-op
        private ResourceRegistry<Supplier<McpClient>, McpClient> mcpTransports;
        private Map<String, McpServerBinding> mcpServers = Map.of();
        private MediaStore mediaStore = MediaStore.noop();
        private AraTelemetry telemetry = AraTelemetry.noop();
        private ArtifactExtractor artifactExtractor = ArtifactExtractor.none();
        // null = the factory gets its own registry; see circuitStates(...)
        private CircuitStateRegistry circuitStates;
        private BiFunction<AgentConfig, ToolRegistry, ToolRegistry> toolPolicies = (config, tools) -> tools;

        private Builder(ResourceRegistry<LlmTransport, LlmClient> llmTransports,
                        String defaultLlmClientId,
                        Function<AgentConfig, ToolRegistry> statelessToolRegistryFactory) {
            this.llmTransports = Objects.requireNonNull(llmTransports, "llmTransports must not be null");
            this.defaultLlmClientId = Objects.requireNonNull(defaultLlmClientId, "defaultLlmClientId must not be null");
            this.statelessToolRegistryFactory =
                    Objects.requireNonNull(statelessToolRegistryFactory, "statelessToolRegistryFactory must not be null");
        }

        /**
         * @param mcpTransports shared, ref-counted registry of MCP connections; leave unset
         *                       when no ARA-managed MCP server is registered
         * @param mcpServers     serverId → binding (lazy connector + tools adapter), for the
         *                       ids the agents' {@code config.mcpServerIds()} may reference;
         *                       an id not present here falls through entirely to the stateless
         *                       tool registry factory, unmanaged as before ADR-039
         */
        public Builder mcpServers(
                ResourceRegistry<Supplier<McpClient>, McpClient> mcpTransports,
                Map<String, McpServerBinding> mcpServers
        ) {
            this.mcpTransports = mcpTransports;
            this.mcpServers = mcpServers;
            return this;
        }

        /**
         * @param mediaStore where the bytes of a task's media live, so the adapter can fetch
         *                    them when it builds the provider request; the default is
         *                    {@link MediaStore#noop()}, for a deployment that never attaches media
         */
        public Builder mediaStore(MediaStore mediaStore) {
            this.mediaStore = Objects.requireNonNull(mediaStore, "mediaStore must not be null");
            return this;
        }

        /**
         * @param telemetry records the failover chain and the per-candidate breaker transitions
         *                  (see {@link FailoverLlmClient} / {@link CircuitBreakerLlmClient});
         *                  the default is {@link AraTelemetry#noop()}, for a deployment that
         *                  does not trace
         */
        public Builder telemetry(AraTelemetry telemetry) {
            this.telemetry = Objects.requireNonNull(telemetry, "telemetry must not be null");
            return this;
        }

        /**
         * @param artifactExtractor how the final answer of each agent is split into artifacts
         *                          that are stored in {@code mediaStore}; the default is
         *                          {@link ArtifactExtractor#none()}, which means no artifacts, and
         *                          so does a {@code mediaStore} that is {@link MediaStore#noop()} —
         *                          the pair cannot store anything
         */
        public Builder artifactExtractor(ArtifactExtractor artifactExtractor) {
            this.artifactExtractor = Objects.requireNonNull(artifactExtractor, "artifactExtractor must not be null");
            return this;
        }

        /**
         * @param circuitStates runtime-wide health of each LLM endpoint, keyed by the same
         *                      {@code transportId} the transport itself is shared by; passing the
         *                      registry that {@code AgentFactory} owns is what makes an outage cost one
         *                      round of timeouts for the whole runtime instead of one per session.
         *                      Unset, the factory gets its own registry, so circuit health is
         *                      shared by every session this factory wires — the previous
         *                      behaviour of a breaker per session is never silently restored.
         */
        public Builder circuitStates(CircuitStateRegistry circuitStates) {
            this.circuitStates = Objects.requireNonNull(circuitStates, "circuitStates must not be null");
            return this;
        }

        /**
         * @param toolPolicies wraps each session's complete tool registry, MCP tools included,
         *                     in the policies every call must pass; the default is
         *                     {@code (config, tools) -> tools} for none
         */
        public Builder toolPolicies(BiFunction<AgentConfig, ToolRegistry, ToolRegistry> toolPolicies) {
            this.toolPolicies = Objects.requireNonNull(toolPolicies, "toolPolicies must not be null");
            return this;
        }

        public DefaultWiringFactory build() {
            return new DefaultWiringFactory(llmTransports, defaultLlmClientId, mcpTransports, mcpServers,
                    statelessToolRegistryFactory, mediaStore, telemetry, artifactExtractor,
                    circuitStates != null ? circuitStates : new CircuitStateRegistry(), toolPolicies);
        }
    }

    /**
     * Fails when a tool the agent enabled has more than one owner: two of its MCP servers expose
     * the same name, or an MCP server exposes the name of a tool the agent already has. Such a
     * name used to resolve silently to whichever came first — the MCP tool over the agent's own,
     * the later server over the earlier one — so the model could run a tool other than the one it
     * was given, with nothing to say so. Only enabled names are checked: two servers that both
     * expose a tool this agent does not use are no problem for it.
     *
     * @throws IllegalStateException naming the tool and its owners; the session is not built
     */
    private static void requireUnambiguousTools(AgentConfig config, Map<String, List<String>> serversByToolId,
                                                ToolRegistry baseRegistry) {
        for (String toolId : config.enabledTools()) {
            List<String> servers = serversByToolId.getOrDefault(toolId, List.of());
            boolean alsoInRegistry = !servers.isEmpty() && baseRegistry.findById(toolId).isPresent();
            if (servers.size() > 1 || alsoInRegistry) {
                List<String> owners = new ArrayList<>();
                servers.forEach(server -> owners.add("MCP server '" + server + "'"));
                if (alsoInRegistry) {
                    owners.add("the agent's tool registry");
                }
                throw new IllegalStateException("Agent '" + config.agentId().value() + "' enables tool '"
                        + toolId + "', which is exposed by more than one source: " + String.join(", ", owners)
                        + ". Keep only one of them for this agent (remove a server from mcpServerIds, or the "
                        + "tool from the registry), so the name says which tool runs.");
            }
        }
    }

    /**
     * Lease → compose → wrap → tools, each step a method below, every lease acquired on the
     * way added to {@code acquired} so the catch can release them all if any step fails —
     * the transactional contract the interface states: no orphaned leases, no partially-
     * pinned wiring.
     */
    @Override
    public AgentWiring build(AgentConfig config) {
        Objects.requireNonNull(config, "config must not be null");
        List<Lease<?>> acquired = new ArrayList<>();
        LlmConfig llmConfig = config.llm();
        try {
            LlmClients clients = leaseLlmClients(config, acquired);
            LlmClient llm = applyClientWrappers(composeLlmClient(clients, llmConfig), llmConfig);
            McpTools mcp = collectMcpTools(config, acquired);
            ToolRegistry toolRegistry = buildToolRegistry(config, mcp);
            return new AgentWiring(config, llm, toolRegistry, List.copyOf(acquired), artifactSink, mediaStore);
        } catch (RuntimeException e) {
            releaseAll(acquired);
            throw e;
        }
    }

    /**
     * Acquires the transport lease of every profile the selection policy must reach — both
     * sides of a FAILOVER/ROUND_ROBIN pair, the primary alone otherwise — and binds each
     * fallback to its own profile.
     */
    private LlmClients leaseLlmClients(AgentConfig config, List<Lease<?>> acquired) {
        LlmConfig llmConfig = config.llm();
        List<LlmProfile> profilesToLease = switch (llmConfig.policy()) {
            case FAILOVER, ROUND_ROBIN -> llmConfig.allProfiles();
            default -> List.of(llmConfig.primary());
        };

        List<LlmClient> resolvedClients = new ArrayList<>(profilesToLease.size());
        // Collected alongside the clients because the circuit breaker below is keyed by it: the
        // health of an endpoint has to be shared by exactly the set of sessions that share its
        // transport, and this is that transport's registry key.
        List<String> transportIds = new ArrayList<>(profilesToLease.size());
        for (LlmProfile profile : profilesToLease) {
            LeasedTransport leased = leaseTransport(profile);
            acquired.add(leased.lease());
            resolvedClients.add(leased.lease().get());
            transportIds.add(leased.transportId());
        }
        // Each fallback is bound to its own profile, so it never receives the options the
        // call context carries for the primary: see ProfileBoundLlmClient.
        return new LlmClients(ProfileBoundLlmClient.bindToProfiles(resolvedClients, profilesToLease), transportIds);
    }

    /** Wraps the leased clients in whatever the selection policy needs: nothing, a circuit-broken failover chain, or a round-robin pool. */
    private LlmClient composeLlmClient(LlmClients clients, LlmConfig llmConfig) {
        return switch (llmConfig.policy()) {
            // Every candidate gets a circuit breaker over the health shared for its endpoint,
            // so an endpoint that keeps failing is skipped on subsequent calls without paying
            // its per-request timeout again and is re-probed by a single trial after a
            // cooldown. The breaker wrapper still lives on the session-pinned wiring
            // (ADR-039), but the state it reads does not: it belongs to the runtime-wide
            // CircuitStateRegistry, keyed by transportId. Keeping the state on the wrapper
            // meant each session held a private opinion about a transport they all share, so
            // an outage cost one round of timeouts per session and every new session re-learnt
            // it from CLOSED — see CircuitState for why health is not session state. The
            // reflection-only router (DefaultLlmRouter) deliberately stays on a plain
            // FailoverLlmClient: it rebuilds the pool per call, and now that health outlives
            // the pool a breaker there would be sound but still pointless, since that path
            // never reuses the wrapper it would attach it to.
            case FAILOVER -> clients.clients().size() == 1
                    ? clients.clients().get(0)
                    : new FailoverLlmClient(buildBreakers(clients.clients(), clients.transportIds()), telemetry);
            case ROUND_ROBIN -> new RoundRobinLlmClient(clients.clients());
            default -> clients.clients().get(0);
        };
    }

    /** Adds the per-config client wrappers, innermost first: I/O logging, then the media step. */
    private LlmClient applyClientWrappers(LlmClient llm, LlmConfig llmConfig) {
        if (llmConfig.logIo()) {
            llm = new LoggingLlmClient(llm, llmConfig.logIoMaxChars());
        }
        // Outermost, and applied here rather than where AraRuntime wraps its registered
        // clients: a client built on demand by an LlmClientFactory (ADR-039 dynamic
        // transports) is created inside the transport registry and never passes through
        // that point, so wrapping there would leave exactly those agents unable to resolve
        // a stored attachment — failing with "no MediaStore is wired" when one was. Every
        // agent's effective client, statically registered or leased, passes through here.
        //
        // Skipped entirely for the no-op store, which is the default: it can never resolve
        // anything, so a resolver backed by it fails exactly as the call context's own
        // default already does. Wrapping anyway would add a layer with no behaviour to it
        // and would change the identity of the leased client that callers can observe.
        //
        // Images are shrunk to a ceiling at the same point, for the same reason: every agent's
        // client passes here, so every agent sends a vision model images of a bounded size
        // (ImageFitLlmClient says why), and the stored originals stay whole for zoom_region.
        // Inside the resolver, because it reads the images' bytes through it.
        if (mediaStore != MediaStore.noop()) {
            llm = new MediaResolvingLlmClient(new ImageFitLlmClient(llm, ImageFitLlmClient.DEFAULT_MAX_SIDE_PX), mediaStore);
        }
        return llm;
    }

    /**
     * Opens — lazily, at first pin — the ARA-managed MCP servers the config references and
     * collects the tools each exposes, with the server→tool ownership map the ambiguity
     * check needs. No ARA-managed servers registered: a no-op.
     */
    private McpTools collectMcpTools(AgentConfig config, List<Lease<?>> acquired) {
        List<AraTool> mcpTools = new ArrayList<>();
        Map<String, List<String>> serversByToolId = new LinkedHashMap<>();
        if (mcpTransports != null) {
            for (String serverId : config.mcpServerIds()) {
                McpServerBinding binding = mcpServers.get(serverId);
                if (binding == null) continue;   // not ARA-managed — left to statelessToolRegistryFactory
                Lease<McpClient> mcpLease = mcpTransports.pinOrCreate(serverId, binding::connector);
                acquired.add(mcpLease);
                for (AraTool tool : binding.toolsAdapter().apply(mcpLease.get())) {
                    mcpTools.add(tool);
                    serversByToolId.computeIfAbsent(tool.toolId(), id -> new ArrayList<>()).add(serverId);
                }
            }
        }
        return new McpTools(mcpTools, serversByToolId);
    }

    /**
     * The session's complete tool registry: the stateless one, the MCP tools on top when
     * there are any, the runtime's policies on top of everything — applied last, so no tool
     * reaches the model without passing them (see the toolPolicies field).
     */
    private ToolRegistry buildToolRegistry(AgentConfig config, McpTools mcp) {
        ToolRegistry baseRegistry = statelessToolRegistryFactory.apply(config);
        requireUnambiguousTools(config, mcp.serversByToolId(), baseRegistry);
        ToolRegistry allTools = mcp.tools().isEmpty()
                ? baseRegistry
                : new CompositeToolRegistry(mcp.tools(), baseRegistry);
        return toolPolicies.apply(config, allTools);
    }

    /** Releases every lease a failed build acquired, best effort: the original failure is what matters. */
    private static void releaseAll(List<Lease<?>> acquired) {
        for (Lease<?> lease : acquired) {
            try {
                lease.close();
            } catch (RuntimeException ignore) {
                // best-effort rollback — the original failure is what matters
            }
        }
    }

    /**
     * A leased transport together with the registry key it was leased under. The key travels with
     * the lease because the caller needs it for the circuit breaker, and recomputing it there would
     * mean duplicating the three-step resolution below — the id a profile resolves to is only
     * unambiguous at the point the lease is taken.
     */
    private record LeasedTransport(String transportId, Lease<LlmClient> lease) { }

    /** The clients leased for one build, paired positionally with the registry keys that are their circuit breakers' health keys. */
    private record LlmClients(List<LlmClient> clients, List<String> transportIds) { }

    /** The tools the ARA-managed MCP servers expose, with the server→tool ownership map the ambiguity check needs. */
    private record McpTools(List<AraTool> tools, Map<String, List<String>> serversByToolId) { }

    /** One breaker per candidate, each over the shared health of its own endpoint. */
    private List<LlmClient> buildBreakers(List<LlmClient> clients, List<String> transportIds) {
        List<LlmClient> breakers = new ArrayList<>(clients.size());
        for (int i = 0; i < clients.size(); i++) {
            breakers.add(circuitStates.breakerFor(transportIds.get(i), clients.get(i), telemetry));
        }
        return breakers;
    }

    private LeasedTransport leaseTransport(LlmProfile profile) {
        if (profile.inlineTransport() != null) {
            String id = ContentAddressedTransportId.forInlineTransport(profile.inlineTransport());
            return new LeasedTransport(id, llmTransports.pinOrCreate(id, profile::inlineTransport));
        }

        String transportId = profile.transportId();
        if (transportId != null && !transportId.isBlank()) {
            Long pinnedVersion = profile.pinnedTransportVersion();
            if (pinnedVersion != null) {
                // Explicit opt-in pin (ADR-039 §4): the agent declared "I want vN, not
                // whatever is latest" for reproducibility/rollback — a missing version
                // is a real configuration error, not a case to silently paper over by
                // falling back to the default client like the follow-latest path below.
                //
                // The pinned version is part of the health key: two agents pinning different
                // versions of the same transportId talk to different endpoints, so one being
                // down says nothing about the other.
                return new LeasedTransport(transportId + "@v" + pinnedVersion,
                        llmTransports.pin(transportId, pinnedVersion));
            }
            try {
                return new LeasedTransport(transportId, llmTransports.pin(transportId));
            } catch (IllegalStateException notPublished) {
                // fall through to the default client, mirroring DefaultLlmRouter.resolve() step 3
            }
        }

        try {
            return new LeasedTransport(defaultLlmClientId, llmTransports.pin(defaultLlmClientId));
        } catch (IllegalStateException notPublished) {
            throw new IllegalStateException(
                    "No LlmClient found for transportId='" + transportId
                    + "' and no default registered (defaultClientId='" + defaultLlmClientId + "')");
        }
    }
}
