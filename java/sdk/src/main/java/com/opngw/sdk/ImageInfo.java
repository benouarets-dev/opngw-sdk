package com.opngw.sdk;

/**
 * What {@link ImagesBinding#info(byte[])} returns; an SVG image has its format only.
 *
 * @param format the MIME type ({@code image/png}, …)
 * @param fileSize the size in bytes, {@code null} for SVG
 * @param width the width in pixels, {@code null} for SVG
 * @param height the height in pixels, {@code null} for SVG
 */
public record ImageInfo(String format, Long fileSize, Long width, Long height) {}
