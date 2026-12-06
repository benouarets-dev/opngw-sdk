package com.opngw.sdk;

/**
 * A video's downloads (Cloudflare's {@code StreamDownloadGetResponse}); only the default MP4 exists
 * on opngw.
 *
 * @param defaultDownload the MP4 ({@code default}), or null
 * @param audio the audio download, or null
 */
public record StreamDownloads(Download defaultDownload, Download audio) {

  /**
   * One download.
   *
   * @param status {@code ready}, {@code inprogress} or {@code error}
   * @param url its URL
   * @param percentComplete the progress in percent
   */
  public record Download(String status, String url, Double percentComplete) {}
}
