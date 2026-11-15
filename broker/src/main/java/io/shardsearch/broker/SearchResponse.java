package io.shardsearch.broker;

import java.util.List;

/**
 * What the REST API returns.
 *
 * @param partial      true if at least one shard did not answer in time: the hits are the best
 *                     of the shards that did, never an error
 * @param failedShards shard ids that contributed nothing
 * @param cached       served from the broker's result cache
 */
public record SearchResponse(String query, List<String> terms, String operator, List<Result> results,
                             long matched, boolean partial, List<Integer> failedShards, boolean cached,
                             double tookMillis, List<ShardStatus> shards) {

    /** One ranked hit. */
    public record Result(long id, String title, double score, String snippet, int shard, String url) {
    }

    /** How one shard did for this query. */
    public record ShardStatus(int shard, String replica, boolean ok, double tookMillis, String error) {
    }
}
