package org.springaicommunity.acp.harness.turn;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.event.AcpHarnessEventMapper;
import org.springaicommunity.acp.harness.turn.AcpHarnessTurn.PlanTool;
import org.springaicommunity.acp.harness.turn.AcpHarnessTurn.Subagents;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * Maps one stream of {@code session/update}s onto {@link AcpHarnessEvent}, with what the
 * runtime knows about its agent applied: a plan kept in a tool, and chunks a subagent
 * wrote.
 *
 * <p>
 * Stateful, so one per stream: a turn has its own, and so does what a session receives
 * between turns. The state is the tool calls reported as the plan, whose updates are then
 * dropped, and where the last message ended, so the next one starts a new paragraph.
 */
public final class UpdateMapping {

	private static final Logger logger = LoggerFactory.getLogger(UpdateMapping.class);

	private final PlanTool planTool;

	private final Subagents subagents;

	private final Set<String> planCalls = ConcurrentHashMap.newKeySet();

	private final Messages text = new Messages();

	private final Messages thoughts = new Messages();

	public UpdateMapping(@Nullable PlanTool planTool, @Nullable Subagents subagents) {
		this.planTool = planTool == null ? PlanTool.NONE : planTool;
		this.subagents = subagents == null ? Subagents.NONE : subagents;
	}

	/**
	 * Maps one update.
	 *
	 * <p>
	 * A tool call {@link #planTool} recognises becomes
	 * {@link AcpHarnessEvent.PlanUpdated} in place of
	 * {@link AcpHarnessEvent.ToolCallStarted}, and the updates that follow it —
	 * "completed", with the tool's acknowledgement as content — are dropped, so a caller
	 * sees the plan change and not the bookkeeping behind it. A message or thought chunk
	 * {@link #subagents} says a subagent wrote is dropped, so it is not appended to the
	 * agent's answer. Anything the mapper drops, a replayed call included, stays dropped.
	 *
	 * <p>
	 * The first chunk of a second or later message starts with a blank line, so a caller
	 * that joins the turn's text gets paragraphs rather than "I'll read the file.the
	 * answer is 42". goose, Codex and OpenCode all say what they are about to do, run a
	 * tool, then answer, as separate messages with no whitespace between them. A message
	 * starts where the chunk's {@code messageId} changes; for an agent that sends none,
	 * where text resumes after a tool call.
	 *
	 * <p>
	 * A recogniser that throws is treated as one that did not recognise the update: this
	 * runs on the transport's inbound thread, and an update that cannot be read is still
	 * worth reporting as what it is.
	 * @return the event, or null when the update carries nothing a caller needs
	 */
	public @Nullable AcpHarnessEvent map(AcpSchema.SessionUpdate update) {
		AcpHarnessEvent event = AcpHarnessEventMapper.map(update);
		if (event == null) {
			return null;
		}
		if ((event instanceof AcpHarnessEvent.Text || event instanceof AcpHarnessEvent.Thought)
				&& writtenBySubagent(update)) {
			return null;
		}
		if (event instanceof AcpHarnessEvent.Text t) {
			return new AcpHarnessEvent.Text(text.next(messageId(update), t.text()));
		}
		if (event instanceof AcpHarnessEvent.Thought t) {
			return new AcpHarnessEvent.Thought(thoughts.next(messageId(update), t.text()));
		}
		if (update instanceof AcpSchema.ToolCall call) {
			text.toolCalled();
			thoughts.toolCalled();
			List<AcpSchema.PlanEntry> plan = planOf(call);
			if (plan != null) {
				if (call.toolCallId() != null) {
					planCalls.add(call.toolCallId());
				}
				return new AcpHarnessEvent.PlanUpdated(List.copyOf(plan));
			}
		}
		else if (update instanceof AcpSchema.ToolCallUpdateNotification updated
				&& planCalls.contains(updated.toolCallId())) {
			return null;
		}
		return event;
	}

	private @Nullable List<AcpSchema.PlanEntry> planOf(AcpSchema.ToolCall call) {
		try {
			return planTool.planOf(call);
		}
		catch (RuntimeException ex) {
			logger.debug("Could not read a plan from tool call {}", call.toolCallId(), ex);
			return null;
		}
	}

	private boolean writtenBySubagent(AcpSchema.SessionUpdate chunk) {
		try {
			return subagents.wrote(chunk);
		}
		catch (RuntimeException ex) {
			logger.debug("Could not tell whether a subagent wrote a chunk", ex);
			return false;
		}
	}

	private static @Nullable String messageId(AcpSchema.SessionUpdate chunk) {
		return switch (chunk) {
			case AcpSchema.AgentMessageChunk c -> c.messageId();
			case AcpSchema.AgentThoughtChunk c -> c.messageId();
			default -> null;
		};
	}

	/**
	 * Where one stream of chunks, text or thoughts, has got to.
	 */
	private static final class Messages {

		private static final String PARAGRAPH = "\n\n";

		private boolean started;

		private @Nullable String lastId;

		private boolean toolSinceLast;

		/**
		 * @return the chunk, after a blank line when it begins a new message
		 */
		synchronized String next(@Nullable String messageId, String chunk) {
			boolean newMessage = started
					&& (messageId != null && lastId != null ? !messageId.equals(lastId) : toolSinceLast);
			started = true;
			lastId = messageId;
			toolSinceLast = false;
			return newMessage ? PARAGRAPH + chunk : chunk;
		}

		synchronized void toolCalled() {
			toolSinceLast = true;
		}

	}

}
