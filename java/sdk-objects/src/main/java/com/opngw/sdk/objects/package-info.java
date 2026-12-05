/**
 * Durable Object classes in Java, run in a class host (opngw ADR-0121): {@link ObjectHost} serves
 * the object protocol where the application answers invocations, classes extend {@link
 * DurableObject}, and each object has its {@link State}, {@link Storage} (SQLite in workerd's
 * layout), alarm and hibernating {@link WebSocket}s.
 */
package com.opngw.sdk.objects;
