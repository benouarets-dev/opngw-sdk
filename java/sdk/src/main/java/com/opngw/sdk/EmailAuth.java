package com.opngw.sdk;

/**
 * SPF, DKIM and DMARC of a received message, as the edge checked them ({@code pass}, {@code fail},
 * {@code none}, …).
 *
 * @param spf the SPF result
 * @param dkim the DKIM result
 * @param dmarc the DMARC result
 * @param dmarcPolicy the From domain's DMARC policy ({@code none}, {@code quarantine}, {@code
 *     reject}), {@code null} when it has none
 */
public record EmailAuth(String spf, String dkim, String dmarc, String dmarcPolicy) {}
