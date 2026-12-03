package org.springaicommunity.acp.harness.agent;

import org.junit.jupiter.api.condition.EnabledIf;
import org.springaicommunity.acp.harness.goose.GooseRuntime;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;
import org.springaicommunity.acp.harness.test.AcpHarnessProbe;

/** {@link AcpHarnessAgentLiveSuite} against a real {@code goose acp}. */
@EnabledIf("usable")
class GooseAgentLiveTests extends AcpHarnessAgentLiveSuite {

	static boolean usable() {
		return AcpHarnessProbe.isUsable(new GooseRuntime());
	}

	@Override
	protected AcpHarnessRuntime runtime() {
		return new GooseRuntime();
	}

}
