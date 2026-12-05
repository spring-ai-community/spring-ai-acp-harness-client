package org.springaicommunity.acp.harness.agent;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import io.spring.streamsource.Source;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.AgentEvent;
import org.springframework.ai.agent.AgentRun;
import org.springframework.ai.agent.AgentRunResult;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.SelectionPolicy;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.agent.model.ModelEvent.ModelFrameEvent;
import org.springframework.ai.agent.session.SessionFeature;
import org.springframework.ai.agent.tools.ToolEvent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.frame.ChatModelFrame;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionService;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClientFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.runtime.ToolNames;
import org.springaicommunity.acp.harness.session.SessionOwnershipException;
import org.springaicommunity.acp.harness.session.SessionPrincipal;
import org.springaicommunity.acp.harness.test.ScriptedAcpAgent;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An ACP agent as a Spring AI Agent, against a real JSON-RPC wire.
 *
 * <p>
 * The assertions that matter are about what each turn sent: which part of the run's
 * conversation an ACP session is given is the judgement this adapter makes, and the one a
 * graph of agents pays for in tokens, or in lost context, when it is wrong.
 */
class AcpHarnessAgentWireTests {

	private static final Duration LIMIT = Duration.ofSeconds(10);

	@TempDir
	Path workspace;

	private AcpHarnessClient connect(ScriptedAcpAgent agent) {
		return AcpHarnessClientFactory.connect(new ScriptedRuntime(),
				AcpHarnessSettings.builder("scripted", workspace).timeout(LIMIT).build(), agent.transport());
	}

	// --- one turn ------------------------------------------------------------------

	@Test
	void answersWithTheAgentsTextAndRecordsTheExchangeInTheConversation() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().reply("Paris ", "is sunny").build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client).build();

			AgentRunResult<String> result = agent.result("Weather in Paris?");

			assertThat(result.output()).isEqualTo("Paris is sunny");
			assertThat(scripted.promptTexts()).containsExactly("Weather in Paris?");
			assertThat(result.messages()).extracting(Message::getText)
				.containsExactly("Weather in Paris?", "Paris is sunny");
			assertThat(result.messages().get(0)).isInstanceOf(UserMessage.class);
			assertThat(result.messages().get(1)).isInstanceOf(AssistantMessage.class);
		}
	}

	@Test
	@DisplayName("text and thoughts stream as model frames; tool calls are the agent's, not the framework's")
	void streamsTextAsModelFramesAndReportsTheAgentsToolCallsAsHarnessEvents() throws Exception {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder()
			.thought("checking")
			.toolCall("developer__shell")
			.reply("a", "b")
			.build(); AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client).build();

			List<AgentEvent> events = new ArrayList<>();
			try (AgentRun<String> run = agent.run("go")) {
				Source<AgentEvent> source = run.events();
				while (source.receiveNext()) {
					events.add(source.next());
				}
			}

			assertThat(frames(events)).containsExactly(new ChatModelFrame.ReasoningDelta("checking", null),
					new ChatModelFrame.TextDelta("a"), new ChatModelFrame.TextDelta("b"),
					new ChatModelFrame.ReasoningComplete("checking", null), new ChatModelFrame.TextComplete("ab"));
			assertThat(events).filteredOn(AcpHarnessAgentEvent.class::isInstance)
				.map(event -> ((AcpHarnessAgentEvent) event).event())
				.anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(AcpHarnessEvent.ToolCallStarted.class,
						started -> assertThat(started.title()).isEqualTo("developer__shell")));
			assertThat(events).noneMatch(ToolEvent.class::isInstance);
		}
	}

	@Test
	void withoutModelStreamingOnlyTheCompleteFramesArePublished() throws Exception {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().reply("a", "b").build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client).build();

			List<AgentEvent> events = new ArrayList<>();
			try (AgentRun<String> run = agent.run("go", RunIdentification.random(), false)) {
				Source<AgentEvent> source = run.events();
				while (source.receiveNext()) {
					events.add(source.next());
				}
			}

			assertThat(frames(events)).containsExactly(new ChatModelFrame.TextComplete("ab"));
		}
	}

	@Test
	void aRefusalIsNotAnAnswer() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().reply("I won't").stopReason("refusal").build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client).build();

			assertThatThrownBy(() -> agent.result("do it")).isInstanceOf(RunException.class)
				.rootCause()
				.hasMessageContaining("refusal");
		}
	}

	// --- typed input and output -----------------------------------------------------

	record Trip(String city, int days) {
	}

	record Plan(List<String> steps) {
	}

	@Test
	@DisplayName("a typed input goes as JSON; a typed output is asked for, and read from a narrating answer")
	void sendsTheInputAsJsonAndReadsTheAnswerAsTheOutputType() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder()
			.reply("I'll plan it.\n\n```json\n{\"steps\": [\"pack\", \"go\"]}\n```\n")
			.build(); AcpHarnessClient client = connect(scripted)) {
			Agent<Trip, Plan> agent = AcpHarnessAgent.builder(client, Trip.class, Plan.class).build();

			AgentRunResult<Plan> result = agent.result(new Trip("Paris", 3));

			assertThat(result.output()).isEqualTo(new Plan(List.of("pack", "go")));
			assertThat(scripted.promptTexts().get(0)).startsWith("{\"city\":\"Paris\",\"days\":3}")
				.contains("JSON Schema");
			// The format instructions are sent, not kept: the conversation holds the
			// input.
			assertThat(result.messages().get(0).getText()).isEqualTo("{\"city\":\"Paris\",\"days\":3}");
		}
	}

	@Test
	@DisplayName("bare JSON in a message after the one that said what the agent would do is the output")
	void readsTheOutputFromTheMessageAfterAPreface() {
		// What goose, Codex and OpenCode do on a turn with a tool call: a message saying
		// what they will do, the call, then the answer as a second message.
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder()
			.preface("I'll read the itinerary first.")
			.toolCall("read")
			.reply("{\"steps\": [\"pack\", \"go\"]}")
			.build(); AcpHarnessClient client = connect(scripted)) {
			Agent<Trip, Plan> agent = AcpHarnessAgent.builder(client, Trip.class, Plan.class).build();

			assertThat(agent.result(new Trip("Paris", 3)).output()).isEqualTo(new Plan(List.of("pack", "go")));
		}
	}

	@Test
	@DisplayName("bare JSON after a blank line in the same message is the output")
	void readsUnfencedJsonThatFollowsNarration() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder()
			.reply("Here is the plan.\n\nIt has two steps:\n\n{\"steps\": [\"pack\",\n\n\"go\"]}")
			.build(); AcpHarnessClient client = connect(scripted)) {
			Agent<Trip, Plan> agent = AcpHarnessAgent.builder(client, Trip.class, Plan.class).build();

			assertThat(agent.result(new Trip("Paris", 3)).output()).isEqualTo(new Plan(List.of("pack", "go")));
		}
	}

	@Test
	@DisplayName("a string whose line breaks the agent did not escape is still read")
	void readsAStringWithRawLineBreaks() {
		// Seen from Nemotron 3.5 Super: a commit message's subject, blank line and body
		// as
		// real line breaks inside the JSON string.
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder()
			.reply("All tests pass.\n\n{\"steps\": [\"Pack\n\nthe bags\", \"go\"]}")
			.build(); AcpHarnessClient client = connect(scripted)) {
			Agent<Trip, Plan> agent = AcpHarnessAgent.builder(client, Trip.class, Plan.class).build();

			assertThat(agent.result(new Trip("Paris", 3)).output())
				.isEqualTo(new Plan(List.of("Pack\n\nthe bags", "go")));
		}
	}

	@Test
	void theFallbacksAreTheLastFencedBlockThenJsonAfterEachBlankLineEarliestFirst() {
		String answer = "Plan:\n\n```json\n{\"steps\": []}\n```\n\nOr:\n\n{\"steps\":\n\n[\"go\"]}";

		assertThat(AcpHarnessAgent.fallbacks(answer)).containsExactly("{\"steps\": []}\n", "{\"steps\":\n\n[\"go\"]}",
				"[\"go\"]}");
	}

	@Test
	void anAnswerThatIsNotTheOutputTypeFailsTheRunAndKeepsWhatTheAgentSaid() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().reply("no plan today").build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<Trip, Plan> agent = AcpHarnessAgent.builder(client, Trip.class, Plan.class).build();

			assertThatThrownBy(() -> agent.result(new Trip("Paris", 3))).isInstanceOf(RunException.class)
				.hasStackTraceContaining("could not be read as");
		}
	}

	@Test
	void anInputMapperWritesTheText() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<Trip, String> agent = AcpHarnessAgent.builder(client, Trip.class, String.class)
				.inputMapper(trip -> "Plan " + trip.days() + " days in " + trip.city())
				.build();

			agent.result(new Trip("Lyon", 2));

			assertThat(scripted.promptTexts()).containsExactly("Plan 2 days in Lyon");
		}
	}

	// --- in a graph -------------------------------------------------------------------

	@Test
	@DisplayName("a delegated subagent is told what the agents before it said, labelled as theirs")
	void aDelegatedSubagentHearsTheEarlierExchangeInAThrowawaySession() {
		try (ScriptedAcpAgent writing = ScriptedAcpAgent.builder().reply("draft text").build();
				ScriptedAcpAgent reviewing = ScriptedAcpAgent.builder().reply("looks good").build();
				AcpHarnessClient writer = connect(writing);
				AcpHarnessClient reviewer = connect(reviewing)) {
			Graph<String, String> graph = Graph
				.sequence(AgentNodes.subAgent("write", AcpHarnessAgent.builder(writer).build()))
				.transform(draft -> "Review the draft above")
				.then(AgentNodes.subAgent("review",
						AcpHarnessAgent.builder(reviewer).instructions("You review haiku").build()))
				.build();

			AgentRunResult<String> result = GraphAgent.builder(graph).build().result("Write a haiku");

			assertThat(result.output()).isEqualTo("looks good");
			assertThat(reviewing.promptTexts()).containsExactly("""
					[system]
					You review haiku

					Write a haiku

					[assistant]
					draft text

					Review the draft above""");
			assertThat(result.messages()).extracting(Message::getText)
				.containsExactly("Write a haiku", "draft text", "Review the draft above", "looks good");
		}
	}

	@Test
	void parallelBranchesRunInSessionsOfTheirOwn() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().promptDelay(Duration.ofMillis(300)).build();
				AcpHarnessClient client = connect(scripted)) {
			AcpHarnessAgent<String, String> reviewer = AcpHarnessAgent.builder(client)
				.name("reviewer")
				.sessionMode(AcpHarnessAgent.SessionMode.NAMED)
				.build();
			Node<String, List<String>> reviews = AgentNodes.parallel("reviews",
					List.of(AgentNodes.subAgent("security", reviewer), AgentNodes.subAgent("style", reviewer)),
					SelectionPolicy.all());

			AgentRunResult<List<String>> result = GraphAgent.builder(Graph.sequence(reviews).build())
				.build()
				.result("Review the change");

			assertThat(result.output()).containsExactly("ok", "ok");
			assertThat(scripted.newSessions()).hasSize(2);
			assertThat(scripted.overlappingPrompts()).isZero();
		}
	}

	// --- named sessions ---------------------------------------------------------------

	private final SessionService sessions = DefaultSessionService.builder()
		.sessionRepository(InMemorySessionRepository.builder().build())
		.build();

	@Test
	@DisplayName("a named session is sent only what it has not heard, across runs of the same session")
	void aNamedSessionIsSentOnlyWhatItHasNotHeard() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client)
				.instructions("be brief")
				.sessionMode(AcpHarnessAgent.SessionMode.NAMED)
				.enable(new SessionFeature(sessions))
				.build();

			agent.result("first", RunIdentification.forSession("trip-1"));
			AgentRunResult<String> second = agent.result("second", RunIdentification.forSession("trip-1"));

			assertThat(scripted.promptTexts()).containsExactly("[system]\nbe brief\n\nfirst", "second");
			assertThat(scripted.newSessions()).hasSize(1);
			// The conversation the SessionFeature kept still holds both exchanges.
			assertThat(second.messages()).extracting(Message::getText).containsExactly("first", "ok", "second", "ok");
		}
	}

	@Test
	void aNamedSessionTheClientNoLongerHasIsToldEverythingAgain() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client)
				.name("coder")
				.instructions("be brief")
				.sessionMode(AcpHarnessAgent.SessionMode.NAMED)
				.enable(new SessionFeature(sessions))
				.build();

			agent.result("first", RunIdentification.forSession("trip-1"));
			// Evicted, or the process restarted: the agent no longer remembers.
			client.sessions().open().forEach(session -> client.sessions().close(session.name()));
			agent.result("second", RunIdentification.forSession("trip-1"));

			assertThat(scripted.promptTexts()).last()
				.isEqualTo("[system]\nbe brief\n\nfirst\n\n[assistant]\nok\n\nsecond");
			assertThat(scripted.newSessions()).hasSize(2);
		}
	}

	@Test
	@DisplayName("any session id and path make a session name the client accepts, and distinct ones stay distinct")
	void aSessionIdOfAnyShapeNamesASession() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client)
				.name("code review")
				.sessionMode(AcpHarnessAgent.SessionMode.NAMED)
				.build();

			agent.result("one", RunIdentification.forSession("ünï/[côde]:" + "x".repeat(200)));
			agent.result("two", RunIdentification.forSession("ünï/[côde]_" + "x".repeat(200)));

			assertThat(scripted.newSessions()).hasSize(2);
		}
	}

	@Test
	void thePrincipalAttributeOwnsTheNamedSession() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> asAlice = AcpHarnessAgent.builder(client)
				.name("coder")
				.sessionMode(AcpHarnessAgent.SessionMode.NAMED)
				.attribute(AcpHarnessAgent.PRINCIPAL, context -> new SessionPrincipal("alice"))
				.build();
			Agent<String, String> asBob = AcpHarnessAgent.builder(client)
				.name("coder")
				.sessionMode(AcpHarnessAgent.SessionMode.NAMED)
				.attribute(AcpHarnessAgent.PRINCIPAL, context -> new SessionPrincipal("bob"))
				.build();

			asAlice.result("first", RunIdentification.forSession("s"));

			assertThatThrownBy(() -> asBob.result("second", RunIdentification.forSession("s")))
				.hasRootCauseInstanceOf(SessionOwnershipException.class);
			assertThat(scripted.prompts()).isEqualTo(1);
		}
	}

	// --- cancellation -----------------------------------------------------------------

	@Test
	void cancellingTheRunCancelsTheTurn() {
		try (ScriptedAcpAgent scripted = ScriptedAcpAgent.builder().promptDelay(Duration.ofSeconds(30)).build();
				AcpHarnessClient client = connect(scripted)) {
			Agent<String, String> agent = AcpHarnessAgent.builder(client).build();

			try (AgentRun<String> run = agent.run("take your time")) {
				until(() -> scripted.prompts() == 1);
				run.cancel();
				until(() -> scripted.cancellations() == 1);
			}
		}
	}

	// --- helpers ----------------------------------------------------------------------

	private static List<ChatModelFrame.Content> frames(List<AgentEvent> events) {
		return events.stream()
			.filter(ModelFrameEvent.class::isInstance)
			.map(event -> ((ModelFrameEvent) event).frame())
			.toList();
	}

	private static void until(BooleanSupplier condition) {
		long deadline = System.nanoTime() + LIMIT.toNanos();
		while (System.nanoTime() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			Thread.onSpinWait();
		}
		throw new AssertionError("condition was not met within " + LIMIT);
	}

	private static final class ScriptedRuntime implements AcpHarnessRuntime {

		@Override
		public String id() {
			return "scripted";
		}

		@Override
		public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
			throw new UnsupportedOperationException("the scripted agent is already running");
		}

		@Override
		public @Nullable String toolNameOf(AcpSchema.@Nullable ToolCallUpdate toolCall) {
			return ToolNames.fromRawInput(toolCall);
		}

	}

}
