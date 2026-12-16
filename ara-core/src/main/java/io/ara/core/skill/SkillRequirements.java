package io.ara.core.skill;

import java.util.List;
import java.util.Objects;

/**
 * What a skill needs from the agent that uses it: tools, MCP servers, authorization scopes.
 *
 * <p><b>A declaration, never a grant.</b> Assigning a skill to an agent adds none of these: the
 * agent must already have them in its own configuration ({@code enabledTools}, {@code mcpServerIds},
 * {@code grantedScopes}), and an agent that lacks one is reported when it is registered. A skill
 * imported from elsewhere that brought a shell with it would be a privilege escalation dressed as
 * documentation; what an agent may do is decided by whoever defines the agent, in one place.
 *
 * <p>Immutable.
 */
public record SkillRequirements(List<String> tools, List<String> mcpServers, List<String> scopes) {

    /** A skill that needs nothing beyond the model reading it. */
    public static final SkillRequirements NONE = new SkillRequirements(List.of(), List.of(), List.of());

    public SkillRequirements {
        tools = List.copyOf(Objects.requireNonNullElse(tools, List.of()));
        mcpServers = List.copyOf(Objects.requireNonNullElse(mcpServers, List.of()));
        scopes = List.copyOf(Objects.requireNonNullElse(scopes, List.of()));
    }
}
