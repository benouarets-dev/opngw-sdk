package com.opngw.sdk;

/**
 * Why a workflow instance errored ({@link InstanceStatus#error()}).
 *
 * @param name the error's name ({@code Error}, …)
 * @param message its message
 */
public record InstanceError(String name, String message) {}
