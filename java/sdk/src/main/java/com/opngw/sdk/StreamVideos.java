package com.opngw.sdk;

import java.util.List;
import java.util.Map;

/** A stream binding's videos ({@code videos} in Cloudflare's binding). */
public final class StreamVideos {
  private final StreamBinding stream;

  StreamVideos(StreamBinding stream) {
    this.stream = stream;
  }

  /** Every video (up to 1000), newest first. */
  public List<StreamVideo> list() {
    return list(StreamListParams.defaults());
  }

  /** The videos created before or after a time. */
  public List<StreamVideo> list(StreamListParams params) {
    Map<String, String> q = StreamBinding.map();
    if (params != null) {
      q.put("limit", params.limit() == null ? null : params.limit().toString());
      q.put("before", params.before() == null ? null : params.before().toString());
      q.put("beforeComp", params.beforeComp());
      q.put("after", params.after() == null ? null : params.after().toString());
      q.put("afterComp", params.afterComp());
    }
    return stream.list(
        stream.call("GET", "videos" + StreamBinding.query(q), null), StreamVideo.class);
  }
}
