package com.soliscode.simulator.agent.api;

/** Context passed to {@link Agent#onStart}. */
public record StartContext(KernelHandle kernel) { }
