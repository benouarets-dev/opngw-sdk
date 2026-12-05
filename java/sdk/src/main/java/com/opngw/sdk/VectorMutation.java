package com.opngw.sdk;

import java.util.List;

/**
 * What insert, upsert and deleteByIds did.
 *
 * @param mutationId the index's mutation counter after the call, as a decimal string
 * @param count the vectors written or deleted (insert leaves existing ids out)
 * @param ids their ids
 */
public record VectorMutation(String mutationId, long count, List<String> ids) {
  /** A mutation; the list is copied. */
  public VectorMutation {
    ids = List.copyOf(ids);
  }
}
