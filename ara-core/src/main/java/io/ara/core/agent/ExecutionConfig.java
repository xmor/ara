package io.ara.core.agent;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Execution sub-record of {@link AgentConfig}: how the agent executes a task.
 *
 * <p>I/O contracts ({@code InputProcessor}/{@code OutputProcessor} chains) are
 * orthogonal to this configuration — pass an explicit {@link AgentContract} to
 * {@code AgentFactory.create(config, contract)} instead of describing them here.
 *
 * <p>{@code enabledTools} is the complete list of tools the agent may use, by id, and never
 * {@code null}: a {@code null} given to the constructor becomes an empty list, and an empty list
 * enables no tool. There is no "every tool" value — each agent is given its tools one by one, MCP
 * tools included, so that adding a tool to a shared registry never hands it to an agent nobody
 * chose to give it to.
 *
 * <p>{@code approvalRequiredTools} names the tools, among {@code enabledTools}, that must be
 * approved by a human before each call — an MCP tool that deletes a repository, a tool that sends
 * mail. It is how an agent's author marks a tool as needing approval when the tool itself declares
 * no risk, which is the case of every MCP tool. A name that is not in {@code enabledTools} is
 * rejected: it would mark nothing, and is almost certainly a typo. {@code null} when no tool is
 * listed — an empty list is stored as {@code null} too — so that a configuration that lists none
 * keeps the behavioural hash it had before the field existed ({@code SpecLineage} hashes an empty
 * list but skips a {@code null}). Read it through {@code AgentConfig.approvalRequiredTools()},
 * which is never {@code null}.
 */
public record ExecutionConfig(
        String                    plannerStrategy,
        StrategyConfig            strategyConfig,
        List<String>              enabledTools,
        List<String>              mcpServerIds,
        int                       maxIterations,
        Duration                  executionTimeout,
        int                       maxTokensPerStep,
        boolean                   humanApprovalRequired,
        String                    knowledgeBaseId,
        SessionBusyPolicy         sessionBusyPolicy,
        String                    retrieverId,
        DelegateStateAccess       delegateStateAccess,
        Duration                  sessionTtl,
        List<String>              grantedScopes,
        List<String>              visibleToScopes,
        List<String>              requiredScopes,
        boolean                   requiresApproval,
        AsyncDelegation           asyncDelegation,
        AsyncSupport              asyncSupport,
        List<String>              approvalRequiredTools,
        String                    workingFolder
) {
    /** Idle time after which an unused session is reclaimed, when none is configured. */
    public static final Duration DEFAULT_SESSION_TTL = Duration.ofMinutes(30);

    public ExecutionConfig {
        plannerStrategy  = Objects.requireNonNullElse(plannerStrategy, "react");
        enabledTools     = List.copyOf(Objects.requireNonNullElse(enabledTools,     List.of()));
        mcpServerIds     = List.copyOf(Objects.requireNonNullElse(mcpServerIds,     List.of()));
        grantedScopes    = List.copyOf(Objects.requireNonNullElse(grantedScopes,    List.of()));
        visibleToScopes  = List.copyOf(Objects.requireNonNullElse(visibleToScopes,  List.of()));
        requiredScopes   = List.copyOf(Objects.requireNonNullElse(requiredScopes,   List.of()));
        approvalRequiredTools = approvalRequiredTools == null || approvalRequiredTools.isEmpty()
                ? null : List.copyOf(approvalRequiredTools);
        for (String tool : Objects.requireNonNullElse(approvalRequiredTools, List.<String>of())) {
            if (!enabledTools.contains(tool)) {
                throw new IllegalArgumentException("approvalRequiredTools names '" + tool
                        + "', which is not in enabledTools " + enabledTools
                        + ": a tool must be enabled before it can require approval");
            }
        }
        // The folder this agent's project tools work in (code_search, code_read, shell_exec …): when none is set they use the
        // runtime's own root. A blank value is no value.
        workingFolder = workingFolder == null || workingFolder.isBlank() ? null : workingFolder.strip();
        sessionBusyPolicy = Objects.requireNonNullElse(sessionBusyPolicy, SessionBusyPolicy.REJECT);
        delegateStateAccess = Objects.requireNonNullElse(delegateStateAccess, DelegateStateAccess.OVERLAY);
        sessionTtl       = Objects.requireNonNullElse(sessionTtl, DEFAULT_SESSION_TTL);
        Objects.requireNonNull(executionTimeout, "executionTimeout must not be null");
        if (maxIterations < 1)   throw new IllegalArgumentException("maxIterations must be >= 1");
        if (maxTokensPerStep < 1) throw new IllegalArgumentException("maxTokensPerStep must be >= 1");
        if (executionTimeout.isNegative() || executionTimeout.isZero())
            throw new IllegalArgumentException("executionTimeout must be positive");
        if (sessionTtl.isNegative() || sessionTtl.isZero())
            throw new IllegalArgumentException("sessionTtl must be positive");
        if (retrieverId != null && !retrieverId.isBlank() && !plannerStrategy.startsWith("rag+")) {
            throw new IllegalArgumentException(
                    "retrieverId('" + retrieverId + "') is set but plannerStrategy('" + plannerStrategy
                    + "') is not a RAG-augmented strategy (expected a name starting with 'rag+', "
                    + "e.g. 'rag+react'). Either clear retrieverId or select a rag+... strategy.");
        }
    }

    /** Backward-compatible constructor — {@code workingFolder} defaults to {@code null} (the project tools use the runtime's root). */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy, String retrieverId, DelegateStateAccess delegateStateAccess,
            Duration sessionTtl, List<String> grantedScopes, List<String> visibleToScopes, List<String> requiredScopes,
            boolean requiresApproval, AsyncDelegation asyncDelegation, AsyncSupport asyncSupport,
            List<String> approvalRequiredTools) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations, executionTimeout,
                maxTokensPerStep, humanApprovalRequired, knowledgeBaseId, sessionBusyPolicy, retrieverId,
                delegateStateAccess, sessionTtl, grantedScopes, visibleToScopes, requiredScopes, requiresApproval,
                asyncDelegation, asyncSupport, approvalRequiredTools, null);
    }

    /** Backward-compatible constructor — {@code sessionBusyPolicy} defaults to {@link SessionBusyPolicy#REJECT}. */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                SessionBusyPolicy.REJECT, null, DelegateStateAccess.OVERLAY, DEFAULT_SESSION_TTL);
    }

    /** Backward-compatible constructor — {@code retrieverId} defaults to {@code null} (no RAG retriever selected). */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                sessionBusyPolicy, null, DelegateStateAccess.OVERLAY, DEFAULT_SESSION_TTL);
    }

    /** Backward-compatible constructor — {@code delegateStateAccess} defaults to {@link DelegateStateAccess#OVERLAY}. */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy, String retrieverId) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                sessionBusyPolicy, retrieverId, DelegateStateAccess.OVERLAY, DEFAULT_SESSION_TTL);
    }

    /** Backward-compatible constructor — {@code sessionTtl} defaults to {@link #DEFAULT_SESSION_TTL}. */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy, String retrieverId,
            DelegateStateAccess delegateStateAccess) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                sessionBusyPolicy, retrieverId, delegateStateAccess, DEFAULT_SESSION_TTL);
    }

    /**
     * Backward-compatible constructor — the authorization scope lists (ADR-033 Fase 1)
     * all default to empty, i.e. no visibility restriction and no scopes required.
     */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy, String retrieverId,
            DelegateStateAccess delegateStateAccess, Duration sessionTtl) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                sessionBusyPolicy, retrieverId, delegateStateAccess, sessionTtl,
                List.of(), List.of(), List.of());
    }

    /**
     * Backward-compatible constructor (ADR-033 Fase 7) — {@code requiresApproval} defaults
     * to {@code false}: an agent gates on human approval before it can be invoked via
     * delegation only when explicitly opted in, distinct from {@link #humanApprovalRequired}
     * (which instead gates that agent's own <em>outgoing</em> tool calls, ADR-0067 D6).
     */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy, String retrieverId,
            DelegateStateAccess delegateStateAccess, Duration sessionTtl,
            List<String> grantedScopes, List<String> visibleToScopes, List<String> requiredScopes) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                sessionBusyPolicy, retrieverId, delegateStateAccess, sessionTtl,
                grantedScopes, visibleToScopes, requiredScopes, false);
    }

    /**
     * The 17-component shape from before background delegation was added, kept for callers
     * that build an {@code ExecutionConfig} directly: no {@link AsyncDelegation} (off) and no
     * declared {@link AsyncSupport} (so {@link AsyncSupport#OPTIONAL}).
     */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy, String retrieverId,
            DelegateStateAccess delegateStateAccess, Duration sessionTtl,
            List<String> grantedScopes, List<String> visibleToScopes, List<String> requiredScopes,
            boolean requiresApproval) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                sessionBusyPolicy, retrieverId, delegateStateAccess, sessionTtl,
                grantedScopes, visibleToScopes, requiredScopes, requiresApproval, null, null);
    }

    /**
     * The 19-component shape from before {@code approvalRequiredTools} was added, kept for callers
     * that build an {@code ExecutionConfig} directly: no tool requires approval of its own.
     */
    public ExecutionConfig(
            String plannerStrategy, StrategyConfig strategyConfig, List<String> enabledTools,
            List<String> mcpServerIds, int maxIterations, Duration executionTimeout,
            int maxTokensPerStep, boolean humanApprovalRequired, String knowledgeBaseId,
            SessionBusyPolicy sessionBusyPolicy, String retrieverId,
            DelegateStateAccess delegateStateAccess, Duration sessionTtl,
            List<String> grantedScopes, List<String> visibleToScopes, List<String> requiredScopes,
            boolean requiresApproval, AsyncDelegation asyncDelegation, AsyncSupport asyncSupport) {
        this(plannerStrategy, strategyConfig, enabledTools, mcpServerIds, maxIterations,
                executionTimeout, maxTokensPerStep, humanApprovalRequired, knowledgeBaseId,
                sessionBusyPolicy, retrieverId, delegateStateAccess, sessionTtl,
                grantedScopes, visibleToScopes, requiredScopes, requiresApproval,
                asyncDelegation, asyncSupport, null);
    }

    public static ExecutionConfig defaults() {
        return new ExecutionConfig("react", null, List.of(), List.of(),
                10, Duration.ofMinutes(5), 4096, false, null, SessionBusyPolicy.REJECT, null,
                DelegateStateAccess.OVERLAY, DEFAULT_SESSION_TTL,
                List.of(), List.of(), List.of(), false);
    }
}
