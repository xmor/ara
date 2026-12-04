package io.ara.runtime.agent;

import io.ara.core.agent.AgentTask;
import io.ara.core.hitl.ApprovalRequest;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolCallNormalizer;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.core.tool.ToolSpec;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The registry an agent's strategy dispatches through for one run: it executes only the tools
 * this agent may use in this run, and refuses any other id with a failed {@link ToolResult} the
 * model can read and correct.
 *
 * <p><b>The rule.</b> An agent may execute a tool if and only if the tool is in
 * {@code resolveEnabled(enabledTools, task)} — the very call that builds the catalog the model is
 * shown. One definition for "what the model sees" and "what the model may run", so the two cannot
 * drift apart: whatever the registries underneath add to the catalog (delegation and background
 * task tools, {@code view_media}, MCP tools) or filter out of it (tools the caller's scopes do not
 * grant) is exactly what becomes callable.
 *
 * <p><b>Why it is needed.</b> {@code enabledTools} used to shape only the catalog. Dispatch went
 * to the whole registry by id, and with a registry shared by every agent, a model that wrote the
 * name of a tool it was never given — by mistake, or because a document or a mail it read told it
 * to — ran that tool. Delegation tools ran even when the agent had not enabled delegation, and an
 * MCP tool ran whenever its server was attached, whatever the agent had enabled.
 *
 * <p><b>Why here.</b> {@code AgentInstance} is the one place every strategy receives its tools
 * from, whichever way the agent was built: through the runtime, by hand with a registry of its
 * own, with or without MCP servers. {@code enabledTools} is the agent's own configuration, so the
 * agent enforces it. Considered and discarded:
 * <ul>
 *   <li>a check inside each strategy, at its dispatch call: it needs the resolved list threaded
 *       into {@code ReActSupport.DispatchContext}, a public record, and leaves any custom strategy
 *       that builds its own context unchecked;</li>
 *   <li>a layer in the runtime's per-agent tool chain: it never sees the MCP tools, which the
 *       session wiring adds on top of that chain, nor agents built by hand.</li>
 * </ul>
 *
 * <p>The allowed set is resolved once, when the registry is built for a run, not at every call:
 * one resolution per run instead of one per tool call, and the same answer the strategy got when
 * it resolved its catalog at the start of the same run.
 *
 * <p>Thread-safe: immutable after construction; every call is forwarded to {@code inner}, whose
 * own contract applies.
 */
final class EnabledToolsRegistry implements ToolRegistry {

    private final ToolRegistry inner;
    private final Set<String> allowed;

    /**
     * @param inner        the registry the run would otherwise dispatch through
     * @param enabledTools the agent's {@code enabledTools}
     * @param task         the run's task, whose caller decides which tools the scopes grant
     */
    EnabledToolsRegistry(ToolRegistry inner, List<String> enabledTools, AgentTask task) {
        this.inner = Objects.requireNonNull(inner, "inner must not be null");
        this.allowed = inner.resolveEnabled(enabledTools, task).stream()
                .map(AraTool::toolId)
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Whether {@code toolId} may run: as written, or without a namespace prefix. Some models
     * prefix a name ({@code functions.delegate_task} for {@code delegate_task}) and the registries
     * underneath strip the prefix before dispatching, so the bare form must match; the form as
     * written must match too, for a tool whose own name has a dot in it and a caller that passes
     * the id through unchanged.
     */
    private boolean isAllowed(String toolId) {
        return toolId != null
                && (allowed.contains(toolId) || allowed.contains(ToolCallNormalizer.stripNamespace(toolId)));
    }

    private static ToolResult refused(String toolId) {
        return ToolResult.failure(toolId, "Tool '" + toolId + "' is not available to this agent. "
                + "Use only the tools listed in your instructions.");
    }

    @Override
    public ToolResult execute(String toolId, String argumentJson) {
        return isAllowed(toolId) ? inner.execute(toolId, argumentJson) : refused(toolId);
    }

    @Override
    public ToolResult execute(String toolId, String argumentJson, AgentTask task) {
        return isAllowed(toolId) ? inner.execute(toolId, argumentJson, task) : refused(toolId);
    }

    /**
     * Empty for a tool that may not run: asking a human to approve a call that will be refused
     * anyway would spend their attention, or suspend the whole run, on nothing.
     */
    @Override
    public Optional<ApprovalRequest> approvalRequestFor(String toolId, String argumentJson, AgentTask task) {
        return isAllowed(toolId) ? inner.approvalRequestFor(toolId, argumentJson, task) : Optional.empty();
    }

    @Override
    public List<AraTool> resolveEnabled(List<String> enabledToolIds) {
        return inner.resolveEnabled(enabledToolIds);
    }

    @Override
    public List<AraTool> resolveEnabled(List<String> enabledToolIds, AgentTask task) {
        return inner.resolveEnabled(enabledToolIds, task);
    }

    @Override
    public List<AraTool> all() {
        return inner.all();
    }

    @Override
    public Optional<AraTool> findById(String toolId) {
        return inner.findById(toolId);
    }

    @Override
    public Optional<ToolSpec> specFor(String toolId) {
        return inner.specFor(toolId);
    }

    @Override
    public Runnable wrapForPropagation(Runnable task) {
        return inner.wrapForPropagation(task);
    }
}
