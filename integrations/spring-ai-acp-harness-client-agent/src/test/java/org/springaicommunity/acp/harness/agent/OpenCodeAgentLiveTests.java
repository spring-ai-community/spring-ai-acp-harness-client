package org.springaicommunity.acp.harness.agent;

import org.junit.jupiter.api.condition.EnabledIf;
import org.springaicommunity.acp.harness.opencode.OpenCodeRuntime;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.test.AcpHarnessProbe;

/** {@link AcpHarnessAgentLiveSuite} against a real {@code opencode acp}. */
@EnabledIf("usable")
class OpenCodeAgentLiveTests extends AcpHarnessAgentLiveSuite {

	static boolean usable() {
		return AcpHarnessProbe.isUsable(new OpenCodeRuntime());
	}

	@Override
	protected AcpHarnessRuntime runtime() {
		return new OpenCodeRuntime();
	}

	/** OpenCode's model ids carry their provider. */
	@Override
	protected String preferredModel() {
		return "openai/gpt-6-luna";
	}

}
