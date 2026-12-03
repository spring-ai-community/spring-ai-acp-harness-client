package org.springaicommunity.acp.harness.agent;

import org.springframework.ai.agent.AgentEvent;
import org.springaicommunity.acp.harness.event.AcpHarnessEvent;

/**
 * What an ACP agent did during a turn, other than speak: a tool call, a plan, a usage or
 * mode report, published on the run of an {@link AcpHarnessAgent}.
 *
 * <p>
 * Text and thoughts are not here: they are published as {@code ModelFrameEvent}s, so a
 * consumer of {@code AgentRun#events()} streams an ACP agent's answer the way it streams
 * a model's. A tool call is not a {@code ToolCallStartedEvent} either, because those are
 * calls the framework itself makes, through its {@code ToolCallInterceptor}s: publishing
 * one for a tool the agent ran on its own would suggest an interceptor could have
 * approved or skipped it. The agent's tools are governed by its permission policy.
 *
 * @param path the path of the context of the agent's run, empty for a top-level agent
 * @param runtimeId the runtime the event came from, like {@code goose}
 * @param event the event as the client reported it
 */
public record AcpHarnessAgentEvent(String path, String runtimeId, AcpHarnessEvent event) implements AgentEvent {
}
