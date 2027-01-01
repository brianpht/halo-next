/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

/**
 * Cross-process replication transport (ADR-0014): a TCP server that streams change deltas
 * from a source database and a reconnecting client that exposes them as a ChangeSource.
 */
package io.justrade.halonext.replication;
