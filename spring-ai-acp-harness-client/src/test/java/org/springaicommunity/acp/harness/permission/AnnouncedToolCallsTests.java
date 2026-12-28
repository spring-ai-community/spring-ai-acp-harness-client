package org.springaicommunity.acp.harness.permission;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;

class AnnouncedToolCallsTests {

	private static final Map<String, Object> META = Map.of("tool", "developer__shell");

	private final AnnouncedToolCalls calls = new AnnouncedToolCalls();

	@Test
	void whatTheRequestLeavesOutComesFromTheAnnouncedCall() {
		announce("s1", "call-1", "shell", META);

		AcpSchema.ToolCallUpdate completed = calls.complete(request("s1", "call-1", null, null));

		assertThat(completed.name()).isEqualTo("shell");
		assertThat(completed.meta()).isEqualTo(META);
		assertThat(completed.title()).isEqualTo("Run");
	}

	@Test
	void whatTheRequestSaysWins() {
		announce("s1", "call-1", "shell", META);

		AcpSchema.ToolCallUpdate completed = calls
			.complete(request("s1", "call-1", "edit", Map.of("tool", "developer__edit")));

		assertThat(completed.name()).isEqualTo("edit");
		assertThat(completed.meta()).containsEntry("tool", "developer__edit");
	}

	@Test
	void anotherCallOrAnotherSessionLendsNoName() {
		announce("s1", "call-1", "shell", META);

		assertThat(calls.complete(request("s1", "call-2", null, null)).name()).isNull();
		assertThat(calls.complete(request("s2", "call-1", null, null)).name()).isNull();
	}

	@Test
	void aFinishedCallIsForgotten() {
		announce("s1", "call-1", "shell", META);
		calls.observe(
				new AcpSchema.SessionNotification("s1", new AcpSchema.ToolCallUpdateNotification("tool_call_update",
						"call-1", null, null, null, AcpSchema.ToolCallStatus.COMPLETED, null, null, null, null, null)));

		assertThat(calls.complete(request("s1", "call-1", null, null)).name()).isNull();
	}

	private void announce(String session, String id, String name, Map<String, Object> meta) {
		calls.observe(new AcpSchema.SessionNotification(session,
				new AcpSchema.ToolCall("tool_call", id, "Run", name, null, null, null, null, null, null, meta)));
	}

	private static AcpSchema.RequestPermissionRequest request(String session, String id, String name,
			Map<String, Object> meta) {
		return new AcpSchema.RequestPermissionRequest(session,
				new AcpSchema.ToolCallUpdate(id, "Run", name, null, null, null, null, null, null, meta), List.of());
	}

}
