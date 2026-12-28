package org.springaicommunity.acp.harness.test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a turn reports, how it ends early, and what arrives when no turn is running.
 */
class TurnWireTests extends WireTestSupport {

	/**
	 * An agent winding down the way goose, OpenCode and Codex do: still sending after
	 * {@code session/cancel}, then answering {@code cancelled}.
	 */
	private static ScriptedAcpAgent windingDownAgent() {
		return ScriptedAcpAgent.builder()
			.reply("answer")
			.promptDelay(Duration.ofSeconds(1))
			.windsDownAfterCancel(Duration.ofMillis(300), "late, from the first turn")
			.build();
	}

	@Test
	void aSessionUpdateVariantThisSdkCannotModelIsSkippedRatherThanFatal() {
		// An update kind newer than the SDK reads as UnknownSessionUpdate, which the
		// event mapper drops, so the turn is unaffected.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().emitsUnknownUpdate(true).reply("one", "two").build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			List<AcpHarnessEvent> events = client.prompt("hi").stream().events().collectList().block(LIMIT);

			assertThat(events).containsExactly(new AcpHarnessEvent.Text("one"), new AcpHarnessEvent.Text("two"),
					new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
		}
	}

	@Test
	void aMessageBeforeAToolCallIsAParagraphOfTheAnswerNotGluedToIt() {
		// goose, Codex and OpenCode all say what they are about to do, run the tool, then
		// answer in a second message with no whitespace between the two.
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.preface("I'll read notes.txt", ".")
			.toolCall("read")
			.reply("the answer", " is 42")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {

			assertThat(client.prompt("What does notes.txt say?").call().content())
				.isEqualTo("I'll read notes.txt.\n\nthe answer is 42");
		}
	}

	@Test
	void anAgentThatSendsNoMessageIdsIsSeparatedWhereTextResumesAfterAToolCall() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.messageIds(false)
			.preface("I'll read notes.txt.")
			.toolCall("read")
			.reply("the answer is 42")
			.build(); AcpHarnessClient client = connect(agent, settings().build())) {

			assertThat(client.prompt("What does notes.txt say?").call().content())
				.isEqualTo("I'll read notes.txt.\n\nthe answer is 42");
		}
	}

	@Test
	void toolCallsAreReportedAsEventsWithTheirIdentifiers() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().toolCall("developer__shell").reply("done").build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			List<AcpHarnessEvent> events = client.prompt("hi").stream().events().collectList().block(LIMIT);

			assertThat(events)
				.anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(AcpHarnessEvent.ToolCallStarted.class,
						started -> assertThat(started.title()).isEqualTo("developer__shell")));
			assertThat(events).last().isInstanceOf(AcpHarnessEvent.Completed.class);
		}
	}

	@Test
	void cancellingTheStreamSendsSessionCancel() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().promptDelay(Duration.ofSeconds(30)).build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			StepVerifier.create(client.prompt("hi").stream().events())
				.thenAwait(Duration.ofMillis(200))
				.thenCancel()
				.verify(LIMIT);

			// Fire-and-forget by necessity: the subscriber is already gone, so poll
			// briefly.
			Awaits.until(() -> agent.cancellations() == 1, LIMIT);
		}
	}

	@Test
	void aPerTurnTimeoutCanBeLongerThanTheClientTimeout() {
		// The client timeout bounds every other request, but not session/prompt (#25).
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.reply("done")
			.promptDelay(Duration.ofSeconds(2))
			.build(); AcpHarnessClient client = connect(agent, settings().timeout(Duration.ofSeconds(1)).build())) {

			List<AcpHarnessEvent> events = client.prompt("hi")
				.options(options -> options.timeout(Duration.ofSeconds(10)))
				.stream()
				.events()
				.collectList()
				.block(LIMIT);

			assertThat(events).last().isEqualTo(new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
		}
	}

	@Test
	void aTurnThatTimesOutSendsSessionCancel() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().promptDelay(Duration.ofSeconds(30)).build();
				AcpHarnessClient client = connect(agent, settings().build())) {

			StepVerifier.create(
					client.prompt("hi").options(options -> options.timeout(Duration.ofMillis(500))).stream().events())
				.thenConsumeWhile(event -> !(event instanceof AcpHarnessEvent.Failed))
				.expectNextMatches(AcpHarnessEvent.Failed.class::isInstance)
				.expectComplete()
				.verify(LIMIT);

			Awaits.until(() -> agent.cancellations() == 1, LIMIT);
		}
	}

	@Test
	void theNextTurnDoesNotReceiveWhatATimedOutTurnSentAfterItsCancel() {
		try (ScriptedAcpAgent agent = windingDownAgent();
				AcpHarnessClient client = connect(agent, settings().build())) {

			List<AcpHarnessEvent> first = client.prompt()
				.session("s")
				.user("one")
				.options(options -> options.timeout(Duration.ofMillis(200)))
				.stream()
				.events()
				.collectList()
				.block(LIMIT);
			List<AcpHarnessEvent> second = client.prompt()
				.session("s")
				.user("two")
				.stream()
				.events()
				.collectList()
				.block(LIMIT);

			assertThat(first).last().isInstanceOf(AcpHarnessEvent.Failed.class);
			assertThat(second).containsExactly(new AcpHarnessEvent.Text("answer"),
					new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
			assertThat(agent.overlappingPrompts()).as("prompts sent while the agent was still finishing one").isZero();
		}
	}

	@Test
	void theNextTurnDoesNotReceiveWhatACancelledTurnSentAfterItsCancel() {
		try (ScriptedAcpAgent agent = windingDownAgent();
				AcpHarnessClient client = connect(agent, settings().build())) {

			client.prompt()
				.session("s")
				.user("one")
				.stream()
				.events()
				.takeUntil(AcpHarnessEvent.Text.class::isInstance)
				.blockLast(LIMIT);
			List<AcpHarnessEvent> second = client.prompt()
				.session("s")
				.user("two")
				.stream()
				.events()
				.collectList()
				.block(LIMIT);

			assertThat(second).containsExactly(new AcpHarnessEvent.Text("answer"),
					new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN));
			assertThat(agent.overlappingPrompts()).isZero();
		}
	}

	/** A runtime that names no agent: only the core is under test here. */

	/**
	 * OpenCode 2.3 writes to a session nobody prompted when a background subagent reports
	 * back. That reaches whoever listens to the session, and the turn before it keeps
	 * only its own text.
	 */
	@Test
	void anUpdateSentBetweenTurnsReachesTheSessionsListeners() throws InterruptedException {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("Started.").build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			String answer = client.prompt().session("s").user("start a subagent").call().content();
			String sessionId = client.session("s").sessionId();
			List<AcpHarnessEvent> heard = new java.util.concurrent.CopyOnWriteArrayList<>();
			CountDownLatch arrived = new CountDownLatch(1);
			reactor.core.Disposable listening = client.unprompted("s").subscribe(event -> {
				heard.add(event);
				arrived.countDown();
			});

			agent.speak(sessionId, "DONE");

			assertThat(arrived.await(LIMIT.toSeconds(), TimeUnit.SECONDS)).as("the update arrived").isTrue();
			listening.dispose();
			assertThat(answer).isEqualTo("Started.");
			assertThat(heard).containsExactly(new AcpHarnessEvent.Text("DONE"));
		}
	}

	@Test
	void aTurnsOwnUpdatesDoNotReachTheSessionsListeners() throws InterruptedException {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("one", "two").build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			client.openSession("s");
			List<AcpHarnessEvent> heard = new java.util.concurrent.CopyOnWriteArrayList<>();
			CountDownLatch arrived = new CountDownLatch(1);
			reactor.core.Disposable listening = client.unprompted("s").subscribe(event -> {
				heard.add(event);
				arrived.countDown();
			});

			client.prompt().session("s").user("hi").call();
			agent.speak(client.session("s").sessionId(), "later");

			assertThat(arrived.await(LIMIT.toSeconds(), TimeUnit.SECONDS)).as("the update arrived").isTrue();
			listening.dispose();
			assertThat(heard).containsExactly(new AcpHarnessEvent.Text("later"));
		}
	}

	@Test
	void listeningEndsWhenTheSessionIsClosed() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().sessionOperations("close").build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			client.openSession("s");

			StepVerifier.create(client.unprompted("s"))
				.then(() -> client.sessions().close("s"))
				.expectComplete()
				.verify(LIMIT);
		}
	}

	@Test
	void listeningToASessionThatIsNotOpenFails() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			assertThatThrownBy(() -> client.unprompted("never-opened")).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("never-opened");
		}
	}

	@Test
	void onlyTheSessionsOwnerMayListen() {
		org.springaicommunity.acp.harness.session.SessionPrincipal alice = org.springaicommunity.acp.harness.session.SessionPrincipal
			.of("alice");
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().build())) {
			client.openSession("s", alice);

			assertThatThrownBy(
					() -> client.unprompted("s", org.springaicommunity.acp.harness.session.SessionPrincipal.of("bob")))
				.isInstanceOf(org.springaicommunity.acp.harness.session.SessionOwnershipException.class);
			assertThatThrownBy(() -> client.unprompted("s", null))
				.isInstanceOf(org.springaicommunity.acp.harness.session.SessionOwnershipException.class);
			assertThat(client.unprompted("s", alice)).isNotNull();
		}
	}

}
