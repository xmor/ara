package io.ara.core.agent;

import io.ara.core.tool.AraTool;
import io.ara.core.tool.ToolResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code tools}: the tools an agent has because its contract brings them. */
class AgentContractToolsTest {

    private static AraTool tool(String id) {
        return new AraTool() {
            @Override public String toolId() { return id; }
            @Override public String description() { return id; }
            @Override public String argumentSchema() { return "{}"; }
            @Override public ToolResult execute(String argumentJson) { return ToolResult.success(id, "ok"); }
        };
    }

    @Test
    void theBuilder_keepsTheToolsInOrder() {
        AraTool load = tool("use_skill");
        AraTool read = tool("read_skill_resource");

        AgentContract contract = AgentContract.builder().addTool(load).addTool(read).build();

        assertEquals(List.of(load, read), contract.tools());
    }

    @Test
    void toolsAlone_leaveTheContractEmpty_soTheAgentIsNotWrapped() {
        AgentContract contract = AgentContract.builder().addTool(tool("use_skill")).build();

        assertTrue(contract.isEmpty(), "tools are added to the registry, there is nothing to enforce around a call");
    }

    @Test
    void twoToolsWithOneId_areRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> AgentContract.builder().addTool(tool("use_skill")).addTool(tool("use_skill")).build());
    }

    @Test
    void theOlderConstructors_andEmpty_haveNoTool() {
        assertEquals(List.of(), AgentContract.empty().tools());
        assertEquals(List.of(), new AgentContract(List.of(), List.of(), List.of(), List.of(), null, null, 1).tools());
        assertEquals(List.of(), new AgentContract(List.of(), List.of(), List.of(), List.of(), null, null, 0, null).tools());
    }
}
