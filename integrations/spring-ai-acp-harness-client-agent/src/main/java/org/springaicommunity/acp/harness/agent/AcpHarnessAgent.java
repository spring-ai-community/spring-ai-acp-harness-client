package org.springaicommunity.acp.harness.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.springframework.ai.agent.AbstractAgent;
import org.springframework.ai.agent.AbstractAgentBuilder;
import org.springframework.ai.agent.AttributeKey;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.RunException;
import org.springframework.ai.agent.model.ModelEvent.ModelFrameEvent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.frame.ChatModelFrame;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.util.JacksonUtils;
import org.springframework.core.ParameterizedTypeReference;
import org.springaicommunity.acp.harness.client.AcpHarnessClient;
import org.springaicommunity.acp.harness.config.AcpHarnessOptions;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;
import org.springaicommunity.acp.harness.session.SessionPrincipal;

import reactor.core.Exceptions;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * An ACP coding agent as a Spring AI {@code Agent}: a node of a {@code GraphAgent}, a
 * subagent, a parallel branch, or a tool of a {@code ChatClient} through
 * {@code AgentTools.asToolCallback}.
 *
 * <p>
 * Each invocation is one ACP turn. The agent owns its tool loop, its tools and its
 * workspace, the way a remote A2A agent does, so none of the framework's model or tool
 * interceptors apply inside it: what it may do is decided by the client's permission
 * policy and by the {@link AcpHarnessOptions#mode() mode} given here, which is how a
 * subagent gets least privilege.
 *
 * <h2>Who holds the conversation</h2>
 *
 * <p>
 * The same disagreement {@code AcpChatModel} reconciles, with more parties. A run carries
 * its conversation in its {@code ExecutionContext}, and a {@code DELEGATED} subagent
 * starts from a copy of its parent's, which can hold other agents' answers. An ACP
 * session holds a conversation of its own. So:
 *
 * <ul>
 * <li>{@link SessionMode#EPHEMERAL}, the default: each invocation is a throwaway ACP
 * session, so the instructions and the whole conversation of the context are sent, with
 * role labels, then the input.</li>
 * <li>{@link SessionMode#NAMED}: the ACP session is named after the session id of the run
 * and the path of the context, so it survives across invocations and runs of the same
 * session. Only what it has not heard is sent: the messages after the last reply <em>this
 * session</em> appended, which it tags with {@link #SESSION_METADATA}. Not after the last
 * assistant message, the rule {@code AcpChatModel} uses, because here that can be another
 * agent's answer. A session the client no longer has, after an eviction or a restart, is
 * sent everything again.</li>
 * </ul>
 *
 * <p>
 * Either way the input is appended to the conversation as a {@link UserMessage} and the
 * answer as an {@link AssistantMessage}, so {@code DELEGATED} hands its parent the
 * request and the answer, and a {@code SessionFeature} keeps them.
 *
 * <h2>Events</h2>
 *
 * <p>
 * Text and thoughts are published as {@code ModelFrameEvent}s: deltas as they arrive when
 * the run streams, then the complete frames. Everything else the agent reports is an
 * {@link AcpHarnessAgentEvent}. {@code AgentRunResult#usage()} does not count an ACP
 * agent yet: agents send each turn's token counts in the {@code session/prompt} response,
 * an unstable part of ACP that the ACP Java SDK does not read. The {@code UsageUpdated}
 * event carries what it does read: the context window and, where the agent reports it,
 * the session's cost.
 *
 * <h2>Who the turn runs for</h2>
 *
 * <p>
 * The {@link #PRINCIPAL} attribute, when set, is the session's owner, so MCP credentials
 * are the caller's. Set it rather than rely on the client's principal resolver: parallel
 * branches run on threads of their own, without the {@code ThreadLocal}s a resolver reads
 * from, such as Spring Security's context.
 *
 * <h2>Cancellation and durability</h2>
 *
 * <p>
 * Cancelling the run interrupts the agent thread, which cancels the turn with
 * {@code session/cancel}. A checkpointed run resumes before the step that runs this
 * agent, so a turn interrupted by a crash is run again from the start: what the agent
 * changed in its workspace the first time is still there. At least once, not exactly
 * once.
 *
 * @param <I> the input type: a {@code String} is sent as is, anything else as JSON or
 * through the {@link Builder#inputMapper(Function) input mapper}
 * @param <O> the output type: a {@code String} is the agent's answer, anything else is
 * asked for as JSON and converted
 */
public final class AcpHarnessAgent<I, O> extends AbstractAgent<I, O> {

	/** The caller a turn runs for, and so the owner of a named session. */
	public static final AttributeKey<SessionPrincipal> PRINCIPAL = AttributeKey.of("acp-harness-principal",
			SessionPrincipal.class);

	/**
	 * The metadata key on each answer a {@link SessionMode#NAMED} agent appends: the name
	 * of the ACP session that heard the exchange.
	 */
	public static final String SESSION_METADATA = "acp-harness-session";

	/**
	 * The readable part of a session name: 32 hex characters and a dash follow it, within
	 * the 128 a name may have.
	 */
	private static final int READABLE_LENGTH = 80;

	/** The last fenced block of an answer, where an agent that narrates puts its JSON. */
	private static final Pattern FENCED = Pattern.compile("```[a-zA-Z]*\\s*\\n(.*?)```", Pattern.DOTALL);

	/** A blank line: where the client starts each of the agent's later messages. */
	private static final Pattern BLANK_LINE = Pattern.compile("\\n[ \\t]*\\n");

	/** Which ACP session a turn runs in. */
	public enum SessionMode {

		/** A throwaway session per invocation, sent the whole conversation. */
		EPHEMERAL,

		/**
		 * A session per run session id and context path, sent what it has not heard.
		 */
		NAMED

	}

	private final AcpHarnessClient client;

	private final AcpHarnessOptions options;

	private final SessionMode sessionMode;

	private final @Nullable String instructions;

	private final @Nullable Function<I, String> inputMapper;

	/**
	 * Reads an agent's structured answer: Spring AI's default mapper, plus raw control
	 * characters inside strings. A model often breaks a long string across lines without
	 * escaping the line breaks (a commit message: a subject, a blank line, a body), which
	 * strict JSON refuses, and a turn's whole work would be lost to it.
	 */
	private static final JsonMapper ANSWER_MAPPER = JsonMapper.builder()
		.addModules(JacksonUtils.instantiateAvailableModules())
		.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
		.enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS)
		.build();

	private final @Nullable BeanOutputConverter<O> converter;

	private AcpHarnessAgent(Builder<I, O> builder) {
		super(builder, builder.inputType, builder.outputType);
		this.client = builder.client;
		this.options = builder.options;
		this.sessionMode = builder.sessionMode;
		this.instructions = builder.instructions;
		this.inputMapper = builder.inputMapper;
		this.converter = String.class.equals(builder.outputType.getType()) ? null
				: new BeanOutputConverter<>(builder.outputType, ANSWER_MAPPER);
	}

	/** An agent that takes and answers text. */
	public static Builder<String, String> builder(AcpHarnessClient client) {
		return new Builder<>(client, ParameterizedTypeReference.forType(String.class),
				ParameterizedTypeReference.forType(String.class));
	}

	/** An agent with typed input and output. */
	public static <I, O> Builder<I, O> builder(AcpHarnessClient client, Class<I> inputType, Class<O> outputType) {
		return new Builder<>(client, ParameterizedTypeReference.forType(inputType),
				ParameterizedTypeReference.forType(outputType));
	}

	/** An agent with generic input and output types, like a {@code List<Finding>}. */
	public static <I, O> Builder<I, O> builder(AcpHarnessClient client, ParameterizedTypeReference<I> inputType,
			ParameterizedTypeReference<O> outputType) {
		return new Builder<>(client, inputType, outputType);
	}

	@Override
	protected O execute(I input, ExecutionContext context) {
		String inputText = inputText(input, context);
		String sessionName = sessionMode == SessionMode.NAMED ? sessionName(context) : null;
		String prompt = prompt(inputText, sessionName, context);

		context.getConversation().appendMessages(context, List.of(new UserMessage(inputText)));
		String answer = turn(prompt, sessionName, context);
		Map<String, Object> metadata = sessionName == null ? Map.of() : Map.of(SESSION_METADATA, sessionName);
		// Appended before converting: the agent did answer, and a run that fails on the
		// conversion keeps what it said, the way the A2A agent keeps its messages.
		context.getConversation()
			.appendMessages(context, List.of(AssistantMessage.builder().content(answer).properties(metadata).build()));
		return output(answer, context);
	}

	private String inputText(I input, ExecutionContext context) {
		if (inputMapper != null) {
			return inputMapper.apply(input);
		}
		if (input instanceof String text) {
			return text;
		}
		return context.getJsonMapper().writeValueAsString(input);
	}

	/**
	 * Unique per agent, run session and context, so parallel branches, like
	 * {@code reviews[security]/}, do not queue behind each other on one ACP session.
	 *
	 * <p>
	 * A session name is {@code [A-Za-z0-9][A-Za-z0-9._-]{0,127}}, while a session id is
	 * any string and a path holds brackets and slashes. So the name is a readable prefix,
	 * which sanitising can make collide, and a digest of the exact parts, which keeps
	 * them apart.
	 */
	String sessionName(ExecutionContext context) {
		String agent = getName() != null ? getName() : client.runtimeId();
		String sessionId = context.getRunId().sessionId();
		String path = context.getPath();
		String readable = (agent + "." + sessionId + "." + path).replaceAll("[^A-Za-z0-9._-]+", "_")
			.replaceAll("^[^A-Za-z0-9]+", "");
		if (readable.length() > READABLE_LENGTH) {
			readable = readable.substring(0, READABLE_LENGTH);
		}
		return (readable.isEmpty() ? "agent" : readable) + "-" + digest(agent + '\0' + sessionId + '\0' + path);
	}

	private static String digest(String text) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(hash, 0, 16);
		}
		catch (NoSuchAlgorithmException ex) {
			// Every Java platform is required to provide SHA-256.
			throw new IllegalStateException(ex);
		}
	}

	private String prompt(String inputText, @Nullable String sessionName, ExecutionContext context) {
		List<Message> history = context.getConversation().getMessages();
		boolean continuing = false;
		List<Message> unheard = history;
		if (sessionName != null && client.session(sessionName) != null) {
			continuing = true;
			unheard = since(history, sessionName);
		}

		List<String> parts = new ArrayList<>();
		if (!continuing && instructions != null && !instructions.isBlank()) {
			parts.add("[system]\n" + instructions);
		}
		unheard.stream().map(AcpHarnessAgent::render).filter(text -> !text.isBlank()).forEach(parts::add);
		parts.add(inputText);
		if (converter != null) {
			// Sent, not stored: the conversation keeps the input the caller gave.
			parts.add(converter.getFormat());
		}
		return String.join("\n\n", parts);
	}

	/** The messages after the last answer this session appended, or all of them. */
	private static List<Message> since(List<Message> history, String sessionName) {
		for (int i = history.size() - 1; i >= 0; i--) {
			if (sessionName.equals(history.get(i).getMetadata().get(SESSION_METADATA))) {
				return history.subList(i + 1, history.size());
			}
		}
		return history;
	}

	/**
	 * One message as text, labelled the way {@code AcpChatModel} labels it: ACP's prompt
	 * is content blocks, with no roles to put a transcript in.
	 */
	private static String render(Message message) {
		String text = message.getText() == null ? "" : message.getText();
		if (text.isBlank()) {
			return "";
		}
		return switch (message.getMessageType()) {
			case USER -> text;
			case SYSTEM -> "[system]\n" + text;
			case ASSISTANT -> "[assistant]\n" + text;
			case TOOL -> "[tool result]\n" + text;
		};
	}

	/**
	 * Runs the turn on the agent thread and publishes its events there.
	 *
	 * <p>
	 * Pulled through a blocking iterator rather than handled in a subscriber, so that the
	 * events are published on the thread the run owns, as the pipeline expects of an
	 * agent receiving results from a client, and so that interrupting that thread, which
	 * is what cancelling the run does, cancels the subscription and with it the turn.
	 */
	private String turn(String prompt, @Nullable String sessionName, ExecutionContext context) {
		AcpHarnessClient.PromptSpec spec = client.prompt();
		if (sessionName != null) {
			spec = spec.session(sessionName);
		}
		spec = spec.user(prompt).options(options);
		SessionPrincipal principal = context.getAttribute(PRINCIPAL);
		if (principal != null) {
			spec = spec.principal(principal);
		}

		String path = context.getPath();
		boolean streaming = context.isModelStreaming();
		StringBuilder text = new StringBuilder();
		StringBuilder thought = new StringBuilder();
		AcpHarnessEvent.Completed completed = null;
		try (Stream<AcpHarnessEvent> events = spec.stream().events().toStream()) {
			Iterator<AcpHarnessEvent> iterator = events.iterator();
			while (iterator.hasNext()) {
				switch (iterator.next()) {
					case AcpHarnessEvent.Text chunk -> {
						text.append(chunk.text());
						if (streaming) {
							frame(context, new ChatModelFrame.TextDelta(chunk.text()));
						}
					}
					case AcpHarnessEvent.Thought chunk -> {
						thought.append(chunk.text());
						if (streaming) {
							frame(context, new ChatModelFrame.ReasoningDelta(chunk.text(), null));
						}
					}
					case AcpHarnessEvent.Completed end -> completed = end;
					case AcpHarnessEvent.Failed failed -> throw new RunException(context.getRunId(), failed.cause());
					case AcpHarnessEvent other ->
						context.getPipeline().publish(new AcpHarnessAgentEvent(path, client.runtimeId(), other));
				}
			}
		}
		catch (RuntimeException ex) {
			Throwable cause = Exceptions.unwrap(ex);
			if (cause instanceof InterruptedException) {
				// Reactor's iterator has cancelled the turn; the run is being cancelled.
				Thread.currentThread().interrupt();
				throw new RunException(context.getRunId(), cause);
			}
			throw ex;
		}

		if (!thought.isEmpty()) {
			frame(context, new ChatModelFrame.ReasoningComplete(thought.toString(), null));
		}
		frame(context, new ChatModelFrame.TextComplete(text.toString()));
		refuseUnfinished(completed, context);
		return text.toString();
	}

	private static void frame(ExecutionContext context, ChatModelFrame.Content frame) {
		context.getPipeline().publish(new ModelFrameEvent(context.getPath(), frame));
	}

	/**
	 * A refusal or a cancellation is not an answer, even with text before it.
	 * {@code max_tokens} and {@code max_turn_requests} are kept, as truncated answers,
	 * the way a model's {@code LENGTH} is.
	 */
	private void refuseUnfinished(AcpHarnessEvent.@Nullable Completed completed, ExecutionContext context) {
		String reason = (completed == null || completed.reason() == null) ? "end_turn" : completed.reason().value();
		if ("refusal".equals(reason) || "cancelled".equals(reason)) {
			throw new RunException(context.getRunId(), new IllegalStateException(
					"Runtime '" + client.runtimeId() + "' ended its turn with stop reason '" + reason + "'"));
		}
	}

	@SuppressWarnings("unchecked")
	private O output(String answer, ExecutionContext context) {
		BeanOutputConverter<O> converter = this.converter;
		if (converter == null) {
			// Only null when the output type is String.
			return (O) answer;
		}
		try {
			return converter.convert(answer);
		}
		catch (RuntimeException whole) {
			for (String candidate : fallbacks(answer)) {
				try {
					return converter.convert(candidate);
				}
				catch (RuntimeException ignored) {
					// Reported below, with the whole answer's failure.
				}
			}
			throw new RunException(context.getRunId(), new IllegalStateException("The answer of runtime '"
					+ client.runtimeId() + "' could not be read as " + getOutputType().getType().getTypeName(), whole));
		}
	}

	/**
	 * Where else the output may be, when the whole answer is not it. A coding agent tends
	 * to say what it is about to do before it answers, in the same message or in an
	 * earlier one (which the client separates with a blank line). So: its last fenced
	 * block, then JSON that starts after a blank line, the earliest first, so that the
	 * whole of a value is tried before any part of it.
	 */
	static List<String> fallbacks(String answer) {
		List<String> candidates = new ArrayList<>();
		Matcher fenced = FENCED.matcher(answer);
		String last = null;
		while (fenced.find()) {
			last = fenced.group(1);
		}
		if (last != null) {
			candidates.add(last);
		}
		Matcher blank = BLANK_LINE.matcher(answer);
		while (blank.find()) {
			String rest = answer.substring(blank.end()).strip();
			if (rest.startsWith("{") || rest.startsWith("[")) {
				candidates.add(rest);
			}
		}
		return candidates;
	}

	/**
	 * Builds an {@link AcpHarnessAgent}. {@code name(..)} and {@code description(..)} are
	 * required to use it as a tool.
	 *
	 * @param <I> the input type
	 * @param <O> the output type
	 */
	public static final class Builder<I, O> extends AbstractAgentBuilder<Builder<I, O>> {

		private final AcpHarnessClient client;

		private final ParameterizedTypeReference<I> inputType;

		private final ParameterizedTypeReference<O> outputType;

		private AcpHarnessOptions options = AcpHarnessOptions.none();

		private SessionMode sessionMode = SessionMode.EPHEMERAL;

		private @Nullable String instructions;

		private @Nullable Function<I, String> inputMapper;

		private Builder(AcpHarnessClient client, ParameterizedTypeReference<I> inputType,
				ParameterizedTypeReference<O> outputType) {
			this.client = client;
			this.inputType = inputType;
			this.outputType = outputType;
		}

		/**
		 * Sent before the conversation on the first turn of each ACP session: unlike a
		 * model's, an agent's session remembers them.
		 */
		public Builder<I, O> instructions(String instructions) {
			this.instructions = instructions;
			return this;
		}

		/** The model, mode, provider and timeout of this agent's turns. */
		public Builder<I, O> options(AcpHarnessOptions options) {
			this.options = options;
			return this;
		}

		/** The model, mode, provider and timeout of this agent's turns. */
		public Builder<I, O> options(Consumer<AcpHarnessOptions.Builder> customizer) {
			AcpHarnessOptions.Builder builder = AcpHarnessOptions.builder();
			customizer.accept(builder);
			this.options = builder.build();
			return this;
		}

		/** Which ACP session a turn runs in; {@link SessionMode#EPHEMERAL} by default. */
		public Builder<I, O> sessionMode(SessionMode sessionMode) {
			this.sessionMode = sessionMode;
			return this;
		}

		/** The text sent for an input, in place of the input or its JSON. */
		public Builder<I, O> inputMapper(Function<I, String> inputMapper) {
			this.inputMapper = inputMapper;
			return this;
		}

		public AcpHarnessAgent<I, O> build() {
			return new AcpHarnessAgent<>(this);
		}

	}

}
