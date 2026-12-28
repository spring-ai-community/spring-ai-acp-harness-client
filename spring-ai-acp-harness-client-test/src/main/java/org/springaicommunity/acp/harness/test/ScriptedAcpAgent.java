package org.springaicommunity.acp.harness.test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

import com.agentclientprotocol.sdk.spec.AcpClientTransport;
import com.agentclientprotocol.sdk.spec.AcpAgentTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.agent.transport.InMemoryTransportPair;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * An ACP agent that exists only to be talked to: no subprocess, no model, and every
 * answer written down in advance.
 *
 * <p>
 * It speaks the wire format rather than the SDK's records — responses are built as maps
 * and go out as raw JSON-RPC results — and that is the whole point of it. Tests that mock
 * {@code AcpAsyncClient} prove the turn logic but not the format, and the two gaps this
 * library works around are both format gaps: {@code configOptions} that the SDK's
 * {@code NewSessionResponse} drops, and a {@code sessionUpdate} discriminator its
 * {@code SessionUpdate} hierarchy has no record for. Neither is reachable from a mock.
 * Both are reachable from here.
 *
 * <p>
 * It can also be told to behave badly in the specific ways real agents do —
 * {@link Builder#acceptsUnknownValues(boolean)} reproduces goose 1.51 storing a model id
 * it has never heard of — so the core's defenses can be tested without waiting for a
 * vendor to ship the bug again.
 *
 * <pre>{@code
 * try (ScriptedAcpAgent agent = ScriptedAcpAgent.builder()
 *         .select("model", "model", "gpt-5.4-mini", "gpt-5.4", "gpt-5.4-mini")
 *         .reply("hello")
 *         .build()) {
 *     AcpHarnessClient client = AcpHarnessClientFactory.connect(runtime, settings, agent.transport());
 * }
 * }</pre>
 */
public final class ScriptedAcpAgent implements AutoCloseable {

	private static final String PROTOCOL_ERROR_UNKNOWN_METHOD = "Method not found";

	private final InMemoryTransportPair pair = InMemoryTransportPair.create();

	private final AcpAgentTransport agent = pair.agentTransport();

	private final List<String> methods = new CopyOnWriteArrayList<>();

	private final List<Object> prompts = new CopyOnWriteArrayList<>();

	private final List<Map<String, Object>> configSets = new CopyOnWriteArrayList<>();

	private final List<Map<String, Object>> providerSets = new CopyOnWriteArrayList<>();

	/** The method ids {@code authenticate} was called with, in order. */
	private final List<String> authentications = new CopyOnWriteArrayList<>();

	private volatile boolean authenticated;

	private final List<AcpSchema.NewSessionRequest> newSessions = new CopyOnWriteArrayList<>();

	private final AtomicInteger cancellations = new AtomicInteger();

	private final AtomicInteger sessionIds = new AtomicInteger();

	/**
	 * Mutable: a set_config_option changes the current value the way a real agent's
	 * would.
	 */
	private final Map<String, Select> selects = new LinkedHashMap<>();

	/** Mutable: session/delete removes from it, the way a real agent's storage would. */
	private final List<String> storedSessions = new CopyOnWriteArrayList<>();

	private final List<String> listed = new CopyOnWriteArrayList<>();

	private final List<String> loaded = new CopyOnWriteArrayList<>();

	private final List<String> forked = new CopyOnWriteArrayList<>();

	private final List<List<Map<String, Object>>> attachedMcpServers = new CopyOnWriteArrayList<>();

	/** Each in-flight prompt's cancellation, by session: completed by session/cancel. */
	private final Map<String, Sinks.Empty<Void>> cancels = new ConcurrentHashMap<>();

	/** Sessions with a prompt not yet answered. */
	private final Set<String> prompting = ConcurrentHashMap.newKeySet();

	private final AtomicInteger overlappingPrompts = new AtomicInteger();

	/** Requests this agent sent the client, by id, awaiting the client's answer. */
	private final Map<Object, Sinks.Empty<Void>> outbound = new ConcurrentHashMap<>();

	private final AtomicInteger outboundIds = new AtomicInteger();

	private final List<String> permissionAnswers = new CopyOnWriteArrayList<>();

	private final Builder script;

	private ScriptedAcpAgent(Builder script) {
		this.script = script;
		script.selects.forEach((id, select) -> selects.put(id, select.copy()));
		storedSessions.addAll(script.storedSessions);
		agent.start(inbound -> inbound.flatMap(this::dispatch)).subscribe();
	}

	public static Builder builder() {
		return new Builder();
	}

	/** Hand this to {@code AcpHarnessClientFactory.connect}. */
	public AcpClientTransport transport() {
		return pair.clientTransport();
	}

	/** Every method the client called, in order. */
	public List<String> methods() {
		return List.copyOf(methods);
	}

	public List<AcpSchema.NewSessionRequest> newSessions() {
		return List.copyOf(newSessions);
	}

	/** Every {@code session/set_config_option} as {@code {configId, value}}. */
	public List<Map<String, Object>> configSets() {
		return List.copyOf(configSets);
	}

	public List<Map<String, Object>> providerSets() {
		return List.copyOf(providerSets);
	}

	/** Every {@code authenticate} method id, whether or not it was accepted. */
	public List<String> authentications() {
		return List.copyOf(authentications);
	}

	public int cancellations() {
		return cancellations.get();
	}

	public int prompts() {
		return prompts.size();
	}

	/**
	 * What each prompt said, in order: the text of its text blocks, joined. What a test
	 * asserts when the question is what the client chose to send, not that it sent.
	 */
	public List<String> promptTexts() {
		return prompts.stream().map(params -> {
			Object blocks = asMap(params).get("prompt");
			if (!(blocks instanceof List<?> list)) {
				return "";
			}
			StringBuilder text = new StringBuilder();
			list.forEach(block -> {
				Object part = asMap(block).get("text");
				if (part != null) {
					text.append(part);
				}
			});
			return text.toString();
		}).toList();
	}

	/**
	 * How many prompts arrived for a session whose previous prompt was still unanswered —
	 * a client that started the next turn before the agent finished the last.
	 */
	public int overlappingPrompts() {
		return overlappingPrompts.get();
	}

	/**
	 * The client's answers to {@code session/request_permission}, in order: the selected
	 * option id, or {@code cancelled}.
	 */
	public List<String> permissionAnswers() {
		return List.copyOf(permissionAnswers);
	}

	/** Session ids this agent still has stored, after any deletes. */
	public List<String> storedSessions() {
		return List.copyOf(storedSessions);
	}

	/** Session ids a client asked to load or resume, in order. */
	public List<String> loaded() {
		return List.copyOf(loaded);
	}

	/** Session ids a client asked to fork, in order. */
	public List<String> forked() {
		return List.copyOf(forked);
	}

	/**
	 * The {@code mcpServers} each {@code session/load}, {@code session/resume} or
	 * {@code session/fork} carried, raw, in the order they arrived — the re-declaration
	 * that has to be routed like a new session's.
	 */
	public List<List<Map<String, Object>>> attachedMcpServers() {
		return List.copyOf(attachedMcpServers);
	}

	/**
	 * Sends {@code text} as an {@code agent_message_chunk} on {@code sessionId} now,
	 * whether or not a prompt is outstanding: what OpenCode 2.3 does when a background
	 * subagent reports back after the turn that started it has ended.
	 */
	public void speak(String sessionId, String text) {
		notify(sessionId,
				Map.of("sessionUpdate", "agent_message_chunk", "content", Map.of("type", "text", "text", text)));
	}

	@Override
	public void close() {
		pair.closeGracefully().block(Duration.ofSeconds(5));
	}

	// --- dispatch
	// ---------------------------------------------------------------------------

	private Mono<AcpSchema.JSONRPCMessage> dispatch(AcpSchema.JSONRPCMessage message) {
		if (message instanceof AcpSchema.JSONRPCNotification notification) {
			methods.add(notification.method());
			if ("session/cancel".equals(notification.method())) {
				cancellations.incrementAndGet();
				Sinks.Empty<Void> cancel = cancels.get(String.valueOf(asMap(notification.params()).get("sessionId")));
				if (cancel != null) {
					cancel.tryEmitEmpty();
				}
			}
			return Mono.empty();
		}
		if (message instanceof AcpSchema.JSONRPCResponse response) {
			answered(response);
			return Mono.empty();
		}
		if (!(message instanceof AcpSchema.JSONRPCRequest request)) {
			return Mono.empty();
		}
		methods.add(request.method());
		try {
			return handle(request).<AcpSchema.JSONRPCMessage>map(result -> response(request, result))
				.switchIfEmpty(Mono.fromSupplier(() -> response(request, Map.of())));
		}
		catch (Rejected rejected) {
			return Mono.just(new AcpSchema.JSONRPCResponse("2.0", request.id(), null,
					new AcpSchema.JSONRPCError(rejected.code, rejected.message, null)));
		}
	}

	private Mono<Map<String, Object>> handle(AcpSchema.JSONRPCRequest request) {
		return switch (request.method()) {
			case "initialize" -> Mono.just(initialize(request));
			case "authenticate" -> Mono.just(authenticate(request));
			case "session/new" -> script.newSessionDelay == null ? Mono.just(newSession(request))
					: Mono.just(newSession(request)).delayElement(script.newSessionDelay);
			case "session/set_config_option" -> Mono.just(setConfigOption(request));
			case "session/set_mode" -> Mono.just(setMode(request));
			case "providers/list" -> Mono.just(listProviders());
			case "providers/set" -> Mono.just(setProvider(request));
			case "session/prompt" -> prompt(request);
			case "session/close" -> Mono.just(Map.of());
			case "session/list" -> Mono.just(listSessions());
			case "session/load" -> Mono.just(loadSession(request));
			case "session/resume" -> Mono.just(loadSession(request));
			case "session/delete" -> Mono.just(deleteSession(request));
			case "session/fork" -> Mono.just(forkSession(request));
			default -> throw new Rejected(-32601, PROTOCOL_ERROR_UNKNOWN_METHOD + ": " + request.method());
		};
	}

	private Map<String, Object> initialize(AcpSchema.JSONRPCRequest request) {
		Map<String, Object> capabilities = new LinkedHashMap<>();
		capabilities.put("loadSession", script.sessionOperations.contains("load"));
		if (script.providers) {
			capabilities.put("providers", Map.of());
		}
		// What goose 1.61, codex-acp 2.13 and OpenCode 2.4 advertise. acp-core 0.81+
		// refuses to send an HTTP MCP server to an agent that does not.
		capabilities.put("mcpCapabilities", Map.of("http", script.mcpOverHttp, "sse", false));
		Map<String, Object> sessionCapabilities = new LinkedHashMap<>();
		// ACP signals each of these by presence, so an absent key is how an agent says
		// "no".
		script.sessionOperations.stream()
			.filter(operation -> !operation.equals("load"))
			.filter(operation -> !script.unadvertisedOperations.contains(operation))
			.forEach(operation -> sessionCapabilities.put(operation, Map.of()));
		if (!sessionCapabilities.isEmpty()) {
			capabilities.put("sessionCapabilities", sessionCapabilities);
		}
		return Map.of("protocolVersion", negotiatedVersion(request), "agentCapabilities", capabilities, "agentInfo",
				Map.of("name", script.name, "version", script.version), "authMethods",
				script.authMethods.stream().map(id -> Map.of("id", id, "name", id)).toList());
	}

	private Map<String, Object> authenticate(AcpSchema.JSONRPCRequest request) {
		String methodId = String.valueOf(asMap(request.params()).get("methodId"));
		authentications.add(methodId);
		if (!script.authMethods.contains(methodId)) {
			throw new Rejected(-32602, "Unknown auth method: " + methodId);
		}
		if (script.refusesAuthentication) {
			throw new Rejected(-32000, "Invalid credentials");
		}
		authenticated = true;
		return Map.of();
	}

	/**
	 * What this agent claims to speak, and the one place it can be told to lie about it.
	 *
	 * <p>
	 * {@link Builder#echoesProtocolVersion(boolean)} reproduces goose 1.51, which answers
	 * whatever version it is offered — including versions that do not exist. A client
	 * that believed the echo would think it was in a conversation whose wire format
	 * neither side is using, which is not something a mock of {@code AcpAsyncClient} can
	 * be made to demonstrate.
	 */
	private Object negotiatedVersion(AcpSchema.JSONRPCRequest request) {
		if (!script.echoesProtocolVersion) {
			return 1;
		}
		// Two shapes, because the in-memory transport hands the agent the client's typed
		// record rather than the map a real socket would have produced.
		Object params = request.params();
		if (params instanceof AcpSchema.InitializeRequest typed) {
			return typed.protocolVersion();
		}
		if (params instanceof Map<?, ?> map && map.get("protocolVersion") instanceof Number offered) {
			return offered;
		}
		return 1;
	}

	/**
	 * Paginated when there is more than one, because following a cursor is the
	 * interesting case.
	 */
	private Map<String, Object> listSessions() {
		requireOperation("list");
		List<String> remaining = new ArrayList<>(storedSessions);
		remaining.removeAll(listed);
		if (remaining.isEmpty()) {
			return Map.of("sessions", List.of());
		}
		String next = remaining.get(0);
		listed.add(next);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("sessions", List.of(Map.of("sessionId", next, "cwd", "/tmp", "title", "stored " + next)));
		if (remaining.size() > 1) {
			result.put("nextCursor", "after-" + next);
		}
		return result;
	}

	/**
	 * Answers with the config options the agent advertises — which the SDK's
	 * {@code LoadSessionResponse} does not model, so a client that sees them here got
	 * them out of the raw payload. That is the whole reason this agent speaks JSON rather
	 * than records.
	 */
	private Map<String, Object> loadSession(AcpSchema.JSONRPCRequest request) {
		requireOperation(request.method().endsWith("resume") ? "resume" : "load");
		String sessionId = String.valueOf(asMap(request.params()).get("sessionId"));
		if (!storedSessions.isEmpty() && !storedSessions.contains(sessionId)) {
			throw new Rejected(-32602, "No such session: " + sessionId);
		}
		loaded.add(sessionId);
		attachedMcpServers.add(declaredServers(asMap(request.params())));
		Map<String, Object> result = new LinkedHashMap<>();
		if (!selects.isEmpty()) {
			result.put("configOptions", selects.values().stream().map(Select::toWire).toList());
		}
		return result;
	}

	private Map<String, Object> deleteSession(AcpSchema.JSONRPCRequest request) {
		requireOperation("delete");
		storedSessions.remove(String.valueOf(asMap(request.params()).get("sessionId")));
		return Map.of();
	}

	/** Issues a new id, whatever the source is doing, as goose and OpenCode do. */
	private Map<String, Object> forkSession(AcpSchema.JSONRPCRequest request) {
		requireOperation("fork");
		Map<String, Object> params = asMap(request.params());
		forked.add(String.valueOf(params.get("sessionId")));
		attachedMcpServers.add(declaredServers(params));
		String sessionId = "session-" + sessionIds.incrementAndGet();
		storedSessions.add(sessionId);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("sessionId", sessionId);
		if (!selects.isEmpty()) {
			result.put("configOptions", selects.values().stream().map(Select::toWire).toList());
		}
		return result;
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> declaredServers(Map<String, Object> params) {
		return params.get("mcpServers") instanceof List<?> list ? List.copyOf((List<Map<String, Object>>) list)
				: List.of();
	}

	private void requireOperation(String operation) {
		if (!script.sessionOperations.contains(operation)) {
			throw new Rejected(-32601, PROTOCOL_ERROR_UNKNOWN_METHOD + ": session/" + operation);
		}
	}

	private Map<String, Object> newSession(AcpSchema.JSONRPCRequest request) {
		if (!script.authMethods.isEmpty() && !authenticated) {
			throw new Rejected(-32000, "Authentication required");
		}
		newSessions.add(agent.unmarshalFrom(asMap(request.params()), new com.agentclientprotocol.sdk.json.TypeRef<>() {
		}));
		String sessionId = "session-" + sessionIds.incrementAndGet();

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("sessionId", sessionId);
		if (!selects.isEmpty()) {
			result.put("configOptions", selects.values().stream().map(Select::toWire).toList());
		}
		if (!script.modes.isEmpty()) {
			result.put("modes", Map.of("currentModeId", script.modes.get(0), "availableModes",
					script.modes.stream().map(m -> Map.of("id", m, "name", m)).toList()));
		}
		if (!script.models.isEmpty()) {
			result.put("models", Map.of("currentModelId", script.models.get(0), "availableModels",
					script.models.stream().map(m -> Map.of("modelId", m, "name", m)).toList()));
		}
		return result;
	}

	private Map<String, Object> setConfigOption(AcpSchema.JSONRPCRequest request) {
		Map<String, Object> params = asMap(request.params());
		String configId = String.valueOf(params.get("configId"));
		String value = String.valueOf(params.get("value"));
		configSets.add(Map.of("configId", configId, "value", value));

		Select select = selects.get(configId);
		if (select == null) {
			throw new Rejected(-32602, "Unsupported config option: " + configId);
		}
		if (!select.values.contains(value) && !script.acceptsUnknownValues) {
			throw new Rejected(-32602, "Invalid params: " + configId + " has no value " + value);
		}
		select.current = value;
		return Map.of("configOptions", selects.values().stream().map(Select::toWire).toList());
	}

	private Map<String, Object> setMode(AcpSchema.JSONRPCRequest request) {
		String modeId = String.valueOf(asMap(request.params()).get("modeId"));
		if (!script.modes.contains(modeId)) {
			throw new Rejected(-32602, "Invalid mode: " + modeId);
		}
		return Map.of();
	}

	private Map<String, Object> listProviders() {
		if (!script.providers) {
			throw new Rejected(-32601, PROTOCOL_ERROR_UNKNOWN_METHOD);
		}
		return Map.of("providers", script.providerIds.stream().map(id -> Map.of("providerId", id)).toList());
	}

	private Map<String, Object> setProvider(AcpSchema.JSONRPCRequest request) {
		if (!script.providers) {
			throw new Rejected(-32601, PROTOCOL_ERROR_UNKNOWN_METHOD);
		}
		Map<String, Object> params = asMap(request.params());
		providerSets.add(params);
		if (!script.providerIds.isEmpty() && !script.providerIds.contains(String.valueOf(params.get("providerId")))) {
			throw new Rejected(-32602, "Unknown provider: " + params.get("providerId"));
		}
		return Map.of();
	}

	/**
	 * Streams the scripted updates and then answers the prompt.
	 *
	 * <p>
	 * Notifications are emitted before the response is returned, which is the ordering a
	 * real agent produces and the one the turn demultiplexer has to survive.
	 */
	private Mono<Map<String, Object>> prompt(AcpSchema.JSONRPCRequest request) {
		prompts.add(request.params());
		String sessionId = String.valueOf(asMap(request.params()).get("sessionId"));
		if (!prompting.add(sessionId)) {
			overlappingPrompts.incrementAndGet();
		}
		Sinks.Empty<Void> cancel = Sinks.empty();
		cancels.put(sessionId, cancel);

		Mono<Void> updates = Mono.fromRunnable(() -> {
			if (script.emitsUnknownUpdate) {
				// A kind from a protocol newer than the SDK: acp-core 0.80.0 reads it as
				// UnknownSessionUpdate. (goose's session_info_update was this case until
				// the SDK modelled it.)
				notify(sessionId,
						Map.of("sessionUpdate", "scripted_future_update", "info", Map.of("title", "scripted")));
			}
			script.thoughts.forEach(text -> notify(sessionId,
					Map.of("sessionUpdate", "agent_thought_chunk", "content", Map.of("type", "text", "text", text))));
			script.preface.forEach(text -> notify(sessionId, messageChunk(text, "scripted-preface")));
			script.toolCalls.forEach(tool -> {
				notify(sessionId, Map.of("sessionUpdate", "tool_call", "toolCallId", tool, "title", tool, "kind",
						"other", "status", "pending", "rawInput", Map.of("toolName", tool)));
				notify(sessionId,
						Map.of("sessionUpdate", "tool_call_update", "toolCallId", tool, "status", "completed"));
			});
			script.reply.forEach(text -> notify(sessionId, messageChunk(text, "scripted-reply")));
		});

		Mono<Void> permission = script.permissionFor == null ? Mono.empty()
				: requestPermission(sessionId, script.permissionFor);
		Mono<Map<String, Object>> answer = Mono.just(Map.<String, Object>of("stopReason", script.stopReason));
		Mono<Map<String, Object>> turn = script.promptDelay == null ? updates.then(permission).then(answer)
				: updates.then(permission).then(answer).delayElement(script.promptDelay);
		Duration windDown = script.windDown;
		if (windDown != null) {
			// What goose, OpenCode and Codex do: keep sending for a moment after the
			// cancel, then answer the prompt with cancelled.
			Mono<Map<String, Object>> cancelled = cancel.asMono()
				.then(Mono.delay(windDown))
				.then(Mono.fromRunnable(() -> script.afterCancel.forEach(text -> notify(sessionId,
						Map.of("sessionUpdate", "agent_message_chunk", "content",
								Map.of("type", "text", "text", text))))))
				.then(Mono.just(Map.<String, Object>of("stopReason", "cancelled")));
			turn = Mono.firstWithSignal(turn, cancelled);
		}
		return turn.doFinally(signal -> {
			prompting.remove(sessionId);
			cancels.remove(sessionId, cancel);
		});
	}

	/**
	 * Asks the client for permission to run {@code tool}, and completes when it answers.
	 */
	private Mono<Void> requestPermission(String sessionId, String tool) {
		String id = "permission-" + outboundIds.incrementAndGet();
		Sinks.Empty<Void> answered = Sinks.empty();
		outbound.put(id, answered);
		if (script.announcedMeta != null) {
			notify(sessionId, Map.of("sessionUpdate", "tool_call", "toolCallId", tool, "title", tool, "status",
					"pending", "rawInput", script.permissionArguments, "_meta", script.announcedMeta));
		}
		Map<String, Object> toolCall = new LinkedHashMap<>(Map.of("toolCallId", tool, "title", tool, "kind", "execute",
				"status", "pending", "rawInput", script.permissionArguments));
		if (script.announcedMeta == null) {
			toolCall.put("name", tool);
		}
		Map<String, Object> params = Map.of("sessionId", sessionId, "toolCall", toolCall, "options",
				List.of(Map.of("optionId", "allow", "name", "Allow", "kind", "allow_once"),
						Map.of("optionId", "reject", "name", "Reject", "kind", "reject_once")));
		return agent.sendMessage(new AcpSchema.JSONRPCRequest("2.0", id, "session/request_permission", params))
			.then(answered.asMono());
	}

	private void answered(AcpSchema.JSONRPCResponse response) {
		Sinks.Empty<Void> waiting = outbound.remove(String.valueOf(response.id()));
		if (waiting == null) {
			return;
		}
		Object outcome = asMap(response.result()).get("outcome");
		Map<String, Object> answer = outcome == null ? Map.of() : asMap(outcome);
		permissionAnswers.add("selected".equals(answer.get("outcome")) ? String.valueOf(answer.get("optionId"))
				: String.valueOf(answer.get("outcome")));
		waiting.tryEmitEmpty();
	}

	/**
	 * An {@code agent_message_chunk}, carrying {@code messageId} unless the script turned
	 * message ids off.
	 */
	private Map<String, Object> messageChunk(String text, String messageId) {
		Map<String, Object> chunk = new LinkedHashMap<>();
		chunk.put("sessionUpdate", "agent_message_chunk");
		chunk.put("content", Map.of("type", "text", "text", text));
		if (script.messageIds) {
			chunk.put("messageId", messageId);
		}
		return chunk;
	}

	private void notify(String sessionId, Map<String, Object> update) {
		agent
			.sendMessage(new AcpSchema.JSONRPCNotification("2.0", "session/update",
					Map.of("sessionId", sessionId, "update", update)))
			.subscribe();
	}

	private static AcpSchema.JSONRPCResponse response(AcpSchema.JSONRPCRequest request, Object result) {
		return new AcpSchema.JSONRPCResponse("2.0", request.id(), result, null);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> asMap(@Nullable Object params) {
		if (params == null) {
			return Map.of();
		}
		if (params instanceof Map<?, ?> map) {
			return (Map<String, Object>) map;
		}
		return agent.unmarshalFrom(params, new com.agentclientprotocol.sdk.json.TypeRef<>() {
		});
	}

	/** A JSON-RPC error the agent chose to return, as opposed to one it caused. */
	private static final class Rejected extends RuntimeException {

		private final int code;

		/** Kept apart from getMessage(), which may be null as far as the type says. */
		private final String message;

		private Rejected(int code, String message) {
			super(message);
			this.code = code;
			this.message = message;
		}

	}

	/** One {@code select} config option and its current value. */
	private static final class Select {

		private final String id;

		private final String category;

		private final List<String> values;

		private String current;

		private Select(String id, String category, String current, List<String> values) {
			this.id = id;
			this.category = category;
			this.current = current;
			this.values = List.copyOf(values);
		}

		private Select copy() {
			return new Select(id, category, current, values);
		}

		private Map<String, Object> toWire() {
			Map<String, Object> wire = new LinkedHashMap<>();
			wire.put("type", "select");
			wire.put("id", id);
			wire.put("name", id);
			if (category != null) {
				wire.put("category", category);
			}
			wire.put("currentValue", current);
			wire.put("options", values.stream().map(v -> Map.of("value", v, "name", v)).toList());
			return wire;
		}

	}

	/**
	 * Writes the script. Every default is the least surprising thing an agent could do.
	 */
	public static final class Builder {

		private final Map<String, Select> selects = new LinkedHashMap<>();

		private final List<String> modes = new ArrayList<>();

		private final List<String> models = new ArrayList<>();

		private final List<String> toolCalls = new ArrayList<>();

		private final List<String> thoughts = new ArrayList<>();

		private final List<String> providerIds = new ArrayList<>();

		private final List<String> sessionOperations = new ArrayList<>();

		private final List<String> unadvertisedOperations = new ArrayList<>();

		private final List<String> storedSessions = new ArrayList<>();

		private final List<String> authMethods = new ArrayList<>();

		private List<String> reply = List.of("ok");

		private final List<String> preface = new ArrayList<>();

		private boolean messageIds = true;

		private String name = "scripted";

		private String version = "0.0.0";

		private String stopReason = "end_turn";

		private boolean providers;

		private boolean acceptsUnknownValues;

		private boolean emitsUnknownUpdate;

		private boolean echoesProtocolVersion;

		private boolean refusesAuthentication;

		private boolean mcpOverHttp = true;

		private @Nullable Duration promptDelay;

		private @Nullable Duration newSessionDelay;

		private @Nullable Duration windDown;

		private List<String> afterCancel = List.of();

		private @Nullable String permissionFor;

		private Map<String, Object> permissionArguments = Map.of();

		private @Nullable Map<String, Object> announcedMeta;

		/** A {@code select} config option with an explicit set of legal values. */
		public Builder select(String id, String category, String current, String... values) {
			selects.put(id, new Select(id, category, current, List.of(values)));
			return this;
		}

		/**
		 * The legacy {@code modes} state, for testing the {@code session/set_mode}
		 * fallback.
		 */
		public Builder modes(String... ids) {
			modes.clear();
			modes.addAll(List.of(ids));
			return this;
		}

		/**
		 * The legacy {@code models} state, which never became stable ACP and which the
		 * client no longer reads: for testing that a model offered only there is reported
		 * unsupported. {@code session/set_model} is answered as an unknown method.
		 */
		public Builder models(String... ids) {
			models.clear();
			models.addAll(List.of(ids));
			return this;
		}

		/** Advertise the providers capability and accept {@code providers/set}. */
		public Builder providers(String... ids) {
			providers = true;
			providerIds.clear();
			providerIds.addAll(List.of(ids));
			return this;
		}

		/**
		 * Which optional session methods this agent implements: {@code list},
		 * {@code load}, {@code resume}, {@code delete}, {@code close}, {@code fork}.
		 *
		 * <p>
		 * Named individually because that is how ACP works — each is its own capability
		 * and the three real runtimes implement different subsets — and because an agent
		 * that advertises nothing is the case a client most needs to handle without
		 * failing on the wire.
		 */
		public Builder sessionOperations(String... operations) {
			sessionOperations.clear();
			sessionOperations.addAll(List.of(operations));
			return this;
		}

		/**
		 * Which of the {@link #sessionOperations} this agent leaves out of its
		 * capabilities, as goose 1.64 does {@code fork}.
		 */
		public Builder unadvertisedOperations(String... operations) {
			unadvertisedOperations.clear();
			unadvertisedOperations.addAll(List.of(operations));
			return this;
		}

		/**
		 * Session ids this agent has stored, for {@code session/list} and
		 * {@code session/load}.
		 */
		public Builder storedSessions(String... ids) {
			storedSessions.clear();
			storedSessions.addAll(List.of(ids));
			return this;
		}

		/** The assistant text, one {@code agent_message_chunk} per argument. */
		public Builder reply(String... chunks) {
			reply = List.of(chunks);
			return this;
		}

		/**
		 * A message before the tool calls, one {@code agent_message_chunk} per argument,
		 * as goose, Codex and OpenCode send when they say what they are about to do. It
		 * carries its own {@code messageId}, distinct from the reply's.
		 */
		public Builder preface(String... chunks) {
			preface.addAll(List.of(chunks));
			return this;
		}

		/**
		 * Whether message chunks carry a {@code messageId} (the default), which ACP
		 * leaves optional.
		 */
		public Builder messageIds(boolean sends) {
			this.messageIds = sends;
			return this;
		}

		/** Emit {@code agent_thought_chunk}s before the tool calls and the reply. */
		public Builder thought(String... chunks) {
			thoughts.addAll(List.of(chunks));
			return this;
		}

		/**
		 * Emit a tool call and its completion, with {@code rawInput.toolName} set to the
		 * name.
		 */
		public Builder toolCall(String name) {
			toolCalls.add(name);
			return this;
		}

		/**
		 * Store any value for any advertised option instead of rejecting unknown ones —
		 * goose 1.51's behavior for {@code model}, and the reason the resolver validates
		 * before it sets.
		 */
		public Builder acceptsUnknownValues(boolean accepts) {
			acceptsUnknownValues = accepts;
			return this;
		}

		/**
		 * Emit a {@code session/update} of a kind no ACP version defines, as a newer
		 * agent might.
		 */
		public Builder emitsUnknownUpdate(boolean emits) {
			emitsUnknownUpdate = emits;
			return this;
		}

		/**
		 * Hold the prompt open, so a test can cancel a turn that is genuinely in flight.
		 */
		public Builder promptDelay(Duration delay) {
			promptDelay = delay;
			return this;
		}

		/**
		 * Answer a cancelled prompt the way real agents do: after {@code delay}, send
		 * {@code chunks} as {@code agent_message_chunk}s — updates ACP allows after
		 * {@code session/cancel} — and then answer the prompt with {@code cancelled}.
		 * Without this the cancel is recorded and otherwise ignored.
		 */
		public Builder windsDownAfterCancel(Duration delay, String... chunks) {
			windDown = delay;
			afterCancel = List.of(chunks);
			return this;
		}

		/**
		 * Ask {@code session/request_permission} for {@code tool} during every prompt,
		 * after the scripted updates, and answer the prompt only once the client has
		 * answered — or once the prompt is cancelled, with {@link #windsDownAfterCancel}.
		 */
		public Builder asksPermission(String tool) {
			return asksPermission(tool, Map.of());
		}

		/**
		 * Same, as goose does it: a {@code tool_call} with {@code meta} first, then a
		 * request for the same call that has neither a {@code name} nor the
		 * {@code _meta}.
		 */
		public Builder announcesThenAsksPermission(String tool, Map<String, Object> meta) {
			permissionFor = tool;
			announcedMeta = Map.copyOf(meta);
			return this;
		}

		/** Same, for a call with {@code arguments}, sent as {@code rawInput}. */
		public Builder asksPermission(String tool, Map<String, Object> arguments) {
			permissionFor = tool;
			permissionArguments = Map.copyOf(arguments);
			return this;
		}

		/**
		 * Create the session at once but answer {@code session/new} late, as an agent
		 * slow to load its MCP servers does.
		 */
		public Builder newSessionDelay(Duration delay) {
			newSessionDelay = delay;
			return this;
		}

		public Builder stopReason(String reason) {
			stopReason = reason;
			return this;
		}

		/**
		 * Answer {@code initialize} with whatever version was offered, the way goose 1.51
		 * does.
		 */
		public Builder echoesProtocolVersion(boolean echoes) {
			echoesProtocolVersion = echoes;
			return this;
		}

		/**
		 * Offer these auth methods on {@code initialize}, and refuse {@code session/new}
		 * with "Authentication required" until one of them has been accepted — codex-acp
		 * 1.12's behavior with no stored login, whatever its environment holds.
		 */
		public Builder authMethods(String... ids) {
			authMethods.clear();
			authMethods.addAll(List.of(ids));
			return this;
		}

		/** Reject every {@code authenticate}, the way an agent handed a bad key does. */
		public Builder refusesAuthentication(boolean refuses) {
			refusesAuthentication = refuses;
			return this;
		}

		/**
		 * Whether to advertise {@code mcpCapabilities.http}, as every agent this library
		 * supports does; false scripts an agent that takes only stdio MCP servers.
		 */
		public Builder mcpOverHttp(boolean accepts) {
			mcpOverHttp = accepts;
			return this;
		}

		public Builder agentInfo(String name, String version) {
			this.name = name;
			this.version = version;
			return this;
		}

		public ScriptedAcpAgent build() {
			return new ScriptedAcpAgent(this);
		}

	}

}
