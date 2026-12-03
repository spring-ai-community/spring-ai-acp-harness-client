package org.springaicommunity.acp.harness.turn;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;

import com.agentclientprotocol.sdk.spec.AcpSchema;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Message boundaries. goose 1.61.1, codex-acp 2.13.0 and OpenCode 2.4.4, asked to say
 * what they were about to do and then read a file, each sent a message, the tool call,
 * then a second message with a new {@code messageId} and no leading whitespace.
 */
class UpdateMappingTests {

	@Test
	void aMessageAfterAToolCallStartsANewParagraph() {
		String answer = joined(new UpdateMapping(null, null), text("I'll read notes.txt", "m1"), text(".", "m1"),
				toolCall("t1"), text("the answer", "m2"), text(" is 42", "m2"));

		assertThat(answer).isEqualTo("I'll read notes.txt.\n\nthe answer is 42");
	}

	@Test
	void aNewMessageIdStartsANewParagraphWithoutAToolCall() {
		assertThat(joined(new UpdateMapping(null, null), text("First.", "m1"), text("Second.", "m2")))
			.isEqualTo("First.\n\nSecond.");
	}

	@Test
	void chunksOfOneMessageAreNeverSeparatedEvenAcrossAToolCall() {
		assertThat(joined(new UpdateMapping(null, null), text("Reading", "m1"), toolCall("t1"), text(" done", "m1")))
			.isEqualTo("Reading done");
	}

	@Test
	void withoutMessageIdsTextThatResumesAfterAToolCallIsANewMessage() {
		assertThat(joined(new UpdateMapping(null, null), text("I'll read it", null), text(".", null), toolCall("t1"),
				text("the answer is 42", null)))
			.isEqualTo("I'll read it.\n\nthe answer is 42");
	}

	@Test
	void theFirstMessageIsNeverPrefixedEvenAfterAToolCall() {
		assertThat(joined(new UpdateMapping(null, null), toolCall("t1"), text("the answer is 42", "m2")))
			.isEqualTo("the answer is 42");
	}

	@Test
	void thoughtsAndTextAreSeparatedIndependently() {
		UpdateMapping mapping = new UpdateMapping(null, null);

		AcpHarnessEvent thought = mapping.map(new AcpSchema.AgentThoughtChunk(new AcpSchema.TextContent("hmm"), "r1"));
		AcpHarnessEvent first = mapping.map(text("Answer", "m1"));
		AcpHarnessEvent second = mapping.map(new AcpSchema.AgentThoughtChunk(new AcpSchema.TextContent("again"), "r2"));

		assertThat(thought).isEqualTo(new AcpHarnessEvent.Thought("hmm"));
		assertThat(first).isEqualTo(new AcpHarnessEvent.Text("Answer"));
		assertThat(second).isEqualTo(new AcpHarnessEvent.Thought("\n\nagain"));
	}

	@Test
	void aChunkASubagentWroteNeitherAppearsNorStartsAMessage() {
		UpdateMapping mapping = new UpdateMapping(null,
				chunk -> chunk instanceof AcpSchema.AgentMessageChunk c && "sub".equals(c.messageId()));

		assertThat(joined(mapping, text("Delegating", "m1"), text("subagent words", "sub"), text(" now", "m1")))
			.isEqualTo("Delegating now");
	}

	private static String joined(UpdateMapping mapping, AcpSchema.SessionUpdate... updates) {
		List<String> texts = new ArrayList<>();
		for (AcpSchema.SessionUpdate update : updates) {
			if (mapping.map(update) instanceof AcpHarnessEvent.Text t) {
				texts.add(t.text());
			}
		}
		return String.join("", texts);
	}

	private static AcpSchema.AgentMessageChunk text(String text, String messageId) {
		return new AcpSchema.AgentMessageChunk(new AcpSchema.TextContent(text), messageId);
	}

	private static AcpSchema.ToolCall toolCall(String id) {
		return new AcpSchema.ToolCall("tool_call", Objects.requireNonNull(id), "read", null, AcpSchema.ToolKind.READ,
				AcpSchema.ToolCallStatus.PENDING, List.of(), List.of(), null, null, null);
	}

}
