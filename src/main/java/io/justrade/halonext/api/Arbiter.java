/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.api;

/**
 * An optional external fencing arbiter consulted before a promotion (ADR-0015). The
 * epoch token alone prevents persistent split-brain (divergence that survives a
 * reconnection); to also prevent transient dual-writes during a partition, a deployment
 * supplies an {@code Arbiter} backed by an external lease (for example an etcd / ZooKeeper
 * / DynamoDB conditional write). halo-next bundles no coordinator: the default
 * {@link #ALWAYS} grants leadership unconditionally.
 */
@FunctionalInterface
public interface Arbiter {

    /**
     * Attempts to acquire exclusive leadership.
     *
     * @return true if leadership is held and the promotion may proceed, false to deny it.
     */
    boolean acquireLeadership();

    /** Grants leadership unconditionally (no external fencing). */
    Arbiter ALWAYS = () -> true;
}
