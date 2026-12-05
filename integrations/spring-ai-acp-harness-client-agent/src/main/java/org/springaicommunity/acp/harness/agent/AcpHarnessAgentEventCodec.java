package org.springaicommunity.acp.harness.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * Encodes an {@link AcpHarnessAgentEvent} as JSON values, and back: for an ACP agent's
 * activity that leaves the process, to a browser or from an A2A server to its client.
 *
 * <p>
 * An event becomes a type and a map of JSON values (strings, numbers, lists and maps),
 * ready for any JSON library or for a data part of an A2A message, version
 * {@value #VERSION}:
 *
 * <table>
 * <caption>Encoded events</caption>
 * <tr>
 * <th>Type</th>
 * <th>Data</th>
 * </tr>
 * <tr>
 * <td>{@value #TOOL_CALL_STARTED}</td>
 * <td>{@code id, title?, kind?, status}</td>
 * </tr>
 * <tr>
 * <td>{@value #TOOL_CALL_UPDATED}</td>
 * <td>{@code id, status?}</td>
 * </tr>
 * <tr>
 * <td>{@value #PLAN}</td>
 * <td>{@code entries: [{content, priority, status}]}</td>
 * </tr>
 * <tr>
 * <td>{@value #USAGE}</td>
 * <td>{@code contextUsed, contextSize, costAmount?, costCurrency?}</td>
 * </tr>
 * <tr>
 * <td>{@value #MODE}</td>
 * <td>{@code modeId}</td>
 * </tr>
 * </table>
 *
 * <p>
 * Every event also carries {@code v}, the version, and {@code runtime}, the runtime id.
 * Enumerated values are ACP's own spellings ({@code in_progress}, {@code execute}). A key
 * marked {@code ?} is left out when the event has no value for it. The path of the event
 * is not encoded: whoever decodes it decides where it belongs.
 *
 * <p>
 * Not encoded, so {@link #encode} answers null:
 * <ul>
 * <li>text and thoughts, which {@link AcpHarnessAgent} publishes as model frames, not as
 * these events;</li>
 * <li>a tool call's content (diffs, terminal output), which can be large and belongs to
 * the agent's workspace: a {@link AcpHarnessEvent.ToolCallUpdated} is encoded without
 * it;</li>
 * <li>configuration changes, and the terminal events, which end the turn and with it the
 * agent's invocation.</li>
 * </ul>
 *
 * <p>
 * The version changes only when a field of an existing type changes meaning or is
 * removed; a new optional field or a new type does not change it. {@link #decode} answers
 * null for a type or a version it does not read, so a reader skips what a newer writer
 * sends.
 */
public final class AcpHarnessAgentEventCodec {

	/** The version written in {@code v}, and the only one {@link #decode} reads. */
	public static final int VERSION = 1;

	/** A tool call was announced. */
	public static final String TOOL_CALL_STARTED = "acp.tool-call.started";

	/** A tool call's status changed. */
	public static final String TOOL_CALL_UPDATED = "acp.tool-call.updated";

	/** The agent's plan, replacing any earlier one. */
	public static final String PLAN = "acp.plan";

	/** The session's context window, and cost when the agent says. */
	public static final String USAGE = "acp.usage";

	/** The session's mode changed. */
	public static final String MODE = "acp.mode";

	/**
	 * An event as JSON values.
	 *
	 * @param type what the event is, one of this codec's types
	 * @param data the event's fields, as strings, numbers, lists and maps
	 */
	public record Encoded(String type, Map<String, Object> data) {

		public Encoded {
			data = Map.copyOf(data);
		}

	}

	/**
	 * Encode an event, or answer null for an event that is not encoded.
	 * @param event the event to encode
	 * @return the encoded event, or null for text, thoughts, configuration changes and
	 * the terminal events
	 */
	public @Nullable Encoded encode(AcpHarnessAgentEvent event) {
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("v", VERSION);
		data.put("runtime", event.runtimeId());
		String type = switch (event.event()) {
			case AcpHarnessEvent.ToolCallStarted started -> {
				data.put("id", started.id());
				putIfPresent(data, "title", started.title());
				putIfPresent(data, "kind", (started.kind() != null) ? started.kind().value() : null);
				data.put("status", started.status().value());
				yield TOOL_CALL_STARTED;
			}
			case AcpHarnessEvent.ToolCallUpdated updated -> {
				data.put("id", updated.id());
				putIfPresent(data, "status", (updated.status() != null) ? updated.status().value() : null);
				yield TOOL_CALL_UPDATED;
			}
			case AcpHarnessEvent.PlanUpdated plan -> {
				data.put("entries", plan.entries().stream().map(AcpHarnessAgentEventCodec::entry).toList());
				yield PLAN;
			}
			case AcpHarnessEvent.UsageUpdated usage -> {
				data.put("contextUsed", usage.contextUsed());
				data.put("contextSize", usage.contextSize());
				putIfPresent(data, "costAmount", usage.costAmount());
				putIfPresent(data, "costCurrency", usage.costCurrency());
				yield USAGE;
			}
			case AcpHarnessEvent.ModeChanged mode -> {
				data.put("modeId", mode.modeId());
				yield MODE;
			}
			case AcpHarnessEvent.Text text -> null;
			case AcpHarnessEvent.Thought thought -> null;
			case AcpHarnessEvent.ConfigChanged config -> null;
			case AcpHarnessEvent.Completed completed -> null;
			case AcpHarnessEvent.Failed failed -> null;
		};
		return (type != null) ? new Encoded(type, data) : null;
	}

	/**
	 * Decode an event this codec encoded.
	 * @param encoded the event, its data as read from JSON: numbers may come back as any
	 * {@link Number}
	 * @param path the path of the decoded event, typically the reader's own
	 * @return the event, or null when the type or the version is not one this codec reads
	 * @throws IllegalArgumentException if a field the type requires is missing
	 */
	public @Nullable AcpHarnessAgentEvent decode(Encoded encoded, String path) {
		return decode(encoded.type(), encoded.data(), path);
	}

	/**
	 * Decode an event this codec encoded.
	 * @param type the event's type
	 * @param data the event's data as read from JSON: numbers may come back as any
	 * {@link Number}
	 * @param path the path of the decoded event, typically the reader's own
	 * @return the event, or null when the type or the version is not one this codec reads
	 * @throws IllegalArgumentException if a field the type requires is missing
	 */
	public @Nullable AcpHarnessAgentEvent decode(String type, Map<String, ?> data, String path) {
		if (!isOwnType(type) || !(data.get("v") instanceof Number version) || version.intValue() != VERSION) {
			return null;
		}
		AcpHarnessEvent event = switch (type) {
			case TOOL_CALL_STARTED -> new AcpHarnessEvent.ToolCallStarted(required(data, "id"), text(data, "title"),
					(text(data, "kind") != null) ? AcpSchema.ToolKind.of(required(data, "kind")) : null,
					AcpSchema.ToolCallStatus.of(required(data, "status")));
			case TOOL_CALL_UPDATED -> new AcpHarnessEvent.ToolCallUpdated(required(data, "id"),
					(text(data, "status") != null) ? AcpSchema.ToolCallStatus.of(required(data, "status")) : null,
					null);
			case PLAN -> new AcpHarnessEvent.PlanUpdated(entries(data.get("entries")));
			case USAGE -> new AcpHarnessEvent.UsageUpdated(number(data, "contextUsed").longValue(),
					number(data, "contextSize").longValue(),
					(data.get("costAmount") instanceof Number cost) ? cost.doubleValue() : null,
					text(data, "costCurrency"));
			default -> new AcpHarnessEvent.ModeChanged(required(data, "modeId"));
		};
		return new AcpHarnessAgentEvent(path, required(data, "runtime"), event);
	}

	/**
	 * Whether a type is one this codec encodes, whatever its version.
	 * @param type an event's type
	 * @return whether the type is one of this codec's
	 */
	public static boolean isOwnType(String type) {
		return switch (type) {
			case TOOL_CALL_STARTED, TOOL_CALL_UPDATED, PLAN, USAGE, MODE -> true;
			default -> false;
		};
	}

	private static Map<String, Object> entry(AcpSchema.PlanEntry entry) {
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("content", entry.content());
		data.put("priority", entry.priority().value());
		data.put("status", entry.status().value());
		return data;
	}

	private static List<AcpSchema.PlanEntry> entries(@Nullable Object value) {
		if (!(value instanceof List<?> list)) {
			throw new IllegalArgumentException("Encoded plan lacks 'entries'");
		}
		List<AcpSchema.PlanEntry> entries = new ArrayList<>();
		for (Object item : list) {
			if (!(item instanceof Map<?, ?> map)) {
				throw new IllegalArgumentException("Encoded plan entry is not an object");
			}
			entries.add(new AcpSchema.PlanEntry(planField(map, "content"),
					AcpSchema.PlanEntryPriority.of(planField(map, "priority")),
					AcpSchema.PlanEntryStatus.of(planField(map, "status"))));
		}
		return entries;
	}

	private static String planField(Map<?, ?> entry, String key) {
		Object value = entry.get(key);
		if (value == null) {
			throw new IllegalArgumentException("Encoded plan entry lacks '" + key + "'");
		}
		return value.toString();
	}

	private static void putIfPresent(Map<String, Object> data, String key, @Nullable Object value) {
		if (value != null) {
			data.put(key, value);
		}
	}

	private static @Nullable String text(Map<String, ?> data, String key) {
		Object value = data.get(key);
		return (value != null) ? value.toString() : null;
	}

	private static String required(Map<String, ?> data, String key) {
		String value = text(data, key);
		if (value == null) {
			throw new IllegalArgumentException("Encoded event lacks '" + key + "'");
		}
		return value;
	}

	private static Number number(Map<String, ?> data, String key) {
		if (!(data.get(key) instanceof Number number)) {
			throw new IllegalArgumentException("Encoded event lacks '" + key + "'");
		}
		return number;
	}

}
