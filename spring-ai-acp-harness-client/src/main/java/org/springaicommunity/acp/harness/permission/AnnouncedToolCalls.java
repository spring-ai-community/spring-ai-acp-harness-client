package org.springaicommunity.acp.harness.permission;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.agentclientprotocol.sdk.spec.AcpSchema;

/**
 * The tool calls an agent has announced and not finished, so that a permission request
 * can be read together with the call it is about.
 *
 * <p>
 * ACP has a permission request carry its tool call as an <em>update</em>: what it leaves
 * out is what the {@code tool_call} of the same id already said. Goose leaves out the
 * tool's name. Its {@code tool_call} has it in {@code _meta}, and the request that
 * follows has only a title and the arguments.
 *
 * <p>
 * The SDK calls a request's handler only once every notification that arrived before it
 * has been handled, so the announcement is always here first. A request about a call
 * nobody announced is returned as it came.
 */
public final class AnnouncedToolCalls {

	/**
	 * Enough for any number of calls in flight, and a bound on the ones an agent never
	 * reports finished. A forgotten call costs a name, never a wrong one.
	 */
	private static final int LIMIT = 1000;

	private final Map<Key, Announced> calls = new LinkedHashMap<>() {
		@Override
		protected boolean removeEldestEntry(Map.Entry<Key, Announced> eldest) {
			return size() > LIMIT;
		}
	};

	private record Key(String sessionId, String toolCallId) {
	}

	private record Announced(@Nullable String name, @Nullable Map<String, Object> meta) {
	}

	/** Notes what {@code notification} says about a tool call, if it is about one. */
	public synchronized void observe(AcpSchema.@Nullable SessionNotification notification) {
		if (notification == null) {
			return;
		}
		if (notification.update() instanceof AcpSchema.ToolCall call) {
			calls.put(new Key(notification.sessionId(), call.toolCallId()), new Announced(call.name(), call.meta()));
		}
		else if (notification.update() instanceof AcpSchema.ToolCallUpdateNotification update
				&& (AcpSchema.ToolCallStatus.COMPLETED.equals(update.status())
						|| AcpSchema.ToolCallStatus.FAILED.equals(update.status()))) {
			calls.remove(new Key(notification.sessionId(), update.toolCallId()));
		}
	}

	/**
	 * The request's tool call, with the name and {@code _meta} it left out taken from the
	 * call it updates. What the request does say wins.
	 */
	public synchronized AcpSchema.@Nullable ToolCallUpdate complete(AcpSchema.RequestPermissionRequest request) {
		AcpSchema.ToolCallUpdate call = request.toolCall();
		Announced announced = call == null ? null : calls.get(new Key(request.sessionId(), call.toolCallId()));
		if (call == null || announced == null) {
			return call;
		}
		Map<String, Object> meta = new HashMap<>();
		if (announced.meta() != null) {
			meta.putAll(announced.meta());
		}
		if (call.meta() != null) {
			meta.putAll(call.meta());
		}
		return new AcpSchema.ToolCallUpdate(call.toolCallId(), call.title(),
				call.name() != null ? call.name() : announced.name(), call.kind(), call.status(), call.content(),
				call.locations(), call.rawInput(), call.rawOutput(), meta);
	}

}
