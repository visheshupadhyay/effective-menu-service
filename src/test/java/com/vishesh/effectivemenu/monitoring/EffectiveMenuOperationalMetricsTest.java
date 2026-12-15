package com.vishesh.effectivemenu.monitoring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class EffectiveMenuOperationalMetricsTest {
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:30Z");
	private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

	@Test
	void newMetrics_startWithZeroCounters() {
		EffectiveMenuMetricsSnapshot snapshot = new EffectiveMenuOperationalMetrics(CLOCK).snapshot();

		assertAllCountersEqual(snapshot, 0);
		assertEquals(0, snapshot.lastPropagationLagSeconds());
	}

	@Test
	void recordMethods_updateCountersAndTimestamps() {
		EffectiveMenuOperationalMetrics metrics = new EffectiveMenuOperationalMetrics(CLOCK);

		metrics.recordProcessed(Instant.parse("2026-01-01T00:00:20Z"));
		metrics.recordDuplicate();
		metrics.recordStale();
		metrics.recordFailure();
		metrics.recordDlq();
		metrics.recordCacheHit();
		metrics.recordCacheMiss();
		metrics.recordCacheReadFailure();
		metrics.recordCacheWrite();
		metrics.recordCacheWriteFailure();
		metrics.recordCacheEviction();
		metrics.recordCacheEvictionFailure();

		EffectiveMenuMetricsSnapshot snapshot = metrics.snapshot();
		assertAllCountersEqual(snapshot, 1);
		assertEquals(NOW, snapshot.lastProcessedAt());
		assertEquals(NOW, snapshot.lastFailureAt());
		assertEquals(10, snapshot.lastPropagationLagSeconds());
	}

	@Test
	void nullClock_isRejected() {
		assertThrows(IllegalArgumentException.class, () -> new EffectiveMenuOperationalMetrics(null));
	}

	private void assertAllCountersEqual(EffectiveMenuMetricsSnapshot snapshot, int expectedValue) {
		assertEquals(expectedValue, snapshot.processedEvents());
		assertEquals(expectedValue, snapshot.duplicateEventsIgnored());
		assertEquals(expectedValue, snapshot.staleEventsIgnored());
		assertEquals(expectedValue, snapshot.consumerFailures());
		assertEquals(expectedValue, snapshot.dlqEvents());
		assertEquals(expectedValue, snapshot.cacheHits());
		assertEquals(expectedValue, snapshot.cacheMisses());
		assertEquals(expectedValue, snapshot.cacheReadFailures());
		assertEquals(expectedValue, snapshot.cacheWrites());
		assertEquals(expectedValue, snapshot.cacheWriteFailures());
		assertEquals(expectedValue, snapshot.cacheEvictions());
		assertEquals(expectedValue, snapshot.cacheEvictionFailures());
	}
}
