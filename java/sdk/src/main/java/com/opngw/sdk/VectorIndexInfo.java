package com.opngw.sdk;

/**
 * What {@link VectorizeIndex#describe()} returns.
 *
 * @param dimensions the index's dimensions; 0 while neither the manifest nor a first write fixed
 *     them
 * @param metric {@code cosine}, {@code euclidean} or {@code dot-product}
 * @param vectorCount the vectors in the index
 * @param processedUpToDatetime the time of the last mutation in Unix milliseconds (0 before any)
 * @param processedUpToMutation the last mutation's counter
 */
public record VectorIndexInfo(
    long dimensions,
    String metric,
    long vectorCount,
    long processedUpToDatetime,
    long processedUpToMutation) {}
