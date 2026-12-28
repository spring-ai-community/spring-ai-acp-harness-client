package org.springaicommunity.acp.harness.turn;

import java.time.Duration;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.permission.PendingPermissions;
import org.springaicommunity.acp.harness.session.DefaultAcpHarnessSession;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.publisher.Mono;

/**
 * Runs one prompt turn and publishes it as a {@link Flux} of {@link AcpHarnessEvent}.
 *
 * <p>
 * The contract this class exists to uphold: <strong>every turn emits exactly one terminal
 * event.</strong> Normal completion, an RPC error, a timeout, a dropped transport, or a
 * consumer that walks away — all five end with {@link AcpHarnessEvent.Completed} or
 * {@link AcpHarnessEvent.Failed} and nothing after it. Consumers switch over
 * {@code AcpHarnessEvent} without a default branch, so a turn that ended silently would
 * hang them.
 *
 * <p>
 * Streamed content and the turn's outcome arrive on two independent channels — the router
 * and the {@code prompt()} Mono respectively — and both feed the same {@link FluxSink},
 * which serializes them. The sink is the join point.
 *
 * <p>
 * A turn that ends early — the consumer walked away, or it timed out — is over for the
 * consumer at once, but not for the agent. ACP lets the agent keep sending updates after
 * {@code session/cancel}, provided it does so before it answers the prompt with
 * {@code cancelled}, and goose, OpenCode and Codex all do: a {@code usage_update} or
 * {@code session_info_update} a few milliseconds after the cancel. So such a turn keeps
 * the session until that answer arrives, dropping what comes meanwhile and answering the
 * agent's permission requests {@code cancelled}, and only then lets the next turn have
 * it. An agent that never answers is waited for {@link #CANCEL_GRACE} and no longer.
 */
public final class AcpHarnessTurn {

	/**
	 * How long a cancelled turn waits for the agent to answer its prompt before handing
	 * the session on anyway. Measured: goose 1.57, OpenCode 1.19 and codex-acp 2.5 all
	 * answer within 30 ms, so this bounds a misbehaving agent rather than a slow one.
	 */
	static final Duration CANCEL_GRACE = Duration.ofSeconds(5);

	private final Context context;

	private AcpHarnessTurn(Context context) {
		this.context = context;
	}

	public static AcpHarnessTurn on(Context context) {
		return new AcpHarnessTurn(context);
	}

	/** On a connection with nothing but the defaults of {@link Context#of}. */
	public static AcpHarnessTurn on(AcpAsyncClient client, SessionUpdateRouter router) {
		return on(Context.of(client, router));
	}

	/**
	 * What every turn on one connection shares.
	 *
	 * @param observations told what each turn does
	 * @param planTool recognises the tool calls that are the agent's plan
	 * @param subagents recognises the chunks to leave out of the answer
	 * @param permissions the connection's open permission requests, of which a turn that
	 * ends early withdraws its session's, as ACP requires
	 * @param cancelGrace how long to wait for a cancelled prompt's answer
	 */
	public record Context(AcpAsyncClient client, SessionUpdateRouter router, AcpHarnessObservations observations,
			PlanTool planTool, Subagents subagents, PendingPermissions permissions, Duration cancelGrace) {

		/** Observing nothing, recognising nothing, with no permission requests. */
		public static Context of(AcpAsyncClient client, SessionUpdateRouter router) {
			return new Context(client, router, AcpHarnessObservations.NONE, PlanTool.NONE, Subagents.NONE,
					new PendingPermissions(), CANCEL_GRACE);
		}

		public Context withObservations(AcpHarnessObservations observations) {
			return new Context(client, router, observations, planTool, subagents, permissions, cancelGrace);
		}

		public Context withPlanTool(PlanTool planTool) {
			return new Context(client, router, observations, planTool, subagents, permissions, cancelGrace);
		}

		public Context withSubagents(Subagents subagents) {
			return new Context(client, router, observations, planTool, subagents, permissions, cancelGrace);
		}

		public Context withPermissions(PendingPermissions permissions) {
			return new Context(client, router, observations, planTool, subagents, permissions, cancelGrace);
		}

		Context withCancelGrace(Duration cancelGrace) {
			return new Context(client, router, observations, planTool, subagents, permissions, cancelGrace);
		}

	}

	/**
	 * Reads the plan out of a tool call, for an agent that keeps its plan in a tool
	 * rather than sending ACP {@code plan} updates.
	 *
	 * @see org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime#planOf
	 */
	@FunctionalInterface
	public interface PlanTool {

		/** Recognises nothing: every tool call is reported as one. */
		PlanTool NONE = toolCall -> null;

		/**
		 * @return the whole plan the call carries, or null when it is not a plan
		 */
		@Nullable
		List<AcpSchema.PlanEntry> planOf(AcpSchema.ToolCall toolCall);

	}

	/**
	 * Recognises the message and thought chunks a subagent wrote on the parent session,
	 * which are not the agent's answer.
	 *
	 * @see org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime#writtenBySubagent
	 */
	@FunctionalInterface
	public interface Subagents {

		/** Recognises nothing: every chunk is the agent's own. */
		Subagents NONE = chunk -> false;

		boolean wrote(AcpSchema.SessionUpdate chunk);

	}

	/**
	 * Prompts {@code session} and streams the result.
	 *
	 * <p>
	 * Cold: nothing is sent until the returned Flux is subscribed, and each subscription
	 * would run its own turn. Callers acquire the session's turn permit before
	 * subscribing, once; the turn releases it ({@link DefaultAcpHarnessSession#endTurn})
	 * when the agent is done with the session. That is just before the terminal event for
	 * a turn the agent finished, and later than it for one that was cancelled or timed
	 * out — see the class description.
	 */
	public Flux<AcpHarnessEvent> prompt(DefaultAcpHarnessSession session, List<AcpSchema.ContentBlock> content,
			Duration timeout) {
		return prompt(session, content, timeout, null);
	}

	/**
	 * Same, with what an observation needs to say which turn this was.
	 *
	 * <p>
	 * The context is built by the caller rather than derived here because the only parts
	 * of it worth recording — the runtime's id, the model the negotiated tier settled on
	 * — are things a turn does not know and its client does.
	 */
	public Flux<AcpHarnessEvent> prompt(DefaultAcpHarnessSession session, List<AcpSchema.ContentBlock> content,
			Duration timeout, AcpHarnessObservations.@Nullable TurnContext observed) {
		return Flux.create(sink -> new RunningTurn(context, session, sink, context.observations()
			.turnStarted(observed == null
					? new AcpHarnessObservations.TurnContext("unknown", session.name(), null, false) : observed))
			.start(content, timeout), FluxSink.OverflowStrategy.BUFFER);
	}

}
