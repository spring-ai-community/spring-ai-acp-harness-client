package org.springaicommunity.acp.harness.test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClientFactory;
import org.springaicommunity.acp.harness.client.AcpHarnessClientPool;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.config.McpServerSpec;
import org.springaicommunity.acp.harness.config.OnUnsupported;
import org.springaicommunity.acp.harness.config.UnsupportedAcpHarnessOptionException;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.session.AcpHarnessSession;
import org.springaicommunity.acp.harness.session.AcpHarnessSessions;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MCP servers: how they reach the agent, whose credentials they use, and what happens
 * when one fails.
 */
class McpWireTests extends WireTestSupport {

	/**
	 * A provider that gives every HTTP server a token naming whoever the session is for.
	 */
	private static org.springaicommunity.acp.harness.mcp.McpCredentialsProvider tokensPerUser(
			List<org.springaicommunity.acp.harness.session.SessionPrincipal> askedFor) {
		return (server, principal) -> {
			askedFor.add(principal);
			return org.springaicommunity.acp.harness.mcp.McpCredentials
				.bearer(() -> "token-" + (principal == null ? "nobody" : principal.name()));
		};
	}

	private AcpHarnessSettings.Builder withProtectedServer(
			org.springaicommunity.acp.harness.mcp.McpCredentialsProvider provider,
			org.springaicommunity.acp.harness.session.SessionPrincipalResolver principals) {
		McpServerSpec server = new McpServerSpec.Http("finops-mcp",
				java.net.URI.create("https://gateway.example.com/finops-mcp/mcp"), Map.of("X-Tenant", "acme"));
		return settings().mcpServers(List.of(server))
			.mcp(org.springaicommunity.acp.harness.config.McpSettings.defaults()
				.withCredentials(provider)
				.withPrincipals(principals));
	}

	private static String declaredUrl(AcpSchema.NewSessionRequest request) {
		return ((AcpSchema.McpServerHttp) request.mcpServers().get(0)).url();
	}

	/** Whether the proxy still answers for a route; any answer but 404 means it does. */
	private static int statusOf(String url) throws Exception {
		return java.net.http.HttpClient.newHttpClient()
			.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
				.timeout(LIMIT)
				.POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}"))
				.build(), java.net.http.HttpResponse.BodyHandlers.discarding())
			.statusCode();
	}

	@Test
	void aCredentialedMcpServerReachesTheAgentAsALoopbackRouteWithNoSecretsInIt() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent,
						withProtectedServer(tokensPerUser(new java.util.ArrayList<>()), null).build())) {

			client.prompt()
				.session("s")
				.principal(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"))
				.user("hi")
				.call();

			AcpSchema.McpServerHttp declared = (AcpSchema.McpServerHttp) agent.newSessions().get(0).mcpServers().get(0);
			assertThat(declared.name()).isEqualTo("finops-mcp");
			assertThat(declared.url()).startsWith("http://127.0.0.1:")
				.endsWith("/finops-mcp")
				.doesNotContain("gateway.example.com");
			assertThat(declared.headers()).isEmpty();
		}
	}

	@Test
	void aSessionsRouteStopsAnsweringWhenTheSessionCloses() throws Exception {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().sessionOperations("close").build();
				AcpHarnessClient client = connect(agent,
						withProtectedServer(tokensPerUser(new java.util.ArrayList<>()), null).build())) {

			client.prompt().session("s").user("hi").call();
			String url = declaredUrl(agent.newSessions().get(0));
			// The upstream does not exist, so a live route answers 502; what matters is
			// that it is not 404.
			assertThat(statusOf(url)).isNotEqualTo(404);

			client.sessions().close("s");

			assertThat(statusOf(url)).isEqualTo(404);
		}
	}

	@Test
	void anEphemeralTurnsRouteEndsWithTheTurn() throws Exception {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent,
						withProtectedServer(tokensPerUser(new java.util.ArrayList<>()), null).build())) {

			client.prompt("hi").call();

			assertThat(statusOf(declaredUrl(agent.newSessions().get(0)))).isEqualTo(404);
		}
	}

	@Test
	void closingTheClientStopsTheProxy() {
		String url;
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent,
						withProtectedServer(tokensPerUser(new java.util.ArrayList<>()), null).build())) {
			client.prompt().session("s").user("hi").call();
			url = declaredUrl(agent.newSessions().get(0));
		}
		assertThatThrownBy(() -> statusOf(url)).isInstanceOf(java.io.IOException.class);
	}

	@Test
	void aSessionNameOpenForOneUserIsRefusedToAnother() {
		List<org.springaicommunity.acp.harness.session.SessionPrincipal> askedFor = new java.util.concurrent.CopyOnWriteArrayList<>();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("ok").build();
				AcpHarnessClient client = connect(agent, withProtectedServer(tokensPerUser(askedFor), null).build())) {

			client.prompt()
				.session("ticket-42")
				.principal(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"))
				.user("hi")
				.call();

			assertThatThrownBy(() -> client.prompt()
				.session("ticket-42")
				.principal(org.springaicommunity.acp.harness.session.SessionPrincipal.of("bob"))
				.user("hi")
				.call()).isInstanceOf(org.springaicommunity.acp.harness.session.SessionOwnershipException.class);
			assertThatThrownBy(() -> client.openSession("ticket-42"))
				.isInstanceOf(org.springaicommunity.acp.harness.session.SessionOwnershipException.class);
			assertThat(client.prompt()
				.session("ticket-42")
				.principal(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"))
				.user("again")
				.call()
				.content()).isEqualTo("ok");
			assertThat(agent.newSessions()).hasSize(1);
			assertThat(askedFor)
				.containsExactly(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"));
		}
	}

	@Test
	void thePrincipalIsReadOnTheCallersThreadNotWhereTheStreamIsSubscribed() {
		ThreadLocal<String> signedIn = new ThreadLocal<>();
		List<org.springaicommunity.acp.harness.session.SessionPrincipal> askedFor = new java.util.concurrent.CopyOnWriteArrayList<>();
		org.springaicommunity.acp.harness.session.SessionPrincipalResolver resolver = () -> signedIn.get() == null
				? null : org.springaicommunity.acp.harness.session.SessionPrincipal.of(signedIn.get());

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("ok").build();
				AcpHarnessClient client = connect(agent,
						withProtectedServer(tokensPerUser(askedFor), resolver).build())) {

			signedIn.set("alice");
			AcpHarnessClient.AcpHarnessStream stream = client.prompt().session("s").user("hi").stream();
			signedIn.remove();

			StepVerifier
				.create(stream.events()
					.subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
					.filter(AcpHarnessEvent.Completed.class::isInstance))
				.expectNextCount(1)
				.verifyComplete();

			assertThat(askedFor)
				.containsExactly(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"));
			assertThat(client.session("s")).isNotNull()
				.extracting(org.springaicommunity.acp.harness.session.AcpHarnessSession::principal)
				.isEqualTo(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"));
		}
	}

	@Test
	void theSamePathsHoldThroughThePool() {
		List<org.springaicommunity.acp.harness.session.SessionPrincipal> askedFor = new java.util.concurrent.CopyOnWriteArrayList<>();
		ThreadLocal<String> signedIn = new ThreadLocal<>();
		org.springaicommunity.acp.harness.session.SessionPrincipalResolver resolver = () -> signedIn.get() == null
				? null : org.springaicommunity.acp.harness.session.SessionPrincipal.of(signedIn.get());
		AcpHarnessSettings settings = withProtectedServer(tokensPerUser(askedFor), resolver).build();

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("ok").build();
				AcpHarnessClient pool = new org.springaicommunity.acp.harness.client.AcpHarnessClientPool("scripted",
						settings, () -> connect(agent, settings))) {

			signedIn.set("alice");
			AcpHarnessClient.AcpHarnessStream stream = pool.prompt().session("s").user("hi").stream();
			signedIn.remove();
			StepVerifier
				.create(stream.events()
					.subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
					.filter(AcpHarnessEvent.Completed.class::isInstance))
				.expectNextCount(1)
				.verifyComplete();

			assertThatThrownBy(
					() -> pool.openSession("s", org.springaicommunity.acp.harness.session.SessionPrincipal.of("bob")))
				.isInstanceOf(org.springaicommunity.acp.harness.session.SessionOwnershipException.class);
			assertThat(askedFor)
				.containsExactly(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"));
		}
	}

	@Test
	void aLoadedSessionsServersAreRoutedForItsPrincipalToo() {
		List<org.springaicommunity.acp.harness.session.SessionPrincipal> askedFor = new java.util.concurrent.CopyOnWriteArrayList<>();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().sessionOperations("load", "resume").build();
				AcpHarnessClient client = connect(agent, withProtectedServer(tokensPerUser(askedFor), null).build())) {

			client.sessions()
				.load("a", "stored-1", org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"));
			client.sessions()
				.resume("b", "stored-2", org.springaicommunity.acp.harness.session.SessionPrincipal.of("bob"));

			assertThat(agent.attachedMcpServers()).hasSize(2).allSatisfy(servers -> {
				assertThat(servers).hasSize(1);
				assertThat(String.valueOf(servers.get(0).get("url"))).startsWith("http://127.0.0.1:")
					.doesNotContain("gateway.example.com");
			});
			assertThat(askedFor).containsExactly(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"),
					org.springaicommunity.acp.harness.session.SessionPrincipal.of("bob"));
			assertThat(client.session("a")).isNotNull()
				.extracting(org.springaicommunity.acp.harness.session.AcpHarnessSession::principal)
				.isEqualTo(org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice"));
		}
	}

	@Test
	void aForkAnswersWhileItsSourceIsMidTurnAndItsRouteEndsWithIt() throws Exception {
		AcpHarnessRuntime vouching = new ScriptedRuntime() {
			@Override
			public java.util.Set<org.springaicommunity.acp.harness.session.AcpHarnessSessions.Operation> unadvertisedOperations() {
				return java.util.Set.of(org.springaicommunity.acp.harness.session.AcpHarnessSessions.Operation.FORK);
			}
		};
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("fork", "delete", "close")
			.unadvertisedOperations("fork")
			.reply("ok")
			.promptDelay(Duration.ofMillis(500))
			.build();
				AcpHarnessClient client = AcpHarnessClientFactory.connect(vouching,
						withProtectedServer(tokensPerUser(new java.util.concurrent.CopyOnWriteArrayList<>()), null)
							.build(),
						agent.transport())) {
			var operations = client.sessions();
			assertThat(java.util.Arrays
				.stream(org.springaicommunity.acp.harness.session.AcpHarnessSessions.Operation.values())
				.filter(operations::supports)
				.map(Enum::name)).containsExactlyInAnyOrder("FORK", "DELETE", "CLOSE");
			String source = client.openSession("review").sessionId();
			var working = client.prompt().session("review").user("carry on").stream().events().collectList().toFuture();

			var fork = client.sessions().fork("review", "question");
			assertThat(client.prompt().session("question").user("why?").call().content()).isEqualTo("ok");
			assertThat(working.get(10, java.util.concurrent.TimeUnit.SECONDS)).isNotEmpty();

			assertThat(agent.forked()).containsExactly(source);
			String route = String.valueOf(agent.attachedMcpServers().get(0).get(0).get("url"));
			assertThat(statusOf(route)).isNotEqualTo(404);
			assertThat(route).isNotEqualTo(declaredUrl(agent.newSessions().get(0)));

			client.sessions().delete(fork.sessionId());

			assertThat(statusOf(route)).isEqualTo(404);
			assertThat(statusOf(declaredUrl(agent.newSessions().get(0)))).isNotEqualTo(404);
			assertThat(agent.storedSessions()).doesNotContain(fork.sessionId());
			assertThat(agent.methods()).doesNotContain("session/close");
		}
	}

	@Test
	void anAdaptersMcpWorkaroundPutsEveryHttpServerBehindTheProxyEvenWithoutCredentials() throws Exception {
		AcpHarnessRuntime withWorkaround = new ScriptedRuntime() {
			@Override
			public List<org.springaicommunity.acp.harness.mcp.McpRequestFilter> mcpRequestFilters(
					AcpHarnessSettings settings) {
				return List.of(request -> org.springaicommunity.acp.harness.mcp.McpRequestFilter.Outcome.Answer
					.json(200, "{}"));
			}
		};
		McpServerSpec server = new McpServerSpec.Http("tools", java.net.URI.create("https://tools.example.com/mcp"),
				Map.of());
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = AcpHarnessClientFactory.connect(withWorkaround,
						settings().mcpServers(List.of(server)).build(), agent.transport())) {

			client.prompt().session("s").user("hi").call();

			String url = declaredUrl(agent.newSessions().get(0));
			assertThat(url).startsWith("http://127.0.0.1:");
			assertThat(statusOf(url)).isEqualTo(200);
		}
	}

	@Test
	void aProviderThatRefusesTheUserRefusesTheSessionBeforeTheAgentHearsOfIt() {
		org.springaicommunity.acp.harness.mcp.McpCredentialsProvider notSignedIn = (server, principal) -> {
			throw new IllegalStateException(server.name() + " needs a sign-in first");
		};
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, withProtectedServer(notSignedIn, null).build())) {

			assertThatThrownBy(() -> client.openSession("s",
					org.springaicommunity.acp.harness.session.SessionPrincipal.of("alice")))
				.hasMessageContaining("needs a sign-in first");
			assertThat(agent.newSessions()).isEmpty();
			assertThat(client.session("s")).isNull();
		}
	}

	@Test
	void aThrowawayTurnThatCannotBeConfiguredReleasesItsMcpRoute() throws Exception {
		AcpHarnessSettings settings = withProtectedServer(
				tokensPerUser(new java.util.concurrent.CopyOnWriteArrayList<>()), null)
			.model("made-up")
			.onUnsupported(OnUnsupported.FAIL)
			.build();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().select("model", "model", "a", "a").build();
				AcpHarnessClient client = connect(agent, settings)) {

			assertThatThrownBy(() -> client.prompt("hi").call())
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);

			assertThat(statusOf(declaredUrl(agent.newSessions().get(0)))).isEqualTo(404);
		}
	}

	@Test
	void aNewNamedSessionThatCannotBeConfiguredLeavesNoSessionBehind() throws Exception {
		AcpHarnessSettings settings = withProtectedServer(
				tokensPerUser(new java.util.concurrent.CopyOnWriteArrayList<>()), null)
			.model("made-up")
			.onUnsupported(OnUnsupported.FAIL)
			.build();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.select("model", "model", "a", "a")
			.sessionOperations("close")
			.build(); AcpHarnessClient client = connect(agent, settings)) {

			assertThatThrownBy(() -> client.prompt().session("s").user("hi").call())
				.isInstanceOf(UnsupportedAcpHarnessOptionException.class);

			assertThat(client.session("s")).isNull();
			assertThat(statusOf(declaredUrl(agent.newSessions().get(0)))).isEqualTo(404);
			assertThat(agent.methods()).contains("session/close");
		}
	}

	@Test
	void anHttpMcpServerIsNotSentToAnAgentThatCannotTakeOne() {
		// acp-core 0.81+ refuses before session/new leaves. Every agent this library
		// supports advertises mcpCapabilities.http, so this is the failure an
		// application sees only with an agent that does not.
		McpServerSpec server = new McpServerSpec.Http("tools", java.net.URI.create("https://tools.example.com/mcp"),
				Map.of());

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().mcpOverHttp(false).build();
				AcpHarnessClient client = connect(agent, settings().mcpServers(List.of(server)).build())) {

			assertThatThrownBy(() -> client.prompt("hi").call()).hasStackTraceContaining("mcpCapabilities.http");
			assertThat(agent.newSessions()).isEmpty();
			assertThat(agent.prompts()).isZero();
		}
	}

	@Test
	void mcpServersReachSessionNewVerbatim() {
		McpServerSpec server = new McpServerSpec.Http("tools", java.net.URI.create("https://tools.example.com/mcp"),
				Map.of("Authorization", "Bearer secret"));

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				AcpHarnessClient client = connect(agent, settings().mcpServers(List.of(server)).build())) {

			client.prompt("hi").call();

			assertThat(agent.newSessions()).hasSize(1);
			assertThat(agent.newSessions().get(0).mcpServers()).hasSize(1)
				.first(org.assertj.core.api.InstanceOfAssertFactories.type(AcpSchema.McpServerHttp.class))
				.satisfies(http -> {
					assertThat(http.name()).isEqualTo("tools");
					assertThat(http.url()).isEqualTo("https://tools.example.com/mcp");
				});
			assertThat(agent.newSessions().get(0).cwd()).isEqualTo(workspace.toString());
		}
	}

	@Test
	void anMcpServerTheAgentCouldNotLoadFailsTheSessionWhenTheApplicationAsksItTo() throws java.io.IOException {
		// The failure this whole path exists for: the agent answers session/new normally
		// and says
		// nothing over the wire, so the only evidence is the line it wrote to its own
		// log.
		java.nio.file.Path logs = java.nio.file.Files.createDirectories(workspace.resolve("logs"));
		java.nio.file.Files.writeString(logs.resolve("agent.log"), "FAILED finops-mcp refused the connection\n");

		McpServerSpec server = new McpServerSpec.Http("finops-mcp",
				java.net.URI.create("https://tools.example.com/mcp"), Map.of());
		AcpHarnessSettings settings = settings().mcpServers(List.of(server))
			.mcp(new org.springaicommunity.acp.harness.config.McpSettings(
					org.springaicommunity.acp.harness.config.McpSettings.OnServerFailure.FAIL, Duration.ofSeconds(2)))
			.build();

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().build();
				org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher = watcher(logs);
				AcpHarnessClient client = connect(agent, settings, watcher)) {

			assertThatThrownBy(() -> client.prompt().session("s").user("hi").call()).hasMessageContaining("finops-mcp")
				.hasMessageContaining("refused the connection");
			assertThat(client.notices()).isNotEmpty();
		}
	}

	/** Loading, resuming and forking hand the servers over too, and can fail to. */
	@Test
	void anMcpServerTheAgentCouldNotLoadFailsALoadedSessionToo() throws java.io.IOException {
		java.nio.file.Path logs = java.nio.file.Files.createDirectories(workspace.resolve("logs"));
		java.nio.file.Files.writeString(logs.resolve("agent.log"), "FAILED finops-mcp refused the connection\n");
		McpServerSpec server = new McpServerSpec.Http("finops-mcp",
				java.net.URI.create("https://tools.example.com/mcp"), Map.of());
		AcpHarnessSettings settings = settings().mcpServers(List.of(server))
			.mcp(new org.springaicommunity.acp.harness.config.McpSettings(
					org.springaicommunity.acp.harness.config.McpSettings.OnServerFailure.FAIL, Duration.ofSeconds(2)))
			.build();

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.sessionOperations("load", "close")
			.storedSessions("stored-1")
			.build();
				org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher = watcher(logs);
				AcpHarnessClient client = connect(agent, settings, watcher)) {

			assertThatThrownBy(() -> client.sessions().load("s", "stored-1")).hasMessageContaining("finops-mcp");

			assertThat(client.session("s")).isNull();
			assertThat(agent.methods()).contains("session/load", "session/close");
		}
	}

	@Test
	void aFailureAboutSomeOtherServerDoesNotFailThisSession() throws java.io.IOException {
		java.nio.file.Path logs = java.nio.file.Files.createDirectories(workspace.resolve("logs"));
		java.nio.file.Files.writeString(logs.resolve("agent.log"), "FAILED some-other-mcp refused the connection\n");

		McpServerSpec server = new McpServerSpec.Http("finops-mcp",
				java.net.URI.create("https://tools.example.com/mcp"), Map.of());
		AcpHarnessSettings settings = settings().mcpServers(List.of(server))
			.mcp(new org.springaicommunity.acp.harness.config.McpSettings(
					org.springaicommunity.acp.harness.config.McpSettings.OnServerFailure.FAIL, Duration.ofMillis(250)))
			.build();

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("done").build();
				org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher = watcher(logs);
				AcpHarnessClient client = connect(agent, settings, watcher)) {

			assertThat(client.prompt().session("s").user("hi").call().content()).isEqualTo("done");
		}
	}

	@Test
	void theDefaultIsToOpenTheSessionAndLetTheApplicationReadTheNotice() throws java.io.IOException {
		java.nio.file.Path logs = java.nio.file.Files.createDirectories(workspace.resolve("logs"));
		java.nio.file.Files.writeString(logs.resolve("agent.log"), "FAILED finops-mcp refused the connection\n");

		McpServerSpec server = new McpServerSpec.Http("finops-mcp",
				java.net.URI.create("https://tools.example.com/mcp"), Map.of());

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("done").build();
				org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher = watcher(logs);
				AcpHarnessClient client = connect(agent, settings().mcpServers(List.of(server)).build(), watcher)) {
			watcher.poll();

			assertThat(client.prompt().session("s").user("hi").call().content()).isEqualTo("done");
			assertThat(client.notices()).singleElement()
				.satisfies(notice -> assertThat(notice.subject()).isEqualTo("finops-mcp"));
		}
	}

	@Test
	void anAgentThatReportsNothingOpensTheSessionEvenUnderFail() throws java.io.IOException {
		java.nio.file.Path logs = java.nio.file.Files.createDirectories(workspace.resolve("logs"));

		McpServerSpec server = new McpServerSpec.Http("finops-mcp",
				java.net.URI.create("https://tools.example.com/mcp"), Map.of());
		AcpHarnessSettings settings = settings().mcpServers(List.of(server))
			.mcp(new org.springaicommunity.acp.harness.config.McpSettings(
					org.springaicommunity.acp.harness.config.McpSettings.OnServerFailure.FAIL, Duration.ofMillis(250)))
			.build();

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().reply("done").build();
				org.springaicommunity.acp.harness.process.AcpHarnessLogWatcher watcher = watcher(logs);
				AcpHarnessClient client = connect(agent, settings, watcher)) {

			// Silence is the normal case, and nothing here infers a failure from it.
			assertThat(client.prompt().session("s").user("hi").call().content()).isEqualTo("done");
			assertThat(client.notices()).isEmpty();
		}
	}

}
