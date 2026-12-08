package com.opngw.sdk;

/**
 * A component that called with a verified caller token, named by its SPIFFE ID; see {@link
 * CallerIdentity}.
 *
 * @param id {@code spiffe://opngw/component/<application>/<environment>/<component>}
 * @param application the application's id
 * @param environment the environment's name
 * @param component the component's name
 */
public record Caller(String id, String application, String environment, String component) {}
