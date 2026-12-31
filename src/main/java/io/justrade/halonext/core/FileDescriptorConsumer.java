/*
 * Copyright 2026 halo-next authors
 * Licensed under the terms of the Apache License 2.0. Please refer to the accompanying LICENSE file.
 */

package io.justrade.halonext.core;

/**
 * Allocation-free visitor over per-data-file catalog descriptors. Implementations
 * must not retain the primitive arguments beyond the call; the engine may be
 * iterating a reused buffer.
 */
@FunctionalInterface
public interface FileDescriptorConsumer {

    /**
     * Receives one data file descriptor.
     *
     * @param fileId the data file id.
     * @param totalBytes total bytes written to the file.
     * @param staleBytes bytes in the file superseded by newer versions or deletes.
     */
    void accept(int fileId, long totalBytes, long staleBytes);
}
