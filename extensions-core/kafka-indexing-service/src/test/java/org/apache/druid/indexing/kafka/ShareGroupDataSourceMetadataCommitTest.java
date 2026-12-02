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
import org.apache.druid.indexing.overlord.SegmentPublishResult;
import org.apache.druid.indexing.overlord.Segments;
import org.apache.druid.java.util.common.Intervals;
import org.apache.druid.java.util.metrics.StubServiceEmitter;
import org.apache.druid.metadata.IndexerSQLMetadataStorageCoordinator;
import org.apache.druid.metadata.MetadataStorageTablesConfig;
import org.apache.druid.metadata.SegmentsMetadataManagerConfig;
import org.apache.druid.metadata.TestDerbyConnector;
import org.apache.druid.metadata.segment.SqlSegmentMetadataTransactionFactory;
import org.apache.druid.metadata.segment.cache.NoopSegmentMetadataCache;
import org.apache.druid.metadata.segment.cache.SegmentMetadataCache;
import org.apache.druid.segment.TestHelper;
import org.apache.druid.segment.metadata.CentralizedDatasourceSchemaConfig;
import org.apache.druid.segment.metadata.HeapMemoryIndexingStateStorage;
import org.apache.druid.segment.metadata.SegmentSchemaManager;
import org.apache.druid.server.coordinator.simulate.TestDruidLeaderSelector;
import org.apache.druid.timeline.DataSegment;
import org.apache.druid.timeline.SegmentId;
import org.apache.druid.timeline.partition.NumberedShardSpec;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Commits claims through {@link IndexerSQLMetadataStorageCoordinator#commitAppendSegmentsAndMetadata} on Derby, the
 * path that {@code SegmentTransactionalAppendAction.forSegmentsAndMetadata} uses.
 */
public class ShareGroupDataSourceMetadataCommitTest
{
  private static final String DATASOURCE = "orders";
  private static final String SUPERVISOR_ID = "orders_share_group";
  private static final String TOPIC = "orders";

  @RegisterExtension
  public final TestDerbyConnector.DerbyConnectorRule derbyConnectorRule = new TestDerbyConnector.DerbyConnectorRule();

  private IndexerSQLMetadataStorageCoordinator coordinator;
  private int nextPartitionNum;

  @BeforeEach
  public void setUp()
  {
    final ObjectMapper mapper = TestHelper.makeJsonMapper();
    new KafkaIndexTaskModule().getJacksonModules().forEach(mapper::registerModule);
    final TestDerbyConnector connector = derbyConnectorRule.getConnector();
    final MetadataStorageTablesConfig tablesConfig = derbyConnectorRule.metadataTablesConfigSupplier().get();
    connector.createDataSourceTable();
    connector.createSegmentSchemasTable();
    connector.createSegmentTable();
    connector.createUpgradeSegmentsTable();
    connector.createPendingSegmentsTable();

    final TestDruidLeaderSelector leaderSelector = new TestDruidLeaderSelector();
    leaderSelector.becomeLeader();
    final SqlSegmentMetadataTransactionFactory transactionFactory = new SqlSegmentMetadataTransactionFactory(
        mapper,
        tablesConfig,
        connector,
        leaderSelector,
        NoopSegmentMetadataCache.instance(),
        new SegmentsMetadataManagerConfig(null, SegmentMetadataCache.UsageMode.NEVER, null),
        new StubServiceEmitter()
    );
    coordinator = new IndexerSQLMetadataStorageCoordinator(
        transactionFactory,
        mapper,
        tablesConfig,
        connector,
        new SegmentSchemaManager(tablesConfig, mapper, connector),
        CentralizedDatasourceSchemaConfig.create(),
        new HeapMemoryIndexingStateStorage()
    );
    nextPartitionNum = 0;
  }

  @Test
  public void testDuplicateOffsetsAreRefusedInTheMetadataTransaction()
  {
    Assertions.assertTrue(commit(claim(0, 99), claim(0, 99)).isSuccess());

    final SegmentPublishResult duplicate = commit(claim(50, 149), claim(50, 149));
    Assertions.assertFalse(duplicate.isSuccess());
    Assertions.assertFalse(duplicate.isRetryable());

    Assertions.assertTrue(commit(claim(100, 149), claim(100, 149)).isSuccess());
    Assertions.assertTrue(commit(claim(200, 249), claim(200, 249).withStartOffsets(Map.of(0, 150L))).isSuccess());
    Assertions.assertFalse(commit(claim(120, 129), claim(120, 129)).isSuccess());

    Assertions.assertEquals(
        new ShareGroupDataSourceMetadata(
            TOPIC,
            null,
            Map.of(0, new ShareGroupOffsetRanges(150L, List.of(new ShareGroupOffsetRanges.Range(200, 249))))
        ),
        coordinator.retrieveDataSourceMetadata(SUPERVISOR_ID)
    );
    Assertions.assertEquals(3, coordinator.retrieveAllUsedSegments(DATASOURCE, Segments.INCLUDING_OVERSHADOWED).size());
  }

  private SegmentPublishResult commit(final ShareGroupDataSourceMetadata start, final ShareGroupDataSourceMetadata end)
  {
    return coordinator.commitAppendSegmentsAndMetadata(
        Set.of(nextSegment()),
        Map.of(),
        SUPERVISOR_ID,
        start,
        end,
        "share-task",
        null
    );
  }

  private DataSegment nextSegment()
  {
    final int partitionNum = nextPartitionNum++;
    return DataSegment.builder(SegmentId.of(DATASOURCE, Intervals.of("2026-12-01/2026-12-02"), "v1", partitionNum))
                      .shardSpec(new NumberedShardSpec(partitionNum, 0))
                      .loadSpec(Map.of("type", "local", "path", "/tmp/segment-" + partitionNum))
                      .size(100)
                      .build();
  }

  private static ShareGroupDataSourceMetadata claim(final long first, final long last)
  {
    return ShareGroupDataSourceMetadata.claim(
        TOPIC,
        null,
        Map.of(0, List.of(new ShareGroupOffsetRanges.Range(first, last)))
    );
  }
}
