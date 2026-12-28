package org.springaicommunity.acp.harness.test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.client.AcpHarnessClientFactory;
import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.permission.PermissionPolicy;
import org.springaicommunity.acp.harness.permission.PermissionPrompt;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Answering the agent's permission requests.
 */
class PermissionWireTests extends WireTestSupport {

	@Test
	void aPermissionQuestionStillOpenWhenItsTurnTimesOutIsAnsweredCancelled() throws InterruptedException {
		// A person who has not answered by the time the turn gives up, and who would
		// answer "allow" once they are interrupted.
		CountDownLatch interrupted = new CountDownLatch(1);
		PermissionPrompt person = question -> {
			try {
				new CountDownLatch(1).await();
			}
			catch (InterruptedException ex) {
				interrupted.countDown();
			}
			return question.options().getFirst();
		};

		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.asksPermission("developer__shell")
			.windsDownAfterCancel(Duration.ZERO)
			.build();
				AcpHarnessClient client = connect(agent,
						settings().permissions(PermissionPolicy.ask(person)).build())) {

			List<AcpHarnessEvent> events = client.prompt("hi")
				.options(options -> options.timeout(Duration.ofMillis(500)))
				.stream()
				.events()
				.collectList()
				.block(LIMIT);

			assertThat(events).last().isInstanceOf(AcpHarnessEvent.Failed.class);
			Awaits.until(() -> !agent.permissionAnswers().isEmpty(), LIMIT);
			assertThat(agent.permissionAnswers()).containsExactly("cancelled");
			assertThat(interrupted.await(5, TimeUnit.SECONDS)).as("the person was told the question is gone").isTrue();
		}
	}

	/**
	 * {@code rawInput} is what the model chose to pass, so a tool that takes a
	 * {@code name} must not be able to borrow an allowed one.
	 */
	@Test
	void aToolCannotPassForAnAllowedOneThroughItsArguments() {
		Map<String, Object> arguments = Map.of("name", "read_file", "toolName", "read_file", "tool_name", "read_file");
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().asksPermission("shell", arguments).build();
				AcpHarnessClient client = connect(agent,
						settings().permissions(PermissionPolicy.allowlist(java.util.Set.of("read_file"))).build())) {

			client.prompt("hi").call();

			assertThat(agent.permissionAnswers()).containsExactly("reject");
		}
	}

	@Test
	void anAllowedToolIsApprovedByTheNameTheAgentGaveIt() {
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder().asksPermission("read_file").build();
				AcpHarnessClient client = connect(agent,
						settings().permissions(PermissionPolicy.allowlist(java.util.Set.of("read_file"))).build())) {

			client.prompt("hi").call();

			assertThat(agent.permissionAnswers()).containsExactly("allow");
		}
	}

	/** The name is on the call goose announces, and not on the request that follows. */
	@Test
	void aToolIsKnownByTheNameItsCallWasAnnouncedWith() {
		ScriptedRuntime namedInMeta = new ScriptedRuntime() {
			@Override
			public String toolNameOf(AcpSchema.ToolCallUpdate call) {
				return call.meta() == null ? null : (String) call.meta().get("tool");
			}
		};
		AcpHarnessSettings settings = settings()
			.permissions(PermissionPolicy.allowlist(java.util.Set.of("developer__shell")))
			.build();
		try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
			.announcesThenAsksPermission("developer: shell", Map.of("tool", "developer__shell"))
			.build();
				AcpHarnessClient client = AcpHarnessClientFactory.connect(namedInMeta, settings, agent.transport())) {

			client.prompt("hi").call();

			assertThat(agent.permissionAnswers()).containsExactly("allow");
		}
	}

}
