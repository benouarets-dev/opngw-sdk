package com.opngw.sdk;

/**
 * What {@link EmailBinding#send(EmailMessageBuilder)} returns, as Cloudflare's {@code
 * EmailSendResult}.
 *
 * @param messageId the message's {@code Message-ID} header ({@code <…@domain>}); {@link
 *     EmailBinding#status(String)} takes it
 */
public record EmailSendResult(String messageId) {}
