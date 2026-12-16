package io.ara.runtime.spec;

import io.ara.core.agent.AgentConfig;
import io.ara.core.llm.LlmProfile;
import io.ara.core.spec.AgentSpec;
import io.ara.runtime.AraRuntime;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Lists the names in a spec that the target runtime does not know — the mistakes that
 * {@code createAgent} would let through without a word.
 *
 * <p><b>Why this exists.</b> An agent defined in a file refers to tools and models by name,
 * and a misspelt name does not fail where one would expect:
 * <ul>
 *   <li>{@code ToolRegistry.resolveEnabled} silently skips an id it cannot resolve, so
 *       {@code "serach_documents"} produces an agent that simply has no search tool;</li>
 *   <li>an unregistered {@code transportId} falls back to the runtime's default client, so
 *       {@code "tpyo"} produces an agent that quietly runs on <em>another model</em>, with
 *       a different cost and quality.</li>
 * </ul>
 * For a file written by hand these are the likeliest typos, so the document loader offers
 * this check instead of leaving them to be found in production.
 *
 * <p><b>Why it is separate from {@code createAgent}.</b> Making {@code createAgent} strict
 * would change behaviour for every existing caller that builds configs in Java and relies on
 * the lenient lookup. That is a different decision; this check is opt-in.
 *
 * <p><b>MCP servers.</b> Each server the spec attaches is checked against the servers
 * registered on the runtime, and its tools count as known tools. The agent is given MCP tools
 * one by one, like any other, so a server attached with none of its tools enabled is reported
 * with the list of its tools: it is the likely state of a server just added to try it, and the
 * list is what the author needs to choose from. Reading a server's tools opens its shared
 * connection, as the agent's first session would, so this check does I/O when the spec has MCP
 * servers; a server that cannot be reached is reported, not thrown. The read waits as long as the
 * server's connector and tool listing do — the same wait the agent's first session would have.
 *
 * <p><b>Output validators.</b> Each name in {@code contract.outputValidators} is checked against
 * the processors registered on the runtime.
 *
 * <p><b>What it does not cover.</b> A wrong strategy name already fails loudly at the first
 * task ({@code ExecutionPlanner}). A tool hidden from an agent by an authorization scope still
 * counts as known: it exists, it is merely not visible to that caller. {@code skillRefs} are not
 * checked here: their form is already enforced by {@code AgentSpec}, and whether a skill exists is
 * a question for the skill catalog, which belongs to the application, not to the runtime.
 *
 * <p>Stateless; thread-safe.
 */
public final class AgentSpecCheck {

    private AgentSpecCheck() {}

    /**
     * The problems found, one readable sentence each; empty when every referenced tool, LLM
     * client and output validator is registered on {@code runtime}.
     */
    public static List<String> problems(AgentSpec spec, AraRuntime runtime) {
        return problems(spec, runtime, Set.of());
    }

    /**
     * As {@link #problems(AgentSpec, AraRuntime)}, with the ids of the tools the agent's contract brings
     * ({@code AgentContract.tools}) counted as registered. A tool the application builds for one agent — a
     * shell bound to that agent's skills, say — is not in the runtime's registry, yet the operator lists it
     * in {@code execution.tools} to turn it on, and it is there when the agent runs.
     *
     * @param contractTools the ids the agent's contract brings; empty when it brings none
     */
    public static List<String> problems(AgentSpec spec, AraRuntime runtime, Set<String> contractTools) {
        Objects.requireNonNull(spec, "spec must not be null");
        Objects.requireNonNull(runtime, "runtime must not be null");
        Objects.requireNonNull(contractTools, "contractTools must not be null");
        AgentConfig config = spec.config();
        List<String> problems = new ArrayList<>();
        List<String> enabledTools = config.execution().enabledTools();
        Set<String> mcpTools = checkMcpServers(config.execution().mcpServerIds(), enabledTools, runtime, problems);
        for (String tool : enabledTools) {
            if (!mcpTools.contains(tool) && !contractTools.contains(tool)
                    && runtime.toolRegistry().findById(tool).isEmpty()) {
                problems.add("tool '" + tool + "' (execution.tools) is not registered, so the agent would "
                        + "silently run without it");
            }
        }
        checkModel(config.llm().primary(), "llm.primary", runtime, problems);
        for (int index = 0; index < config.llm().fallbacks().size(); index++) {
            checkModel(config.llm().fallbacks().get(index), "llm.fallbacks[" + index + "]", runtime, problems);
        }
        checkOutputValidators(spec.outputValidators(), runtime, problems);
        return problems;
    }

    /**
     * Reports the validator names the runtime has no processor for. Building the agent would refuse
     * them too, but only when it is built: reported here, the name is fixed before the spec is saved.
     */
    private static void checkOutputValidators(List<String> names, AraRuntime runtime, List<String> problems) {
        for (String name : names) {
            if (!runtime.outputProcessors().containsKey(name)) {
                problems.add("output validator '" + name + "' (contract.outputValidators) is not registered on the "
                        + "runtime; registered: " + runtime.outputProcessors().keySet().stream().sorted().toList());
            }
        }
    }

    /**
     * Reports the attached MCP servers that are not registered, cannot be reached, or have none
     * of their tools enabled.
     *
     * @return the ids of the tools the reachable servers expose
     */
    private static Set<String> checkMcpServers(List<String> servers, List<String> enabledTools,
                                               AraRuntime runtime, List<String> problems) {
        Set<String> exposed = new HashSet<>();
        for (String server : servers) {
            Optional<List<String>> tools;
            try {
                tools = runtime.mcpToolIds(server);
            } catch (RuntimeException e) {
                problems.add("MCP server '" + server + "' (execution.mcpServers) could not be reached to list "
                        + "its tools: " + e.getMessage());
                continue;
            }
            if (tools.isEmpty()) {
                // Not necessarily a mistake: an id the runtime does not manage is left to the
                // deployment's own toolRegistryFactory, which this check cannot see into. The
                // message says so, rather than calling it wrong or staying silent about a typo.
                problems.add("MCP server '" + server + "' (execution.mcpServers) is not registered with "
                        + "mcpServer(...) on the runtime; unless the deployment's own tool registry serves it, "
                        + "the agent would silently run without its tools; registered: " + runtime.mcpServerIds());
                continue;
            }
            exposed.addAll(tools.get());
            if (tools.get().stream().noneMatch(enabledTools::contains)) {
                problems.add("MCP server '" + server + "' (execution.mcpServers) is attached but none of its "
                        + "tools is in execution.tools, so the agent cannot use it; its tools: " + tools.get());
            }
        }
        return exposed;
    }

    private static void checkModel(LlmProfile profile, String path, AraRuntime runtime, List<String> problems) {
        String model = profile.transportId();
        // A blank id means "use the runtime's default client" on purpose; only a name that was
        // written down and does not exist is a mistake.
        if (!model.isBlank() && !runtime.llmClients().containsKey(model)) {
            problems.add("model '" + model + "' (" + path + ".model) is not a registered LLM client, so the "
                    + "runtime would silently use its default client instead; registered: "
                    + runtime.llmClients().keySet().stream().sorted().toList());
        }
    }
}
