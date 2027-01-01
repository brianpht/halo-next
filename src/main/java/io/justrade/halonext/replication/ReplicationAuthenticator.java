/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.replication;

/**
 * Authenticates an incoming replication connection from the token it presents in the
 * handshake (ADR-0014). halo-next bundles no cryptography: the default
 * {@link #ACCEPT_ALL} accepts every connection, and deployments that need access control
 * supply their own check (for example a shared-secret comparison) while confidentiality
 * is provided by the deployment (a private network or a TLS-terminating proxy).
 */
@FunctionalInterface
public interface ReplicationAuthenticator {

    /**
     * Returns true if a connection presenting {@code token} may replicate.
     *
     * @param token the token bytes from the handshake (possibly empty, never null).
     * @return true to accept the connection, false to reject it.
     */
    boolean authenticate(byte[] token);

    /** Accepts every connection. Safe only on a trusted / private network. */
    ReplicationAuthenticator ACCEPT_ALL = token -> true;
}
