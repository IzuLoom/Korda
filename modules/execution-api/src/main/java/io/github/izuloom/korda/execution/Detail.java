package io.github.izuloom.korda.execution;

/**
 * Closed sealed union of durable {@link ExecutionEvent} payload variants serialized with explicit
 * case-sensitive simple record names as discriminators.
 */
public sealed interface Detail
        permits Changed, OutputAvailable, OutputGap, Sampled, Published, Fault, Recorded {}
