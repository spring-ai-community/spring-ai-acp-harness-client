package org.springaicommunity.acp.harness.agent;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class AcpHarnessAgentEventCodecTests {

	private final AcpHarnessAgentEventCodec codec = new AcpHarnessAgentEventCodec();

	private final JsonMapper json = new JsonMapper();

	@Test
	void roundTripsThroughJson() {
		List<AcpHarnessEvent> events = List.of(
				new AcpHarnessEvent.ToolCallStarted("call-1", "Run the tests", AcpSchema.ToolKind.EXECUTE),
				new AcpHarnessEvent.ToolCallStarted("call-2", null, null, AcpSchema.ToolCallStatus.IN_PROGRESS),
				new AcpHarnessEvent.ToolCallUpdated("call-1", AcpSchema.ToolCallStatus.COMPLETED, null),
				new AcpHarnessEvent.ToolCallUpdated("call-2", null, null),
				new AcpHarnessEvent.PlanUpdated(List.of(
						new AcpSchema.PlanEntry("Add the endpoint", AcpSchema.PlanEntryPriority.HIGH,
								AcpSchema.PlanEntryStatus.COMPLETED),
						new AcpSchema.PlanEntry("Test it", AcpSchema.PlanEntryPriority.MEDIUM,
								AcpSchema.PlanEntryStatus.PENDING))),
				new AcpHarnessEvent.PlanUpdated(List.of()), new AcpHarnessEvent.UsageUpdated(1200, 200000, 0.42, "USD"),
				new AcpHarnessEvent.UsageUpdated(10, 0, null, null), new AcpHarnessEvent.ModeChanged("plan"));

		for (AcpHarnessEvent event : events) {
			AcpHarnessAgentEventCodec.Encoded encoded = this.codec
				.encode(new AcpHarnessAgentEvent("delegate/coder", "goose", event));
			assertThat(encoded).isNotNull();
			assertThat(encoded.data()).containsEntry("v", AcpHarnessAgentEventCodec.VERSION)
				.containsEntry("runtime", "goose");

			Map<String, Object> read = this.json.readValue(this.json.writeValueAsString(encoded.data()),
					new TypeReference<Map<String, Object>>() {
					});
			assertThat(this.codec.decode(encoded.type(), read, "implement"))
				.isEqualTo(new AcpHarnessAgentEvent("implement", "goose", event));
		}
	}

	@Test
	void writesAcpsOwnSpellingsAndLeavesOutWhatIsAbsent() {
		AcpHarnessAgentEventCodec.Encoded started = this.codec
			.encode(new AcpHarnessAgentEvent("", "codex", new AcpHarnessEvent.ToolCallStarted("call-1", null,
					AcpSchema.ToolKind.READ, AcpSchema.ToolCallStatus.IN_PROGRESS)));
		assertThat(started).isEqualTo(new AcpHarnessAgentEventCodec.Encoded(AcpHarnessAgentEventCodec.TOOL_CALL_STARTED,
				Map.of("v", 1, "runtime", "codex", "id", "call-1", "kind", "read", "status", "in_progress")));

		AcpHarnessAgentEventCodec.Encoded usage = this.codec
			.encode(new AcpHarnessAgentEvent("", "goose", new AcpHarnessEvent.UsageUpdated(10, 100, null, null)));
		assertThat(usage).isNotNull();
		assertThat(usage.data()).containsOnlyKeys("v", "runtime", "contextUsed", "contextSize");
	}

	@Test
	void leavesOutTextThoughtsConfigurationAndTheTurnsEnd() {
		for (AcpHarnessEvent event : List.of(new AcpHarnessEvent.Text("hi"), new AcpHarnessEvent.Thought("hmm"),
				new AcpHarnessEvent.ConfigChanged(List.of()),
				new AcpHarnessEvent.Completed(AcpSchema.StopReason.END_TURN),
				new AcpHarnessEvent.Failed(new IllegalStateException("gone")))) {
			assertThat(this.codec.encode(new AcpHarnessAgentEvent("p", "goose", event))).isNull();
		}
	}

	@Test
	void leavesOutAToolCallsContent() {
		AcpHarnessAgentEventCodec.Encoded encoded = this.codec.encode(new AcpHarnessAgentEvent("", "goose",
				new AcpHarnessEvent.ToolCallUpdated("call-1", AcpSchema.ToolCallStatus.COMPLETED,
						List.of(new AcpSchema.ToolCallContentBlock("content",
								new AcpSchema.TextContent("4,000 lines of output"))))));
		assertThat(encoded).isNotNull();
		assertThat(encoded.data()).containsOnlyKeys("v", "runtime", "id", "status");
	}

	@Test
	void skipsTypesAndVersionsItDoesNotRead() {
		assertThat(this.codec.decode("model.text-delta", Map.of("v", 1, "text", "x"), "p")).isNull();
		assertThat(this.codec.decode(AcpHarnessAgentEventCodec.MODE,
				Map.of("v", 2, "runtime", "goose", "modeId", "plan"), "p"))
			.isNull();
		assertThat(this.codec.decode(AcpHarnessAgentEventCodec.MODE, Map.of("runtime", "goose", "modeId", "plan"), "p"))
			.isNull();
	}

	@Test
	void refusesAnEventLackingARequiredField() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.codec.decode(AcpHarnessAgentEventCodec.TOOL_CALL_STARTED,
					Map.of("v", 1, "runtime", "goose", "status", "pending"), "p"))
			.withMessageContaining("'id'");
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.codec.decode(AcpHarnessAgentEventCodec.MODE, Map.of("v", 1, "modeId", "plan"), "p"))
			.withMessageContaining("'runtime'");
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.codec.decode(AcpHarnessAgentEventCodec.USAGE,
					Map.of("v", 1, "runtime", "goose", "contextUsed", 10), "p"))
			.withMessageContaining("'contextSize'");
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.codec.decode(AcpHarnessAgentEventCodec.PLAN,
					Map.of("v", 1, "runtime", "goose", "entries", List.of(Map.of("content", "Test it"))), "p"))
			.withMessageContaining("'priority'");
	}

	@Test
	void knowsItsOwnTypes() {
		assertThat(AcpHarnessAgentEventCodec.isOwnType(AcpHarnessAgentEventCodec.PLAN)).isTrue();
		assertThat(AcpHarnessAgentEventCodec.isOwnType("model.text-delta")).isFalse();
	}

}
