package com.example.sandboxagent.sandbox;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;

/** Settings for the sandboxes the agent creates. See {@code application.properties}. */
@ConfigMapping(prefix = "sandbox")
public interface SandboxConfig {

    /** The SandboxTemplate every new sandbox is created from. */
    String namespace();

    String template();

    /** Prefix of the sandbox names. A session's sandbox is named {@code <prefix>-<session id>}. */
    @WithDefault("qsa")
    String namePrefix();

    /** Lifetime of a new sandbox. kagent does not extend it when the sandbox is used. */
    Duration ttl();

    Duration idleSuspend();

    Duration idleDelete();

    Duration reapInterval();

    boolean suspendOnShutdown();

    /** How long to wait for a sandbox to become ready after a create or resume. */
    Duration readyTimeout();

    /** The longest one command may run before the agent kills it. */
    Duration execTimeout();
}
