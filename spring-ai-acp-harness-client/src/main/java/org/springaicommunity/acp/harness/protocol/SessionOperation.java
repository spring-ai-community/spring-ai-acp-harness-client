package org.springaicommunity.acp.harness.protocol;

/** The optional session methods, and the ACP capability that gates each. */
public enum SessionOperation {

	LIST("session/list"), LOAD("session/load"), RESUME("session/resume"), DELETE("session/delete"),
	CLOSE("session/close"), FORK("session/fork");

	private final String method;

	SessionOperation(String method) {
		this.method = method;
	}

	/** The method's name within its group, which is also the capability's. */
	public String capability() {
		return method.substring(method.indexOf('/') + 1);
	}

	/**
	 * The ACP method name, used in the exception message so an operator can grep the
	 * spec.
	 */
	public String method() {
		return method;
	}

}
