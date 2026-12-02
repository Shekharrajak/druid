/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.druid.indexing.kafka;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import org.apache.druid.error.DruidException;
import org.apache.druid.error.InvalidInput;
import org.apache.druid.indexing.overlord.DataSourceMetadata;

import javax.annotation.Nullable;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Datasource metadata for share-group ingestion: the Kafka offsets that Druid has committed, per partition.
 * <p>
 * A task commits a batch with a claim, which lists the batch offsets. The claim is the start metadata of the commit,
 * and the same claim with each partition's share-partition start offset is the end metadata. {@link #matches} accepts
 * the claim only if none of its offsets are committed yet, and {@link #plus} adds them, in the same metadata
 * transaction as the segments. A redelivered or late copy of a record therefore can never be committed twice.
 * <p>
 * Stored example: {@code {"type": "kafka_share_group", "topic": "orders", "partitions": {"0": {"watermark": 5000,
 * "ranges": [[5050, 5119], [5200, 5299]]}}}}
 */
@JsonPropertyOrder({"topic", "topicId", "partitions"})
public class ShareGroupDataSourceMetadata implements DataSourceMetadata
{
  public static final String TYPE = "kafka_share_group";

  private final String topic;
  @Nullable
  private final String topicId;
  private final Map<Integer, ShareGroupOffsetRanges> partitions;

  @JsonCreator
  public ShareGroupDataSourceMetadata(
      @JsonProperty("topic") final String topic,
      @JsonProperty("topicId") @Nullable final String topicId,
      @JsonProperty("partitions") @Nullable final Map<Integer, ShareGroupOffsetRanges> partitions
  )
  {
    if (topic == null || topic.isEmpty()) {
      throw InvalidInput.exception("Topic must be set in share-group datasource metadata.");
    }
    this.topic = topic;
    this.topicId = topicId;
    this.partitions = Collections.unmodifiableMap(new TreeMap<>(partitions == null ? Map.of() : partitions));
  }

  /**
   * Returns a claim for the given offsets, to use as the start metadata of a commit.
   */
  public static ShareGroupDataSourceMetadata claim(
      final String topic,
      @Nullable final String topicId,
      final Map<Integer, List<ShareGroupOffsetRanges.Range>> offsets
  )
  {
    final Map<Integer, ShareGroupOffsetRanges> partitions = new TreeMap<>();
    offsets.forEach(
        (partition, ranges) -> partitions.put(partition, new ShareGroupOffsetRanges(ShareGroupOffsetRanges.NO_WATERMARK, ranges))
    );
    return new ShareGroupDataSourceMetadata(topic, topicId, partitions);
  }

  /**
   * Returns this claim with each partition's share-partition start offset as its watermark, to use as the end
   * metadata of a commit. Kafka never delivers an offset below the start offset again, so those offsets are done.
   */
  public ShareGroupDataSourceMetadata withStartOffsets(final Map<Integer, Long> startOffsets)
  {
    final Map<Integer, ShareGroupOffsetRanges> updated = new TreeMap<>(partitions);
    startOffsets.forEach(
        (partition, startOffset) -> updated.merge(
            partition,
            new ShareGroupOffsetRanges(startOffset, null),
            ShareGroupOffsetRanges::plus
        )
    );
    return new ShareGroupDataSourceMetadata(topic, topicId, updated);
  }

  @JsonProperty
  public String getTopic()
  {
    return topic;
  }

  @Nullable
  @JsonProperty
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public String getTopicId()
  {
    return topicId;
  }

  @JsonProperty
  public Map<Integer, ShareGroupOffsetRanges> getPartitions()
  {
    return partitions;
  }

  @Override
  public boolean isValidStart()
  {
    return true;
  }

  @Override
  public DataSourceMetadata asStartMetadata()
  {
    return this;
  }

  /**
   * Returns true if this claim can be committed on top of {@code other}, the stored metadata: same topic, and no
   * claimed offset is below a stored watermark or inside a stored range. Watermarks of this instance are not claims,
   * so they are not checked.
   */
  @Override
  public boolean matches(final DataSourceMetadata other)
  {
    if (!(other instanceof ShareGroupDataSourceMetadata)) {
      return false;
    }
    final ShareGroupDataSourceMetadata stored = (ShareGroupDataSourceMetadata) other;
    if (!isSameTopic(stored)) {
      return false;
    }
    for (final Map.Entry<Integer, ShareGroupOffsetRanges> entry : partitions.entrySet()) {
      final ShareGroupOffsetRanges committed = stored.partitions.get(entry.getKey());
      if (committed == null) {
        continue;
      }
      for (final ShareGroupOffsetRanges.Range range : entry.getValue().getRanges()) {
        if (committed.overlaps(range)) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * Returns this metadata with {@code other} merged in: per partition, the union of the ranges and the higher
   * watermark.
   */
  @Override
  public DataSourceMetadata plus(final DataSourceMetadata other)
  {
    final ShareGroupDataSourceMetadata that = asShareGroupMetadata(other);
    if (!isSameTopic(that)) {
      // Different topic: prefer "other", as SeekableStreamEndSequenceNumbers#plus does.
      return that;
    }
    final Map<Integer, ShareGroupOffsetRanges> merged = new TreeMap<>(partitions);
    that.partitions.forEach((partition, ranges) -> merged.merge(partition, ranges, ShareGroupOffsetRanges::plus));
    return new ShareGroupDataSourceMetadata(topic, that.topicId != null ? that.topicId : topicId, merged);
  }

  /**
   * Returns this metadata without the partitions of {@code other}, for example to reset them.
   */
  @Override
  public DataSourceMetadata minus(final DataSourceMetadata other)
  {
    final ShareGroupDataSourceMetadata that = asShareGroupMetadata(other);
    if (!isSameTopic(that)) {
      // Different topic: prefer "this", as SeekableStreamEndSequenceNumbers#minus does.
      return this;
    }
    final Map<Integer, ShareGroupOffsetRanges> remaining = new TreeMap<>(partitions);
    remaining.keySet().removeAll(that.partitions.keySet());
    return new ShareGroupDataSourceMetadata(topic, topicId, remaining);
  }

  private boolean isSameTopic(final ShareGroupDataSourceMetadata other)
  {
    return topic.equals(other.topic) && (topicId == null || other.topicId == null || topicId.equals(other.topicId));
  }

  private static ShareGroupDataSourceMetadata asShareGroupMetadata(final DataSourceMetadata other)
  {
    if (!(other instanceof ShareGroupDataSourceMetadata)) {
      throw DruidException.defensive(
          "Expected datasource metadata of type[%s], got[%s].",
          ShareGroupDataSourceMetadata.class.getName(),
          other == null ? null : other.getClass().getName()
      );
    }
    return (ShareGroupDataSourceMetadata) other;
  }

  @Override
  public boolean equals(final Object o)
  {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final ShareGroupDataSourceMetadata that = (ShareGroupDataSourceMetadata) o;
    return topic.equals(that.topic) && Objects.equals(topicId, that.topicId) && partitions.equals(that.partitions);
  }

  @Override
  public int hashCode()
  {
    return Objects.hash(topic, topicId, partitions);
  }

  @Override
  public String toString()
  {
    return "ShareGroupDataSourceMetadata{topic='" + topic + "', topicId=" + topicId + ", partitions=" + partitions + '}';
  }
}
