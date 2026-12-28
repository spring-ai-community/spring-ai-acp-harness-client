package org.springaicommunity.acp.harness.test;

import org.springaicommunity.acp.harness.config.AcpHarnessSettings;
import org.springaicommunity.acp.harness.runtime.AcpHarnessLaunchSpec;
import org.springaicommunity.acp.harness.runtime.AcpHarnessRuntime;

/**
 * The runtime of a {@link ScriptedAcpAgent}: it names no agent and launches nothing, and
 * otherwise has every default. Extend it to test what an adapter can change.
 */
public class ScriptedRuntime implements AcpHarnessRuntime {

	@Override
	public String id() {
		return "scripted";
	}

	@Override
	public AcpHarnessLaunchSpec launch(AcpHarnessSettings settings) {
		throw new UnsupportedOperationException("the scripted agent is already running");
	}

}
