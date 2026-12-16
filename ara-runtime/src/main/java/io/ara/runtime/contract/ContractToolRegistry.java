package io.ara.runtime.contract;

import io.ara.core.agent.AgentTask;
import io.ara.core.hitl.ApprovalRequest;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolCallNormalizer;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.core.tool.ToolSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link ToolRegistry} decorator that adds the tools an agent's contract brings
 * ({@code AgentContract.tools()}) to the registry the agent is built with.
 *
 * <p><b>Present without being listed.</b> Unlike {@code view_media}, which an agent gets only when
 * its {@code enabledTools} names it, a contract tool is in every resolution: the contract exists for
 * this one agent, so whoever wrote the contract already chose it. The agent's run registry executes
 * exactly what {@code resolveEnabled} returns, so these tools become callable and nothing else does.
 *
 * <p><b>Under the policies, not above them.</b> The agent factory wraps the per-agent registry
 * with this before the session wiring adds MCP tools and the policy chain (approval, scopes,
 * tracing), so a contract tool listed in {@code approvalRequiredTools} asks a human, one whose
 * {@code requiredScopes} the caller lacks is hidden, and every call is a span — the same rules as
 * any other tool.
 *
 * <p><b>An id the inner registry already resolves is refused at construction.</b> Two tools with
 * one name would leave the model unable to say which it means, and the registry to pick one
 * silently. Failing when the agent is built names the clash before any run.
 *
 * <p>Thread-safe: immutable after construction apart from the wrapped registry's own contract; the
 * tools themselves must be thread-safe, as every registered tool must.
 */
public final class ContractToolRegistry implements ToolRegistry {

    private final ToolRegistry inner;
    private final Map<String, AraTool> tools;
    /** The contract tools in the contract's order, appended to every resolution. */
    private final List<AraTool> ordered;

    /**
     * @param inner the agent's registry before the contract tools are added
     * @param tools the contract's tools
     * @throws IllegalArgumentException if two tools share an id, or a tool's id is one {@code inner}
     *                                  already resolves
     */
    public ContractToolRegistry(ToolRegistry inner, List<AraTool> tools) {
        this.inner = Objects.requireNonNull(inner, "inner must not be null");
        Map<String, AraTool> byId = new LinkedHashMap<>();
        for (AraTool tool : Objects.requireNonNull(tools, "tools must not be null")) {
            if (inner.findById(tool.toolId()).isPresent()) {
                throw new IllegalArgumentException("contract tool '" + tool.toolId()
                        + "' has the id of a tool the runtime already provides; rename one of them");
            }
            if (byId.put(tool.toolId(), tool) != null) {
                throw new IllegalArgumentException("two contract tools have the id '" + tool.toolId() + "'");
            }
        }
        this.tools = Map.copyOf(byId);
        this.ordered = List.copyOf(byId.values());
    }

    /**
     * {@code inner} wrapped with {@code tools}, or {@code inner} itself when there are none, so an
     * agent with no contract tools runs on exactly the registry it ran on before they existed.
     */
    public static ToolRegistry wrap(ToolRegistry inner, List<AraTool> tools) {
        return tools.isEmpty() ? inner : new ContractToolRegistry(inner, tools);
    }

    @Override
    public List<AraTool> resolveEnabled(List<String> enabledToolIds) {
        return withContractTools(inner.resolveEnabled(enabledToolIds));
    }

    @Override
    public List<AraTool> resolveEnabled(List<String> enabledToolIds, AgentTask task) {
        return withContractTools(inner.resolveEnabled(enabledToolIds, task));
    }

    @Override
    public List<AraTool> all() {
        return withContractTools(inner.all());
    }

    private List<AraTool> withContractTools(List<AraTool> resolved) {
        List<AraTool> all = new ArrayList<>(resolved);
        all.addAll(ordered);
        return List.copyOf(all);
    }

    @Override
    public Optional<AraTool> findById(String toolId) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        AraTool tool = tools.get(id);
        return tool != null ? Optional.of(tool) : inner.findById(id);
    }

    /** Empty for a contract tool: it carries no risk classification of its own. */
    @Override
    public Optional<ToolSpec> specFor(String toolId) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        return tools.containsKey(id) ? Optional.empty() : inner.specFor(id);
    }

    /**
     * Empty for a contract tool, forwarded otherwise. The approval policy above this registry still
     * gates a contract tool the agent lists in {@code approvalRequiredTools}; only the wrapped
     * registry's own gating, which cannot know these tools, is skipped for them.
     */
    @Override
    public Optional<ApprovalRequest> approvalRequestFor(String toolId, String argumentJson, AgentTask task) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        return tools.containsKey(id) ? Optional.empty() : inner.approvalRequestFor(id, argumentJson, task);
    }

    @Override
    public ToolResult execute(String toolId, String argumentJson) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        AraTool tool = tools.get(id);
        return tool != null ? tool.execute(ToolCallNormalizer.normalizeArgs(argumentJson)) : inner.execute(id, argumentJson);
    }

    @Override
    public ToolResult execute(String toolId, String argumentJson, AgentTask task) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        AraTool tool = tools.get(id);
        return tool != null
                ? tool.execute(ToolCallNormalizer.normalizeArgs(argumentJson), task)
                : inner.execute(id, argumentJson, task);
    }

    @Override
    public Runnable wrapForPropagation(Runnable task) {
        return inner.wrapForPropagation(task);
    }
}
