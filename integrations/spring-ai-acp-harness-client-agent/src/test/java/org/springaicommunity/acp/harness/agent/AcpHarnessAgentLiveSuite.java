package org.springaicommunity.acp.harness.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import io.spring.streamsource.Source;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.AgentEvent;
import org.springframework.ai.agent.AgentRun;
import org.springframework.ai.agent.AgentRunResult;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.agent.model.ModelEvent.ModelFrameEvent;
import org.springframework.ai.agent.session.SessionFeature;
import org.springframework.ai.agent.tools.ToolEvent;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.frame.ChatModelFrame;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClientFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.test.AcpHarnessProbe;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AcpHarnessAgent} against a real agent: what the scripted wire tests cannot show,
 * which is whether a real agent's answers fit the adapter's assumptions. Extended once
 * per runtime, like {@code AcpHarnessRuntimeContract}.
 *
 * <p>
 * Opt-in, like every live suite ({@code -Dspring-ai-acp-harness-client.test.live=true}):
 * each subclass is {@code @EnabledIf} its runtime's {@link AcpHarnessProbe}, so it skips
 * where the agent is absent or cannot reach a provider. It asserts values the agent was
 * given or produced, never its phrasing. Each test prints the raw answers, so a run that
 * fails can be read for why.
 */
abstract class AcpHarnessAgentLiveSuite {

	private static final Duration TURN = Duration.ofMinutes(3);

	/** The runtime under test. */
	protected abstract AcpHarnessRuntime runtime();

	/**
	 * The model to use when the agent advertises it; otherwise the one it already has.
	 * The cheap end of the line, as the contract suites prefer.
	 */
	protected String preferredModel() {
		return "gpt-6-luna";
	}

	@TempDir
	Path workspace;

	private AcpHarnessClient client;

	@BeforeEach
	void connect() {
		AcpHarnessProbe probe = AcpHarnessProbe.of(runtime());
		String model = probe.models().contains(preferredModel()) ? preferredModel() : probe.currentModel();
		AcpHarnessSettings.Builder settings = AcpHarnessSettings.builder(runtime().id(), workspace).timeout(TURN);
		if (model != null) {
			settings.model(model);
		}
		System.out.println("[live] " + runtime().id() + " model: " + model);
		client = AcpHarnessClientFactory.create(runtime(), settings.build());
	}

	@AfterEach
	void close() {
		client.close();
	}

	record Trip(String city, int days) {
	}

	record Plan(List<String> steps) {
	}

	record Word(String word) {
	}

	record Note(String contents) {
	}

	@Test
	void aTypedOutputIsReadFromARealAgentsAnswer() {
		Agent<Trip, Plan> planner = AcpHarnessAgent.builder(client, Trip.class, Plan.class)
			.instructions("Plan the trip as a short list of steps. Do not use any tools.")
			.build();

		AgentRunResult<Plan> result = planner.result(new Trip("Lyon", 2));

		print("typed output", result.messages());
		assertThat(result.output().steps()).isNotEmpty();
	}

	@Test
	void aTypedOutputIsReadAfterTheAgentSaysWhatItWillDo() throws Exception {
		// On a turn with a tool call, agents say what they are about to do before they
		// answer, often in a message of its own; this asks for that sentence outright.
		Files.writeString(workspace.resolve("notes.txt"), "the answer is 42\n");
		Agent<String, Note> reader = AcpHarnessAgent.builder(client, String.class, Note.class).build();

		AgentRunResult<Note> result = reader.result("First say in one short sentence what you are about to do. "
				+ "Then use a tool to read the file notes.txt in the current directory and answer with its contents.");

		print("typed output after a tool call", result.messages());
		assertThat(result.output().contents()).contains("42");
	}

	@Test
	void aSubagentInAGraphHearsTheAgentBeforeIt() {
		Agent<String, String> picker = AcpHarnessAgent.builder(client).build();
		Agent<String, Word> recaller = AcpHarnessAgent.builder(client, String.class, Word.class).build();
		Graph<String, Word> graph = Graph.sequence(AgentNodes.subAgent("pick", picker))
			.transform(picked -> "Which word did the previous agent answer with? Do not use any tools.")
			.then(AgentNodes.subAgent("recall", recaller))
			.build();

		AgentRunResult<Word> result = GraphAgent.builder(graph)
			.build()
			.result("Reply with one lowercase word naming a fruit, and nothing else. Do not use any tools.");

		print("graph", result.messages());
		String picked = result.messages().get(1).getText();
		assertThat(picked).isNotBlank();
		assertThat(result.output().word().strip()).isEqualToIgnoringCase(picked.strip());
	}

	@Test
	void aNamedSessionRemembersAcrossRunsWithoutBeingRetold() {
		Agent<String, String> agent = AcpHarnessAgent.builder(client)
			.name("memory")
			.sessionMode(AcpHarnessAgent.SessionMode.NAMED)
			.enable(new SessionFeature(DefaultSessionService.builder()
				.sessionRepository(InMemorySessionRepository.builder().build())
				.build()))
			.build();

		agent.result("Remember the code word heliotrope. Reply OK. Do not use any tools.",
				RunIdentification.forSession("live-1"));
		AgentRunResult<String> second = agent.result(
				"What was the code word? Reply with the word only. Do not use any tools.",
				RunIdentification.forSession("live-1"));

		print("named session", second.messages());
		assertThat(second.output()).containsIgnoringCase("heliotrope");
		assertThat(client.sessions().open()).hasSize(1);
	}

	@Test
	void aToolUsingTurnStreamsTextAndReportsTheAgentsToolCalls() throws Exception {
		Files.writeString(workspace.resolve("notes.txt"), "the answer is 42\n");
		Agent<String, String> agent = AcpHarnessAgent.builder(client).build();

		List<AgentEvent> events = new ArrayList<>();
		String output;
		try (AgentRun<String> run = agent
			.run("Use a tool to read the file notes.txt in the current directory, then reply with its contents.")) {
			Source<AgentEvent> source = run.events();
			while (source.receiveNext()) {
				events.add(source.next());
			}
		}
		output = events.stream()
			.filter(ModelFrameEvent.class::isInstance)
			.map(event -> ((ModelFrameEvent) event).frame())
			.filter(ChatModelFrame.TextComplete.class::isInstance)
			.map(frame -> ((ChatModelFrame.TextComplete) frame).text())
			.findFirst()
			.orElse("");

		System.out.println("[live] tool turn answer: " + output);
		events.stream()
			.filter(AcpHarnessAgentEvent.class::isInstance)
			.forEach(event -> System.out.println("[live]   " + ((AcpHarnessAgentEvent) event).event()));
		assertThat(events).anySatisfy(event -> assertThat(event).isInstanceOfSatisfying(ModelFrameEvent.class,
				frame -> assertThat(frame.frame()).isInstanceOf(ChatModelFrame.TextDelta.class)));
		assertThat(events).filteredOn(AcpHarnessAgentEvent.class::isInstance)
			.map(event -> ((AcpHarnessAgentEvent) event).event())
			.anyMatch(AcpHarnessEvent.ToolCallStarted.class::isInstance);
		assertThat(events).noneMatch(ToolEvent.class::isInstance);
		assertThat(output).contains("42");
	}

	private static void print(String test, List<Message> messages) {
		System.out.println("[live] " + test + ":");
		messages.forEach(message -> System.out
			.println("[live]   " + message.getMessageType() + ": " + message.getText().replace("\n", "\n[live]     ")));
	}

}
