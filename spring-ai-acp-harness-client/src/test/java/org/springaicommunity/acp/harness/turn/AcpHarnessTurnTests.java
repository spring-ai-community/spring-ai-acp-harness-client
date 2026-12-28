package org.springaicommunity.acp.harness.turn;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.observation.AcpHarnessObservations;
import org.springaicommunity.acp.harness.permission.PendingPermissions;
import org.springaicommunity.acp.harness.session.AcpHarnessSession;
import org.springaicommunity.acp.harness.session.SessionRegistry;
import org.springaicommunity.acp.harness.turn.AcpHarnessTurn.PlanTool;

import com.agentclientprotocol.sdk.client.AcpAsyncClient;
import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The turn contract, exercised without a subprocess.
 *
 * <p>
 * Every test here asserts the same invariant from a different angle: a turn emits exactly
 * one terminal event and nothing after it. Consumers switch over {@code AcpHarnessEvent}
 * with no default branch, so a turn that ended silently would hang them, and a turn that
 * ended twice would emit after completion.
 */
class AcpHarnessTurnTests {

	private static final List<AcpSchema.ContentBlock> PROMPT = List.of(new AcpSchema.TextContent("hi"));

	private AcpAsyncClient client;

	private SessionUpdateRouter router;

	private AcpHarnessSession session;

	@BeforeEach
	void setUp() {
		client = mock(AcpAsyncClient.class);
		when(client.cancel(any())).thenReturn(Mono.empty());
		router = new SessionUpdateRouter();
		session = new SessionRegistry().resolve("s", name -> "sid-1");
	}

	private AcpHarnessTurn.Context context() {
		return AcpHarnessTurn.Context.of(client, router);
	}

	// --- a turn that ends early
	// -------------------------------------------------------------

	/**
	 * The consumer hears nothing more, but the session stays this turn's until the agent
	 * answers the cancelled prompt: ACP lets the agent send updates until then, and the
	 * next turn would receive them as its own.
	 */
	@Test
	void aCancelledTurnKeepsTheSessionUntilTheAgentAnswersThePrompt() throws InterruptedException {
		Sinks.One<AcpSchema.PromptResponse> agent = Sinks.one();
		when(client.prompt(any())).thenReturn(agent.asMono());
		assertThat(session.tryBeginTurn(Duration.ZERO)).isTrue();

		AcpHarnessTurn.on(client, router).prompt(session, PROMPT, Duration.ofSeconds(30)).subscribe().dispose();

		assertThat(session.tryBeginTurn(Duration.ZERO)).as("free while the agent winds down").isFalse();
		assertThat(router.activeTurns()).isOne();
		router.accept(new AcpSchema.SessionNotification("sid-1", chunk("after the cancel")));

		agent.tryEmitValue(new AcpSchema.PromptResponse(AcpSchema.StopReason.CANCELLED));

		assertThat(router.activeTurns()).isZero();
		assertThat(session.tryBeginTurn(Duration.ZERO)).isTrue();
	}

	@Test
	void aTimedOutTurnReportsAtOnceButKeepsTheSessionUntilTheAgentAnswers() throws InterruptedException {
		Sinks.One<AcpSchema.PromptResponse> agent = Sinks.one();
		AtomicBoolean cancelled = new AtomicBoolean();
		when(client.prompt(any())).thenReturn(agent.asMono());
		when(client.cancel(any())).thenReturn(Mono.fromRunnable(() -> cancelled.set(true)));
		assertThat(session.tryBeginTurn(Duration.ZERO)).isTrue();

		StepVerifier.create(AcpHarnessTurn.on(client, router).prompt(session, PROMPT, Duration.ofMillis(100)))
			.assertNext(event -> assertThat(event).isInstanceOf(AcpHarnessEvent.Failed.class))
			.verifyComplete();

		assertThat(cancelled).isTrue();
		assertThat(session.tryBeginTurn(Duration.ZERO)).isFalse();

		agent.tryEmitValue(new AcpSchema.PromptResponse(AcpSchema.StopReason.CANCELLED));

		assertThat(session.tryBeginTurn(Duration.ZERO)).isTrue();
	}

	@Test
	void anAgentThatNeverAnswersTheCancelIsGivenUpOnAfterTheGrace() throws InterruptedException {
		AtomicBoolean requestWithdrawn = new AtomicBoolean();
		when(client.prompt(any()))
			.thenReturn(Mono.<AcpSchema.PromptResponse>never().doOnCancel(() -> requestWithdrawn.set(true)));
		assertThat(session.tryBeginTurn(Duration.ZERO)).isTrue();

		AcpHarnessTurn.on(context().withCancelGrace(Duration.ofMillis(200)))
			.prompt(session, PROMPT, Duration.ofSeconds(30))
			.subscribe()
			.dispose();

		assertThat(session.tryBeginTurn(Duration.ofSeconds(5))).isTrue();
		assertThat(router.activeTurns()).isZero();
		// acp-core forgets the request, and tells the agent, only when it is cancelled.
		assertThat(requestWithdrawn).isTrue();
	}

	@Test
	void aTurnTheAgentFinishedHandsTheSessionOnBeforeItsTerminalEvent() throws InterruptedException {
		agentStreams(List.of(), AcpSchema.StopReason.END_TURN);
		assertThat(session.tryBeginTurn(Duration.ZERO)).isTrue();
		AtomicBoolean freeOnCompletion = new AtomicBoolean();

		AcpHarnessTurn.on(client, router).prompt(session, PROMPT, Duration.ofSeconds(5)).doOnComplete(() -> {
			try {
				freeOnCompletion.set(session.tryBeginTurn(Duration.ZERO));
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}).blockLast(Duration.ofSeconds(5));

		assertThat(freeOnCompletion).isTrue();
	}

	@Test
	void cancellingATurnWithdrawsItsPendingPermissionRequests() {
		PendingPermissions permissions = new PendingPermissions();
		CountDownLatch asked = new CountDownLatch(1);
		CountDownLatch never = new CountDownLatch(1);
		when(client.prompt(any())).thenReturn(Mono.never());
		Mono<AcpSchema.RequestPermissionResponse> question = permissions.decide("sid-1", () -> {
			asked.countDown();
			try {
				never.await();
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return null;
		}).cache();
		question.subscribe();

		var subscription = AcpHarnessTurn.on(context().withPermissions(permissions))
			.prompt(session, PROMPT, Duration.ofSeconds(30))
			.subscribe();
		await(asked);
		subscription.dispose();

		assertThat(question.block(Duration.ofSeconds(5)).outcome()).isInstanceOf(AcpSchema.PermissionCancelled.class);
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

	/** Lets a test drive the two channels independently, as a real agent does. */
	private void agentStreams(List<AcpSchema.SessionUpdate> updates, AcpSchema.StopReason stopReason) {
		when(client.prompt(any())).thenReturn(Mono.fromCallable(() -> {
			updates.forEach(u -> router.accept(new AcpSchema.SessionNotification("sid-1", u)));
			return new AcpSchema.PromptResponse(stopReason);
		}));
	}

	@Test
	void streamsContentThenExactlyOneTerminalEvent() {
		agentStreams(List.of(chunk("one"), chunk("two")), AcpSchema.StopReason.END_TURN);

		List<AcpHarnessEvent> events = AcpHarnessTurn.on(client, router)
			.prompt(session, PROMPT, Duration.ofSeconds(5))
			.collectList()
			.block(Duration.ofSeconds(5));

		assertThat(events).containsExactly(new AcpHarnessEvent.Text("one"), new AcpHarnessEvent.Text("two"),
				new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
		assertThat(events.stream().filter(AcpHarnessEvent::terminal)).hasSize(1);
	}

	@Test
	void anRpcErrorBecomesFailedRatherThanAnEmptyStream() {
		when(client.prompt(any())).thenReturn(Mono.error(new IllegalStateException("agent exploded")));

		StepVerifier.create(AcpHarnessTurn.on(client, router).prompt(session, PROMPT, Duration.ofSeconds(5)))
			.assertNext(event -> assertThat(event).isInstanceOfSatisfying(AcpHarnessEvent.Failed.class,
					f -> assertThat(f.cause()).hasMessage("agent exploded")))
			.verifyComplete();
	}

	@Test
	void aTimeoutStillProducesATerminalEvent() {
		when(client.prompt(any())).thenReturn(Mono.never());

		StepVerifier.create(AcpHarnessTurn.on(client, router).prompt(session, PROMPT, Duration.ofMillis(100)))
			.assertNext(event -> assertThat(event).isInstanceOf(AcpHarnessEvent.Failed.class))
			.verifyComplete();
	}

	@Test
	void cancellingTheStreamCancelsTheTurnOnTheAgent() {
		AtomicBoolean cancelled = new AtomicBoolean();
		when(client.prompt(any())).thenReturn(Mono.never());
		when(client.cancel(any())).thenReturn(Mono.fromRunnable(() -> cancelled.set(true)));

		StepVerifier.create(AcpHarnessTurn.on(client, router).prompt(session, PROMPT, Duration.ofSeconds(30)))
			.thenAwait()
			.thenCancel()
			.verify(Duration.ofSeconds(5));

		assertThat(cancelled).isTrue();
	}

	@Test
	void aTurnThatEndedNormallyIsNotCancelledOnTheAgent() {
		AtomicBoolean cancelled = new AtomicBoolean();
		agentStreams(List.of(), AcpSchema.StopReason.END_TURN);
		when(client.cancel(any())).thenReturn(Mono.fromRunnable(() -> cancelled.set(true)));

		AcpHarnessTurn.on(client, router)
			.prompt(session, PROMPT, Duration.ofSeconds(5))
			.blockLast(Duration.ofSeconds(5));

		assertThat(cancelled).isFalse();
	}

	@Test
	void theSessionIsReleasedForAFollowingTurn() {
		agentStreams(List.of(), AcpSchema.StopReason.END_TURN);
		AcpHarnessTurn turn = AcpHarnessTurn.on(client, router);

		turn.prompt(session, PROMPT, Duration.ofSeconds(5)).blockLast(Duration.ofSeconds(5));
		turn.prompt(session, PROMPT, Duration.ofSeconds(5)).blockLast(Duration.ofSeconds(5));

		assertThat(router.activeTurns()).isZero();
	}

	@Test
	void updatesForAnotherSessionAreNotDeliveredHere() {
		when(client.prompt(any())).thenReturn(Mono.fromCallable(() -> {
			router.accept(new AcpSchema.SessionNotification("someone-else", chunk("not yours")));
			router.accept(new AcpSchema.SessionNotification("sid-1", chunk("yours")));
			return new AcpSchema.PromptResponse(AcpSchema.StopReason.END_TURN);
		}));

		List<AcpHarnessEvent> events = AcpHarnessTurn.on(client, router)
			.prompt(session, PROMPT, Duration.ofSeconds(5))
			.collectList()
			.block(Duration.ofSeconds(5));

		assertThat(events).containsExactly(new AcpHarnessEvent.Text("yours"),
				new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
	}

	@Test
	void releasesTheSessionInTheRouterBeforeTheCallerCanStartTheNextTurn() {
		// FluxCreate runs the downstream's onComplete before the sink's onDispose, so a
		// caller
		// blocking on a turn is released while that turn's router registration could
		// still be in
		// place. The next turn then fails with "already has an active turn" — for a turn
		// that had
		// finished. Found by a live WebSocket test failing about one run in ten.
		agentStreams(List.of(), AcpSchema.StopReason.END_TURN);
		AcpHarnessTurn turn = AcpHarnessTurn.on(client, router);
		AtomicBoolean registeredAfterFirstTurn = new AtomicBoolean(true);

		turn.prompt(session, PROMPT, Duration.ofSeconds(5))
			.doOnComplete(() -> registeredAfterFirstTurn.set(router.activeTurns() > 0))
			.blockLast(Duration.ofSeconds(5));

		assertThat(registeredAfterFirstTurn).isFalse();
	}

	@Test
	void reportsTheTurnAndItsToolCallsToTheObservations() {
		agentStreams(
				List.of(chunk("working"),
						new AcpSchema.ToolCall("tool_call", "t1", "Read the build file", null, AcpSchema.ToolKind.READ,
								null, null, null, null, null, null),
						new AcpSchema.ToolCallUpdateNotification("tool_call_update", "t1", null, null, null,
								AcpSchema.ToolCallStatus.COMPLETED, null, null, null, null, null),
						new AcpSchema.UsageUpdate("usage_update", 4441L, 1_050_000L, null, null)),
				AcpSchema.StopReason.END_TURN);
		RecordingObservations observations = new RecordingObservations();

		AcpHarnessTurn.on(context().withObservations(observations))
			.prompt(session, PROMPT, Duration.ofSeconds(5),
					new AcpHarnessObservations.TurnContext("goose", "s", "gpt-5.4-mini", false))
			.blockLast(Duration.ofSeconds(5));

		assertThat(observations.events).containsExactly("started goose/s", "tool started t1 READ", "tool COMPLETED t1",
				"usage 4441/1050000", "completed END_TURN");
	}

	@Test
	void aTurnTheConsumerAbandonedIsStillReported() {
		// The subscriber is gone, so no terminal event reaches it — but something is
		// counting, and a
		// turn that vanished from the metrics is exactly the one worth knowing about.
		when(client.prompt(any())).thenReturn(Mono.never());
		when(client.cancel(any())).thenReturn(Mono.empty());
		RecordingObservations observations = new RecordingObservations();

		AcpHarnessTurn.on(context().withObservations(observations))
			.prompt(session, PROMPT, Duration.ofSeconds(5),
					new AcpHarnessObservations.TurnContext("goose", "s", null, true))
			.subscribe()
			.dispose();

		assertThat(observations.events).containsExactly("started goose/s", "failed cancelled");
	}

	/**
	 * Records the calls rather than the meters; what Micrometer does with them is its own
	 * test.
	 */
	private static final class RecordingObservations implements AcpHarnessObservations {

		private final List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();

		@Override
		public TurnRecording turnStarted(TurnContext context) {
			events.add("started " + context.runtimeId() + "/" + context.sessionName());
			return new TurnRecording() {

				@Override
				public void toolCallStarted(String id, String title, String kind) {
					events.add("tool started " + id + " " + kind);
				}

				@Override
				public void toolCallUpdated(String id, String status) {
					events.add("tool " + status + " " + id);
				}

				@Override
				public void usage(long used, long size, Double amount, String currency) {
					events.add("usage " + used + "/" + size);
				}

				@Override
				public void completed(String stopReason) {
					events.add("completed " + stopReason);
				}

				@Override
				public void failed(String reason, Throwable cause) {
					events.add("failed " + reason);
				}
			};
		}

	}

	/**
	 * A plan kept in a tool reads as the plan, and only as the plan: its call becomes
	 * {@code PlanUpdated} and its "completed" update is not reported, while every other
	 * tool call is untouched.
	 */
	@Test
	void aToolCallTheRuntimeRecognisesAsAPlanIsReportedAsThePlan() {
		List<AcpSchema.PlanEntry> plan = List.of(new AcpSchema.PlanEntry("Draft report",
				AcpSchema.PlanEntryPriority.MEDIUM, AcpSchema.PlanEntryStatus.IN_PROGRESS));
		agentStreams(List.of(toolCall("plan-1", "todo"), toolCallUpdate("plan-1"), toolCall("call-2", "shell"),
				toolCallUpdate("call-2")), AcpSchema.StopReason.END_TURN);

		List<AcpHarnessEvent> events = AcpHarnessTurn
			.on(context().withPlanTool(call -> "todo".equals(call.title()) ? plan : null))
			.prompt(session, PROMPT, Duration.ofSeconds(5))
			.collectList()
			.block(Duration.ofSeconds(5));

		assertThat(events).containsExactly(new AcpHarnessEvent.PlanUpdated(plan),
				new AcpHarnessEvent.ToolCallStarted("call-2", "shell", null),
				new AcpHarnessEvent.ToolCallUpdated("call-2", AcpSchema.ToolCallStatus.COMPLETED, null),
				new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
	}

	@Test
	void aPlanToolThatThrowsLeavesTheToolCallAsItWas() {
		agentStreams(List.of(toolCall("call-1", "todo")), AcpSchema.StopReason.END_TURN);

		List<AcpHarnessEvent> events = AcpHarnessTurn.on(context().withPlanTool(call -> {
			throw new IllegalStateException("unreadable");
		})).prompt(session, PROMPT, Duration.ofSeconds(5)).collectList().block(Duration.ofSeconds(5));

		assertThat(events).containsExactly(new AcpHarnessEvent.ToolCallStarted("call-1", "todo", null),
				new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
	}

	@Test
	void aReplayedPlanToolCallStaysDropped() {
		AcpSchema.SessionUpdate replayed = new AcpSchema.ToolCall("tool_call", "plan-1", "todo", null, null, null, null,
				null, null, null, Map.of("replay", true));
		agentStreams(List.of(replayed), AcpSchema.StopReason.END_TURN);

		List<AcpHarnessEvent> events = AcpHarnessTurn.on(context().withPlanTool(call -> List.of()))
			.prompt(session, PROMPT, Duration.ofSeconds(5))
			.collectList()
			.block(Duration.ofSeconds(5));

		assertThat(events).containsExactly(new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
	}

	/**
	 * A subagent's words stay out of the answer, and so do its thoughts, while its tool
	 * calls are reported: they are work done in the workspace.
	 */
	@Test
	void chunksASubagentWroteAreLeftOutOfTheAnswer() {
		Map<String, Object> child = Map.of("child", true);
		agentStreams(List.of(toolCall("call-1", "subagent"),
				new AcpSchema.AgentMessageChunk("agent_message_chunk", new AcpSchema.TextContent("PONG"), null, child),
				new AcpSchema.AgentThoughtChunk("agent_thought_chunk", new AcpSchema.TextContent("thinking"), null,
						child),
				toolCall("child:call-2", "read"), toolCallUpdate("call-1"), chunk("The subagent replied: PONG")),
				AcpSchema.StopReason.END_TURN);

		List<AcpHarnessEvent> events = AcpHarnessTurn
			.on(context().withSubagents(update -> update instanceof AcpSchema.AgentMessageChunk c && c.meta() != null
					|| update instanceof AcpSchema.AgentThoughtChunk t && t.meta() != null))
			.prompt(session, PROMPT, Duration.ofSeconds(5))
			.collectList()
			.block(Duration.ofSeconds(5));

		assertThat(events).containsExactly(new AcpHarnessEvent.ToolCallStarted("call-1", "subagent", null),
				new AcpHarnessEvent.ToolCallStarted("child:call-2", "read", null),
				new AcpHarnessEvent.ToolCallUpdated("call-1", AcpSchema.ToolCallStatus.COMPLETED, null),
				new AcpHarnessEvent.Text("The subagent replied: PONG"),
				new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
	}

	@Test
	void aSubagentRecogniserThatThrowsLeavesTheChunkInTheAnswer() {
		agentStreams(List.of(chunk("hello")), AcpSchema.StopReason.END_TURN);

		List<AcpHarnessEvent> events = AcpHarnessTurn.on(context().withSubagents(update -> {
			throw new IllegalStateException("unreadable");
		})).prompt(session, PROMPT, Duration.ofSeconds(5)).collectList().block(Duration.ofSeconds(5));

		assertThat(events).containsExactly(new AcpHarnessEvent.Text("hello"),
				new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
	}

	private static AcpSchema.SessionUpdate toolCall(String id, String title) {
		return new AcpSchema.ToolCall("tool_call", id, title, null, null, null, null, null, null, null, null);
	}

	private static AcpSchema.SessionUpdate toolCallUpdate(String id) {
		return new AcpSchema.ToolCallUpdateNotification("tool_call_update", id, null, null, null,
				AcpSchema.ToolCallStatus.COMPLETED, null, null, null, null, null);
	}

	private static AcpSchema.SessionUpdate chunk(String text) {
		return new AcpSchema.AgentMessageChunk(new AcpSchema.TextContent(text));
	}

	@Test
	void aConfigurationTheAgentChangedItselfIsWhatTheSessionReports() {
		List<AcpSchema.SessionConfigOption> changed = List.of(new AcpSchema.SessionConfigSelect("model", "Model", "b",
				List.<AcpSchema.SessionConfigSelectOption>of()));
		agentStreams(List.of(new AcpSchema.ConfigOptionUpdate(changed)), AcpSchema.StopReason.END_TURN);

		AcpHarnessTurn.on(client, router)
			.prompt(session, PROMPT, Duration.ofSeconds(5))
			.blockLast(Duration.ofSeconds(5));

		assertThat(session.configOptions()).isEqualTo(changed);
	}

}
