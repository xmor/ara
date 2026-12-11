package io.ara.runtime.llm;

import io.ara.core.llm.LlmCallContext;
import io.ara.core.llm.LlmClient;
import io.ara.core.llm.LlmCompletion;
import io.ara.core.llm.LlmException;
import io.ara.core.llm.LlmMessage;
import io.ara.core.llm.LlmProfile;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Flow;

/**
 * Makes a fallback model receive the options of its own {@link LlmProfile} instead of the
 * primary's. Immutable; thread-safe.
 *
 * <h2>The problem</h2>
 * <p>A strategy builds one {@link LlmCallContext} per call, from {@code AgentConfig}, whose
 * accessors read the <em>primary</em> profile. {@code FailoverLlmClient} and {@code
 * RoundRobinLlmClient} hand that same context to every client they hold. So before this class a
 * fallback never saw its own profile: it got the temperature, reasoning options and extra request
 * fields written for another model. Depending on that model, the call was rejected (Anthropic
 * refuses a reasoning effort, OpenAI an unknown field), and because a rejected request does not
 * fail over, the chain stopped on the very candidate that was meant to rescue it; or the options
 * were applied with a meaning nobody chose for that model; or ignored. No error said any of this.
 *
 * <h2>The approach</h2>
 * <p>Where a chain is assembled, each client still sits next to its profile, so that is where the
 * pairing is kept: {@link #bindToProfiles} wraps every candidate after the first in this
 * decorator, which rewrites the profile's options in the context on the way through. The primary
 * is left unwrapped, since the context already carries its options, so an agent with one model, or
 * a chain served by its primary, has exactly the object graph and the requests it had before.
 *
 * <p><b>What is rewritten:</b> temperature, top-p, the three reasoning options and the extra
 * request fields. A value the caller changed for this call is the caller's and is kept: the rule
 * is that a context value still equal to the primary's came from the profile and is replaced,
 * one that differs was set on purpose (for instance with {@code withReasoningEffort}). The
 * per-call temperature override needs no such care, since it lives in a field of its own. The
 * one ambiguity, a caller who sets exactly the primary's value, resolves to the fallback's own:
 * the conservative side, since that is the value written for the model being called.
 *
 * <p><b>What is not:</b> {@code nativeJsonSchema}, because it also decides whether the schema is
 * written into the system prompt, and the prompt is built once for the whole chain. Taking the
 * fallback's value could send a request with the schema in neither the prompt nor the call.
 * Keeping the primary's means a fallback that cannot honour it fails the call with an explicit
 * error, which is the honest outcome. Nor the output-token cap, which is the agent's, not a
 * profile's.
 *
 * <h2>Alternatives discarded</h2>
 * <ul>
 *   <li><b>Pass a list of contexts to the failover client.</b> It would change the composite's
 *       contract and every place that builds one, to serve a concern a decorator keeps local.</li>
 *   <li><b>Strip the options when calling a fallback.</b> Simpler, but it throws away what the
 *       fallback's own profile says, which is the configuration the user actually wrote for it.</li>
 *   <li><b>Let the context hold every profile and the adapter pick.</b> The adapter would need to
 *       know its position in a chain it is not supposed to see.</li>
 * </ul>
 */
public final class ProfileBoundLlmClient extends DelegatingLlmClient {

    private final LlmProfile primary;
    private final LlmProfile own;

    private ProfileBoundLlmClient(LlmClient delegate, LlmProfile primary, LlmProfile own) {
        super(delegate);
        this.primary = Objects.requireNonNull(primary, "primary must not be null");
        this.own = Objects.requireNonNull(own, "own must not be null");
    }

    /**
     * {@code clients} with every element after the first bound to the profile at the same index.
     * The first profile is the primary, whose options the call context already carries.
     *
     * @param clients  the chain's clients, in the order of {@code profiles}
     * @param profiles the agent's profiles, primary first ({@code LlmConfig.allProfiles()})
     * @throws IllegalArgumentException if the two lists differ in size
     */
    public static List<LlmClient> bindToProfiles(List<LlmClient> clients, List<LlmProfile> profiles) {
        if (clients.size() != profiles.size()) {
            throw new IllegalArgumentException("one profile per client expected: " + clients.size()
                    + " clients, " + profiles.size() + " profiles");
        }
        List<LlmClient> bound = new ArrayList<>(clients.size());
        for (int i = 0; i < clients.size(); i++) {
            bound.add(i == 0 ? clients.get(i) : bind(clients.get(i), profiles.get(0), profiles.get(i)));
        }
        return List.copyOf(bound);
    }

    /**
     * {@code client} bound to {@code own}, for a chain whose context carries {@code primary}'s
     * options. For a composite that picks one candidate per call (round robin) rather than
     * holding the whole list.
     */
    public static LlmClient bind(LlmClient client, LlmProfile primary, LlmProfile own) {
        return new ProfileBoundLlmClient(client, primary, own);
    }

    @Override
    public LlmCompletion complete(List<LlmMessage> messages, LlmCallContext context) throws LlmException {
        return delegate.complete(messages, forThisModel(context));
    }

    @Override
    public Flow.Publisher<String> stream(List<LlmMessage> messages, LlmCallContext context) {
        return delegate.stream(messages, forThisModel(context));
    }

    /** {@code context} with the primary's profile options replaced by this model's own. */
    private LlmCallContext forThisModel(LlmCallContext context) {
        if (context == null) {
            return null;   // deprecated call paths that hand no context carry no options either
        }
        return context.toBuilder()
                .temperature(ownUnlessSetForThisCall(context.baseTemperature(), primary.temperature(), own.temperature()))
                .topP(ownUnlessSetForThisCall(context.topP(), primary.topP(), own.topP()))
                .reasoningEffort(ownUnlessSetForThisCall(
                        context.reasoningEffort(), primary.reasoningEffort(), own.reasoningEffort()))
                .thinkingBudgetTokens(ownUnlessSetForThisCall(
                        context.thinkingBudgetTokens(), primary.thinkingBudgetTokens(), own.thinkingBudgetTokens()))
                .returnReasoning(ownUnlessSetForThisCall(
                        context.returnReasoning(), primary.returnReasoning(), own.returnReasoning()))
                .requestParameters(ownUnlessSetForThisCall(
                        context.requestParameters(), primary.requestParameters(), own.requestParameters()))
                .build();
    }

    /** This model's value, unless the context's differs from the primary's: then it was set for this call. */
    private static <T> T ownUnlessSetForThisCall(T inContext, T primarys, T owns) {
        return Objects.equals(inContext, primarys) ? owns : inContext;
    }

    @Override
    public String toString() {
        return "ProfileBound[" + own.transportId() + "](" + delegate + ")";
    }
}
