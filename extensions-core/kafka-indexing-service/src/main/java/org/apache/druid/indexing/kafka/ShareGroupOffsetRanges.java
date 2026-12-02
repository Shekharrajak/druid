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
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import org.apache.druid.error.InvalidInput;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Committed offsets of one share-group partition: every offset below {@link #getWatermark()} is done, and every
 * offset in {@link #getRanges()} was committed with segments.
 * <p>
 * Instances are always canonical: ranges are sorted and merged, ranges below the watermark are dropped, and a range
 * that starts at or below the watermark is folded into it. For example, watermark 5000 with ranges 5000-5119 and
 * 5200-5299 becomes watermark 5120 with range 5200-5299.
 */
@JsonPropertyOrder({"watermark", "ranges"})
public class ShareGroupOffsetRanges
{
  /**
   * Watermark that says nothing about lower offsets, so no range is ever folded into it. Claims use it.
   */
  public static final long NO_WATERMARK = -1;

  private final long watermark;
  private final List<Range> ranges;

  @JsonCreator
  public ShareGroupOffsetRanges(
      @JsonProperty("watermark") @Nullable final Long watermark,
      @JsonProperty("ranges") @Nullable final List<Range> ranges
  )
  {
    final long requestedWatermark = watermark == null ? NO_WATERMARK : watermark;
    if (requestedWatermark < NO_WATERMARK) {
      throw InvalidInput.exception("Watermark[%d] must be [%d] or greater.", requestedWatermark, NO_WATERMARK);
    }

    final List<Range> sorted = new ArrayList<>(ranges == null ? List.of() : ranges);
    sorted.sort(Comparator.comparingLong(Range::getFirst));

    long canonicalWatermark = requestedWatermark;
    final List<Range> canonical = new ArrayList<>();
    for (final Range range : sorted) {
      if (range.getLast() < canonicalWatermark) {
        continue;
      }
      if (range.getFirst() <= canonicalWatermark) {
        canonicalWatermark = range.getLast() + 1;
        continue;
      }
      final int lastIndex = canonical.size() - 1;
      if (lastIndex >= 0 && range.getFirst() <= canonical.get(lastIndex).getLast() + 1) {
        final Range previous = canonical.get(lastIndex);
        canonical.set(lastIndex, new Range(previous.getFirst(), Math.max(previous.getLast(), range.getLast())));
      } else {
        canonical.add(range);
      }
    }

    this.watermark = canonicalWatermark;
    this.ranges = List.copyOf(canonical);
  }

  @JsonProperty
  public long getWatermark()
  {
    return watermark;
  }

  @JsonProperty
  public List<Range> getRanges()
  {
    return ranges;
  }

  /**
   * Returns true if any offset of the given range is below the watermark or inside a committed range.
   */
  public boolean overlaps(final Range range)
  {
    if (range.getFirst() < watermark) {
      return true;
    }
    for (final Range committed : ranges) {
      if (committed.getFirst() > range.getLast()) {
        return false;
      }
      if (committed.getLast() >= range.getFirst()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns the union of both range sets, with the higher watermark.
   */
  public ShareGroupOffsetRanges plus(final ShareGroupOffsetRanges other)
  {
    final List<Range> union = new ArrayList<>(ranges);
    union.addAll(other.ranges);
    return new ShareGroupOffsetRanges(Math.max(watermark, other.watermark), union);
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
    final ShareGroupOffsetRanges that = (ShareGroupOffsetRanges) o;
    return watermark == that.watermark && ranges.equals(that.ranges);
  }

  @Override
  public int hashCode()
  {
    return Objects.hash(watermark, ranges);
  }

  @Override
  public String toString()
  {
    return "ShareGroupOffsetRanges{watermark=" + watermark + ", ranges=" + ranges + '}';
  }

  /**
   * Inclusive offset range, written as a two-element JSON array: {@code [first, last]}.
   */
  @JsonFormat(shape = JsonFormat.Shape.ARRAY)
  @JsonPropertyOrder({"first", "last"})
  public static class Range
  {
    private final long first;
    private final long last;

    @JsonCreator
    public Range(@JsonProperty("first") final long first, @JsonProperty("last") final long last)
    {
      if (first < 0 || last < first) {
        throw InvalidInput.exception("Offset range[%d, %d] must satisfy 0 <= first <= last.", first, last);
      }
      this.first = first;
      this.last = last;
    }

    @JsonProperty
    public long getFirst()
    {
      return first;
    }

    @JsonProperty
    public long getLast()
    {
      return last;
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
      final Range range = (Range) o;
      return first == range.first && last == range.last;
    }

    @Override
    public int hashCode()
    {
      return Objects.hash(first, last);
    }

    @Override
    public String toString()
    {
      return "[" + first + ", " + last + ']';
    }
  }
}
