package io.ara.runtime.media;

import io.ara.core.agent.AgentTask;
import io.ara.core.hitl.ApprovalRequest;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolCallNormalizer;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.core.tool.ToolSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * {@link ToolRegistry} decorator that adds {@link ViewMediaTool} and {@link ZoomRegionTool} to an agent whose
 * runtime has a media store and that lists them among its enabled tools. Both are media tools in the same
 * sense: read-only on what the session has seen, no filesystem, no network.
 *
 * <p>Two conditions, both deliberate. The runtime only wraps a registry with this when it has a
 * store (without one there is no media to show, and {@code MediaAccess} is absent). And the tools are
 * added only when they are listed — never implicitly — so an agent that
 * existed before media in tool results sees the same tool catalog, and therefore the same prompt,
 * as it did. It sits beside {@code DelegatingToolRegistry} rather than inside it because that one
 * is about delegation: reusing its opt-in ({@code delegate_task} listed) would tie two unrelated
 * choices together.
 *
 * <p>Thread-safety: immutable apart from the wrapped registry's own contract.
 */
public final class MediaToolRegistry implements ToolRegistry {

    private final ToolRegistry inner;
    private final AraTool viewMedia = new ViewMediaTool();
    private final AraTool zoomRegion = new ZoomRegionTool();

    public MediaToolRegistry(ToolRegistry inner) {
        this.inner = Objects.requireNonNull(inner, "inner must not be null");
    }

    @Override
    public List<AraTool> resolveEnabled(List<String> enabledToolIds) {
        return withMediaTools(enabledToolIds, inner.resolveEnabled(enabledToolIds));
    }

    @Override
    public List<AraTool> resolveEnabled(List<String> enabledToolIds, AgentTask task) {
        return withMediaTools(enabledToolIds, inner.resolveEnabled(enabledToolIds, task));
    }

    private List<AraTool> withMediaTools(List<String> enabledToolIds, List<AraTool> resolved) {
        List<AraTool> tools = resolved;
        for (AraTool tool : List.of(viewMedia, zoomRegion)) {
            boolean listed = enabledToolIds.contains(tool.toolId());
            boolean present = tools.stream().anyMatch(t -> tool.toolId().equals(t.toolId()));
            if (listed && !present) {
                tools = tools.isEmpty() ? List.of(tool) : withCopied(tools, tool);
            }
        }
        return tools;
    }

    private static List<AraTool> withCopied(List<AraTool> resolved, AraTool tool) {
        List<AraTool> tools = new ArrayList<>(resolved);
        tools.add(tool);
        return List.copyOf(tools);
    }

    @Override
    public List<AraTool> all() {
        List<AraTool> tools = new ArrayList<>(inner.all());
        for (AraTool tool : List.of(viewMedia, zoomRegion)) {
            if (tools.stream().noneMatch(t -> tool.toolId().equals(t.toolId()))) {
                tools.add(tool);
            }
        }
        return List.copyOf(tools);
    }

    @Override
    public Optional<AraTool> findById(String toolId) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        if (ViewMediaTool.TOOL_ID.equals(id)) {
            return Optional.of(viewMedia);
        }
        return ZoomRegionTool.TOOL_ID.equals(id) ? Optional.of(zoomRegion) : inner.findById(id);
    }

    @Override
    public Optional<ToolSpec> specFor(String toolId) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        return isMediaTool(id) ? Optional.empty() : inner.specFor(id);
    }

    @Override
    public Optional<ApprovalRequest> approvalRequestFor(String toolId, String argumentJson, AgentTask task) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        return isMediaTool(id) ? Optional.empty() : inner.approvalRequestFor(id, argumentJson, task);
    }

    @Override
    public ToolResult execute(String toolId, String argumentJson) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        AraTool mediaTool = mediaToolOf(id);
        return mediaTool != null
                ? mediaTool.execute(ToolCallNormalizer.normalizeArgs(argumentJson))
                : inner.execute(id, argumentJson);
    }

    @Override
    public ToolResult execute(String toolId, String argumentJson, AgentTask task) {
        String id = ToolCallNormalizer.stripNamespace(toolId);
        AraTool mediaTool = mediaToolOf(id);
        return mediaTool != null
                ? mediaTool.execute(ToolCallNormalizer.normalizeArgs(argumentJson), task)
                : inner.execute(id, argumentJson, task);
    }

    private AraTool mediaToolOf(String id) {
        if (ViewMediaTool.TOOL_ID.equals(id)) {
            return viewMedia;
        }
        return ZoomRegionTool.TOOL_ID.equals(id) ? zoomRegion : null;
    }

    private boolean isMediaTool(String id) {
        return mediaToolOf(id) != null;
    }

    @Override
    public Runnable wrapForPropagation(Runnable task) {
        return inner.wrapForPropagation(task);
    }
}
