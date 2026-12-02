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
import org.apache.druid.jackson.DefaultObjectMapper;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.List;

public class ShareGroupOffsetRangesTest
{
  @Test
  public void testRangesAreSortedAndMerged()
  {
    final ShareGroupOffsetRanges ranges = new ShareGroupOffsetRanges(
        null,
        List.of(range(200, 299), range(100, 149), range(150, 199), range(120, 130), range(400, 499))
    );
    Assertions.assertEquals(ShareGroupOffsetRanges.NO_WATERMARK, ranges.getWatermark());
    Assertions.assertEquals(List.of(range(100, 299), range(400, 499)), ranges.getRanges());
  }

  @Test
  public void testRangeStartingAtWatermarkIsFolded()
  {
    final ShareGroupOffsetRanges ranges = new ShareGroupOffsetRanges(
        5000L,
        List.of(range(5000, 5119), range(5200, 5299))
    );
    Assertions.assertEquals(5120, ranges.getWatermark());
    Assertions.assertEquals(List.of(range(5200, 5299)), ranges.getRanges());
  }

  @Test
  public void testRangesBelowWatermarkAreDroppedAndCrossingRangeIsFolded()
  {
    final ShareGroupOffsetRanges ranges = new ShareGroupOffsetRanges(
        5200L,
        List.of(range(5000, 5119), range(5150, 5250), range(5300, 5399))
    );
    Assertions.assertEquals(5251, ranges.getWatermark());
    Assertions.assertEquals(List.of(range(5300, 5399)), ranges.getRanges());
  }

  @Test
  public void testRangeAfterGapIsNotFolded()
  {
    final ShareGroupOffsetRanges ranges = new ShareGroupOffsetRanges(5000L, List.of(range(5001, 5099)));
    Assertions.assertEquals(5000, ranges.getWatermark());
    Assertions.assertEquals(List.of(range(5001, 5099)), ranges.getRanges());
  }

  @Test
  public void testNoWatermarkNeverFolds()
  {
    final ShareGroupOffsetRanges ranges = new ShareGroupOffsetRanges(null, List.of(range(0, 99)));
    Assertions.assertEquals(ShareGroupOffsetRanges.NO_WATERMARK, ranges.getWatermark());
    Assertions.assertEquals(List.of(range(0, 99)), ranges.getRanges());
  }

  @Test
  public void testWatermarkZeroFoldsRangeStartingAtZero()
  {
    final ShareGroupOffsetRanges ranges = new ShareGroupOffsetRanges(0L, List.of(range(0, 99)));
    Assertions.assertEquals(100, ranges.getWatermark());
    Assertions.assertEquals(List.of(), ranges.getRanges());
  }

  @Test
  public void testOverlaps()
  {
    final ShareGroupOffsetRanges committed = new ShareGroupOffsetRanges(
        5000L,
        List.of(range(5050, 5119), range(5200, 5299))
    );

    Assertions.assertTrue(committed.overlaps(range(4950, 4999)));
    Assertions.assertTrue(committed.overlaps(range(4990, 5010)));
    Assertions.assertTrue(committed.overlaps(range(5250, 5349)));
    Assertions.assertTrue(committed.overlaps(range(5119, 5120)));
    Assertions.assertTrue(committed.overlaps(range(5299, 5299)));
    Assertions.assertTrue(committed.overlaps(range(5000, 5500)));

    Assertions.assertFalse(committed.overlaps(range(5000, 5049)));
    Assertions.assertFalse(committed.overlaps(range(5120, 5199)));
    Assertions.assertFalse(committed.overlaps(range(5300, 5399)));
  }

  @Test
  public void testPlusUnionsRangesAndKeepsHigherWatermark()
  {
    final ShareGroupOffsetRanges a = new ShareGroupOffsetRanges(5000L, List.of(range(5050, 5119)));
    final ShareGroupOffsetRanges b = new ShareGroupOffsetRanges(4000L, List.of(range(5200, 5299)));
    final ShareGroupOffsetRanges expected = new ShareGroupOffsetRanges(
        5000L,
        List.of(range(5050, 5119), range(5200, 5299))
    );

    Assertions.assertEquals(expected, a.plus(b));
    Assertions.assertEquals(expected, b.plus(a));
  }

  @Test
  public void testPlusFoldsMergedRangeIntoWatermark()
  {
    final ShareGroupOffsetRanges committed = new ShareGroupOffsetRanges(5000L, List.of(range(5100, 5199)));
    final ShareGroupOffsetRanges claim = new ShareGroupOffsetRanges(null, List.of(range(5000, 5099)));

    Assertions.assertEquals(new ShareGroupOffsetRanges(5200L, List.of()), committed.plus(claim));
  }

  @Test
  public void testInvalidInput()
  {
    Assertions.assertThrows(DruidException.class, () -> range(-1, 5));
    Assertions.assertThrows(DruidException.class, () -> range(10, 9));
    Assertions.assertThrows(DruidException.class, () -> new ShareGroupOffsetRanges(-2L, null));
  }

  @Test
  public void testSerde() throws Exception
  {
    final ObjectMapper mapper = new DefaultObjectMapper();
    final ShareGroupOffsetRanges ranges = new ShareGroupOffsetRanges(
        5000L,
        List.of(range(5050, 5119), range(5200, 5299))
    );

    final String json = mapper.writeValueAsString(ranges);
    Assertions.assertEquals("{\"watermark\":5000,\"ranges\":[[5050,5119],[5200,5299]]}", json);
    Assertions.assertEquals(ranges, mapper.readValue(json, ShareGroupOffsetRanges.class));
  }

  private static ShareGroupOffsetRanges.Range range(final long first, final long last)
  {
    return new ShareGroupOffsetRanges.Range(first, last);
  }
}
