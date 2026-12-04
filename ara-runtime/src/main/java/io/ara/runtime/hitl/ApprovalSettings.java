package io.ara.runtime.hitl;

import io.ara.core.agent.AgentConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * Which of an agent's own settings ask for a human's approval, so whoever builds the agent can
 * refuse it when no human can be asked — the rule being that an action that requires a human never
 * runs without one.
 *
 * <p>Three settings ask for it. Two concern the agent's own tool calls:
 * {@code humanApprovalRequired} (every call) and {@code approvalRequiredTools} (the calls to those
 * tools). The third, {@code requiresApproval}, concerns being delegated to: another agent's
 * request to this one needs approval first. They used to be ignored, silently, by a runtime with
 * no approval gate.
 *
 * <p>The two groups are kept apart because they are enforced in different places. Tool calls are
 * gated by the agent's own tool chain, which an agent built by hand does not have; being
 * delegated to is gated by the message bus of whichever runtime the agent is registered with.
 *
 * <p>Stateless; thread-safe.
 */
public final class ApprovalSettings {

    private ApprovalSettings() {}

    /** The settings that ask for approval of the agent's own tool calls, one phrase each. */
    public static List<String> forToolCalls(AgentConfig config) {
        List<String> settings = new ArrayList<>();
        if (config.humanApprovalRequired()) {
            settings.add("humanApprovalRequired");
        }
        if (!config.approvalRequiredTools().isEmpty()) {
            settings.add("approvalRequiredTools " + config.approvalRequiredTools());
        }
        return settings;
    }

    /** Every setting that asks for approval: those of {@link #forToolCalls} and {@code requiresApproval}. */
    public static List<String> all(AgentConfig config) {
        List<String> settings = forToolCalls(config);
        if (config.requiresApproval()) {
            settings.add("requiresApproval");
        }
        return settings;
    }
}
