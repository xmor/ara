package io.ara.runtime.contract;

import io.ara.core.agent.AgentTask;
import io.ara.core.hitl.ApprovalRequest;
import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolRegistry;
import io.ara.core.tool.ToolResult;
import io.ara.core.tool.Reversibility;
import io.ara.core.tool.SideEffects;
import io.ara.core.tool.ToolSpec;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** The decorator that adds a contract's tools to an agent's registry, and forwards everything else. */
class ContractToolRegistryTest {

    private static AraTool tool(String id, AtomicReference<String> lastArgs) {
        return new AraTool() {
            @Override public String toolId() { return id; }
            @Override public String description() { return id; }
            @Override public String argumentSchema() { return "{}"; }
            @Override public ToolResult execute(String argumentJson) {
                lastArgs.set(argumentJson);
                return ToolResult.success(id, id + " ran");
            }
        };
    }

    private static AraTool tool(String id) {
        return tool(id, new AtomicReference<>());
    }

    /** A runtime registry with one tool, {@code search}, which it resolves only when asked for it. */
    private static final class Inner implements ToolRegistry {
        final AraTool search = tool("search");

        @Override public List<AraTool> resolveEnabled(List<String> ids) {
            return ids.contains("search") ? List.of(search) : List.of();
        }
        @Override public List<AraTool> all() { return List.of(search); }
        @Override public Optional<AraTool> findById(String id) {
            return "search".equals(id) ? Optional.of(search) : Optional.empty();
        }
        @Override public Optional<ToolSpec> specFor(String id) {
            return Optional.of(ToolSpec.builtin(id, SideEffects.NONE, new Reversibility.Reversible()));
        }
        @Override public Optional<ApprovalRequest> approvalRequestFor(String id, String args, AgentTask task) {
            return Optional.of(ApprovalRequest.of("agent", id, args, Duration.ofMinutes(1)));
        }
        @Override public ToolResult execute(String id, String args) {
            return ToolResult.success(id, "inner " + id);
        }
        @Override public ToolResult execute(String id, String args, AgentTask task) {
            return ToolResult.success(id, "inner with task " + id);
        }
        @Override public Runnable wrapForPropagation(Runnable task) {
            return () -> { };
        }
    }

    @Test
    void withNoTools_theInnerRegistryIsUsedAsItIs() {
        Inner inner = new Inner();

        assertSame(inner, ContractToolRegistry.wrap(inner, List.of()));
    }

    @Test
    void contractTools_areInEveryResolution_withoutBeingListed() {
        AraTool load = tool("use_skill");
        ToolRegistry registry = ContractToolRegistry.wrap(new Inner(), List.of(load));

        assertEquals(List.of("use_skill"), ids(registry.resolveEnabled(List.of())));
        assertEquals(List.of("search", "use_skill"), ids(registry.resolveEnabled(List.of("search"))));
        assertEquals(List.of("search", "use_skill"), ids(registry.resolveEnabled(List.of("search"), AgentTask.of("t"))));
        assertEquals(List.of("search", "use_skill"), ids(registry.all()));
    }

    @Test
    void aContractTool_runsItself_andTheRestGoesToTheInnerRegistry() {
        AtomicReference<String> args = new AtomicReference<>();
        ToolRegistry registry = ContractToolRegistry.wrap(new Inner(), List.of(tool("use_skill", args)));

        assertEquals("use_skill ran", registry.execute("use_skill", "{\"name\":\"docx\"}").output());
        assertEquals("{\"name\":\"docx\"}", args.get());
        assertEquals("use_skill ran", registry.execute("functions.use_skill", "{}", AgentTask.of("t")).output(),
                "a namespaced name reaches the same tool");
        assertEquals("inner search", registry.execute("search", "{}").output());
        assertEquals("inner with task search", registry.execute("search", "{}", AgentTask.of("t")).output());
    }

    @Test
    void lookups_answerForTheContractTools_andForwardTheRest() {
        AraTool load = tool("use_skill");
        Inner inner = new Inner();
        ToolRegistry registry = ContractToolRegistry.wrap(inner, List.of(load));

        assertSame(load, registry.findById("use_skill").orElseThrow());
        assertSame(inner.search, registry.findById("search").orElseThrow());
        assertEquals(Optional.empty(), registry.findById("other"));
        assertEquals(Optional.empty(), registry.specFor("use_skill"));
        assertTrue(registry.specFor("search").isPresent());
        assertEquals(Optional.empty(), registry.approvalRequestFor("use_skill", "{}", null));
        assertTrue(registry.approvalRequestFor("search", "{}", null).isPresent(),
                "the inner registry's own gating must still reach the policy above");
    }

    @Test
    void propagation_isTheInnerRegistrys() {
        Runnable task = () -> { };

        assertNotSame(task, ContractToolRegistry.wrap(new Inner(), List.of(tool("use_skill"))).wrapForPropagation(task));
    }

    @Test
    void aContractTool_withTheIdOfARuntimeTool_isRefused() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ContractToolRegistry.wrap(new Inner(), List.of(tool("search"))));

        assertTrue(error.getMessage().contains("search"), error.getMessage());
    }

    @Test
    void twoContractToolsWithOneId_areRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> new ContractToolRegistry(new Inner(), List.of(tool("use_skill"), tool("use_skill"))));
    }

    private static List<String> ids(List<AraTool> tools) {
        return tools.stream().map(AraTool::toolId).toList();
    }
}
