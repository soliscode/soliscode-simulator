package com.soliscode.simulator.agent.api;

/** Context passed to {@link Agent#onInit}. */
public record InitContext(KernelHandle kernel) { }
