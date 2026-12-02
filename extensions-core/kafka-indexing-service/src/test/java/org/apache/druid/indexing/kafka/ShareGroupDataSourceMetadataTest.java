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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.druid.error.DruidException;
import org.apache.druid.indexing.overlord.DataSourceMetadata;
import org.apache.druid.indexing.overlord.ObjectMetadata;
import org.apache.druid.jackson.DefaultObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Map;

public class ShareGroupDataSourceMetadataTest
{
  private static final String TOPIC = "orders";

  @Test
  public void testClaimMatchesOnlyNewOffsets()
  {
    final ShareGroupDataSourceMetadata stored = stored(null);

    Assertions.assertTrue(claim(0, 5300, 5399).matches(stored));
    Assertions.assertTrue(claim(0, 5120, 5199).matches(stored));
    Assertions.assertTrue(claim(1, 0, 99).matches(stored));

    Assertions.assertFalse(claim(0, 5250, 5349).matches(stored));
    Assertions.assertFalse(claim(0, 4950, 4999).matches(stored));
  }

  @Test
  public void testClaimFailsIfAnyRangeOverlaps()
  {
    final ShareGroupDataSourceMetadata claim = ShareGroupDataSourceMetadata.claim(
        TOPIC,
        null,
        Map.of(0, List.of(range(5300, 5399), range(5100, 5100)), 1, List.of(range(0, 9)))
    );
    Assertions.assertFalse(claim.matches(stored(null)));
  }

  @Test
  public void testPlusAddsClaimAndRaisesWatermarkToStartOffset()
  {
    final DataSourceMetadata result = stored(null).plus(claim(0, 5300, 5399).withStartOffsets(Map.of(0, 5200L)));
    Assertions.assertEquals(
        new ShareGroupDataSourceMetadata(TOPIC, null, Map.of(0, new ShareGroupOffsetRanges(5400L, List.of()))),
        result
    );
  }

  @Test
  public void testWatermarkNeverMovesBack()
  {
    final DataSourceMetadata result = stored(null).plus(claim(0, 5300, 5399).withStartOffsets(Map.of(0, 4000L)));
    Assertions.assertEquals(
        new ShareGroupDataSourceMetadata(
            TOPIC,
            null,
            Map.of(0, new ShareGroupOffsetRanges(5000L, List.of(range(5050, 5119), range(5200, 5399))))
        ),
        result
    );
  }

  @Test
  public void testStartOffsetForUnclaimedPartitionIsKept()
  {
    final ShareGroupDataSourceMetadata end = claim(0, 5300, 5399).withStartOffsets(Map.of(1, 700L));
    Assertions.assertEquals(new ShareGroupOffsetRanges(700L, null), end.getPartitions().get(1));
  }

  @Test
  public void testPlusIsCommutativeWhenClaimMatches()
  {
    final ShareGroupDataSourceMetadata stored = stored("id-1");
    final ShareGroupDataSourceMetadata claim = claim(0, 5300, 5399);

    Assertions.assertTrue(claim.matches(stored));
    Assertions.assertEquals(stored.plus(claim), claim.plus(stored));
  }

  @Test
  public void testDifferentTopicOrTopicIdDoesNotMatch()
  {
    final ShareGroupDataSourceMetadata stored = stored("id-1");
    final Map<Integer, List<ShareGroupOffsetRanges.Range>> offsets = Map.of(0, List.of(range(5300, 5399)));

    Assertions.assertFalse(ShareGroupDataSourceMetadata.claim("payments", null, offsets).matches(stored));
    Assertions.assertFalse(ShareGroupDataSourceMetadata.claim(TOPIC, "id-2", offsets).matches(stored));
    Assertions.assertTrue(ShareGroupDataSourceMetadata.claim(TOPIC, "id-1", offsets).matches(stored));
    Assertions.assertTrue(ShareGroupDataSourceMetadata.claim(TOPIC, null, offsets).matches(stored));
  }

  @Test
  public void testPlusAndMinusWithDifferentTopic()
  {
    final ShareGroupDataSourceMetadata stored = stored(null);
    final ShareGroupDataSourceMetadata other = ShareGroupDataSourceMetadata.claim(
        "payments",
        null,
        Map.of(0, List.of(range(0, 9)))
    );

    Assertions.assertEquals(other, stored.plus(other));
    Assertions.assertEquals(stored, stored.minus(other));
  }

  @Test
  public void testMinusRemovesPartitions()
  {
    final ShareGroupDataSourceMetadata both = new ShareGroupDataSourceMetadata(
        TOPIC,
        null,
        Map.of(
            0, new ShareGroupOffsetRanges(5000L, List.of(range(5050, 5119))),
            1, new ShareGroupOffsetRanges(700L, null)
        )
    );

    Assertions.assertEquals(
        new ShareGroupDataSourceMetadata(TOPIC, null, Map.of(1, new ShareGroupOffsetRanges(700L, null))),
        both.minus(claim(0, 0, 0))
    );
  }

  @Test
  public void testOtherMetadataTypes()
  {
    final ShareGroupDataSourceMetadata claim = claim(0, 0, 9);

    Assertions.assertFalse(claim.matches(new ObjectMetadata(null)));
    Assertions.assertThrows(DruidException.class, () -> claim.plus(new ObjectMetadata(null)));
    Assertions.assertThrows(DruidException.class, () -> claim.minus(new ObjectMetadata(null)));
  }

  @Test
  public void testIsValidStartAndAsStartMetadata()
  {
    final ShareGroupDataSourceMetadata claim = claim(0, 0, 9);

    Assertions.assertTrue(claim.isValidStart());
    Assertions.assertSame(claim, claim.asStartMetadata());
  }

  @Test
  public void testMissingTopicIsRejected()
  {
    Assertions.assertThrows(DruidException.class, () -> new ShareGroupDataSourceMetadata(null, null, null));
    Assertions.assertThrows(DruidException.class, () -> new ShareGroupDataSourceMetadata("", null, null));
  }

  /**
   * Replays commits through the same decisions as
   * {@code IndexerSQLMetadataStorageCoordinator#updateDataSourceMetadataInTransaction}.
   */
  @Test
  public void testCommitDecisions()
  {
    DataSourceMetadata stored = commit(null, claim(0, 0, 99), claim(0, 0, 99));
    Assertions.assertNotNull(stored);

    // A redelivered copy of 50-99 comes back in a batch with 100-149: refused.
    Assertions.assertNull(commit(stored, claim(0, 50, 149), claim(0, 50, 149)));

    // The task ACCEPTs 50-99 and commits only the new offsets.
    stored = commit(stored, claim(0, 100, 149), claim(0, 100, 149));
    Assertions.assertNotNull(stored);

    // Kafka's start offset has moved past 149, so everything below 150 is done.
    stored = commit(stored, claim(0, 200, 249), claim(0, 200, 249).withStartOffsets(Map.of(0, 150L)));
    Assertions.assertEquals(
        new ShareGroupDataSourceMetadata(TOPIC, null, Map.of(0, new ShareGroupOffsetRanges(150L, List.of(range(200, 249))))),
        stored
    );

    // A slow task commits its old copy of 120-129: refused, it is below the watermark.
    Assertions.assertNull(commit(stored, claim(0, 120, 129), claim(0, 120, 129)));
  }

  @Test
  public void testSerdeAsDataSourceMetadata() throws Exception
  {
    final ObjectMapper mapper = new DefaultObjectMapper();
    new KafkaIndexTaskModule().getJacksonModules().forEach(mapper::registerModule);
    final ShareGroupDataSourceMetadata metadata = stored("id-1");

    final String json = mapper.writeValueAsString(metadata);
    Assertions.assertEquals(
        "{\"type\":\"kafka_share_group\",\"topic\":\"orders\",\"topicId\":\"id-1\","
        + "\"partitions\":{\"0\":{\"watermark\":5000,\"ranges\":[[5050,5119],[5200,5299]]}}}",
        json
    );
    Assertions.assertEquals(metadata, mapper.readValue(json, DataSourceMetadata.class));
  }

  @Nullable
  private static DataSourceMetadata commit(
      @Nullable final DataSourceMetadata stored,
      final DataSourceMetadata start,
      final DataSourceMetadata end
  )
  {
    if (stored == null) {
      return start.isValidStart() ? end : null;
    }
    return start.asStartMetadata().matches(stored.asStartMetadata()) ? stored.plus(end) : null;
  }

  private static ShareGroupDataSourceMetadata stored(@Nullable final String topicId)
  {
    return new ShareGroupDataSourceMetadata(
        TOPIC,
        topicId,
        Map.of(0, new ShareGroupOffsetRanges(5000L, List.of(range(5050, 5119), range(5200, 5299))))
    );
  }

  private static ShareGroupDataSourceMetadata claim(final int partition, final long first, final long last)
  {
    return ShareGroupDataSourceMetadata.claim(TOPIC, null, Map.of(partition, List.of(range(first, last))));
  }

  private static ShareGroupOffsetRanges.Range range(final long first, final long last)
  {
    return new ShareGroupOffsetRanges.Range(first, last);
  }
}
