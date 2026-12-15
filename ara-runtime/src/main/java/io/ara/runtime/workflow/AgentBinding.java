package io.ara.runtime.workflow;

import io.ara.core.agent.AgentTask;
import io.ara.core.agent.AraAgent;
import io.ara.core.media.MediaRef;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * An {@link AraAgent} wired as a {@link WorkflowNode} (ADR-052 D2's "agent-shaped node"):
 * the node executes the agent and its {@link io.ara.core.agent.AgentResponse} becomes the
 * node's outcome, so token usage and cost flow into the journal instead of being lost in a
 * plain {@code Function<String,String>} body.
 *
 * <p>D1 kept {@link WorkflowNode#body()} deliberately opaque — a plain function, not an
 * agent — because the scheduler's activation rule was all it had to prove. This is the
 * increment that gives a node a real agent to run, without teaching the scheduler any node
 * kind: {@link WorkflowNode#run(String)} is the single execution path, and it branches on
 * this binding (the node knows its own shape) rather than the scheduler branching on it
 * (ADR-054 D7's FF-6: no {@code case}/{@code instanceof} on node type inside the scheduler).
 *
 * @param agent      the agent to execute for this node; never {@code null}
 * @param taskShaper how the node's composed input becomes the agent's {@link AgentTask} —
 *                   e.g. to carry {@code RunContext}, attachments or a session id. {@code
 *                   null} means the plain {@code AgentTask.of(input)}, the same default a
 *                   caller who has no per-run context to thread through wants.
 * @param mediaShaper as {@code taskShaper}, but taking the run's media with the input
 *                    (bind with {@link #of(AraAgent, MediaTaskShaper)}): a blank input
 *                    with a document attached becomes a legal task. Exactly one of the
 *                    two shapers is set.
 */
public record AgentBinding(AraAgent agent, Function<String, AgentTask> taskShaper, MediaTaskShaper mediaShaper) {

    public AgentBinding {
        Objects.requireNonNull(agent, "agent must not be null");
        if (taskShaper != null && mediaShaper != null) {
            throw new IllegalArgumentException("one shaper per binding: taskShaper or mediaShaper, not both");
        }
    }

    /** The task this node hands the agent for {@code input}. */
    public AgentTask taskFor(String input) {
        if (taskShaper != null) return taskShaper.apply(input);
        if (mediaShaper != null) return mediaShaper.shape(input, List.of());
        return AgentTask.of(input);
    }

    /** Binds {@code shaper} so {@link #taskFor(String, List)} hands it the media instead of adding them to a built task. */
    public static AgentBinding of(AraAgent agent, MediaTaskShaper shaper) {
        return new AgentBinding(agent, null, shaper);
    }

    /**
     * The task this node hands the agent for {@code input} and the run's {@code media}. Without a shaper the media goes in
     * with the input, in one step: a task refuses a blank input as soon as it is built unless it already carries media, so
     * adding it afterwards failed a run sent with a document and no text. A shaper takes the media too and builds its own task
     * from both, so a shaper that wants a blank input with a document attached works ({@link #taskFor(String)} keeps the
     * binary signature for shapers that ignore media).
     */
    public AgentTask taskFor(String input, List<MediaRef> media) {
        if (taskShaper != null) return taskShaper.apply(input).withMedia(media);
        if (mediaShaper != null) return mediaShaper.shape(input, media);
        return AgentTask.of(input, media);
    }

    /**
     * The shaper of a node that declares {@code readsRequestMedia}: input and the run's media together, so a blank
     * input with a document attached reaches the agent (a task built text-first would refuse it before any wither runs).
     */
    @FunctionalInterface
    public interface MediaTaskShaper {
        AgentTask shape(String input, List<MediaRef> media);
    }
}
