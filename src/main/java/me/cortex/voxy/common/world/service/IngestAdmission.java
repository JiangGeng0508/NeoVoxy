package me.cortex.voxy.common.world.service;

/** Only RETRY means that draining other work could make this submission fit. */
public enum IngestAdmission {
    ACCEPTED, RETRY, TOO_LARGE, REJECTED
}
