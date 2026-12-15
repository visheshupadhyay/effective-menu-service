package com.vishesh.effectivemenu.snapshot.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.vishesh.effectivemenu.snapshot.cache.EffectiveMenuCache;
import com.vishesh.effectivemenu.snapshot.domain.EffectiveMenuSnapshot;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

@ExtendWith(MockitoExtension.class)
class EffectiveMenuSnapshotServiceTest {
	private static final long OUTLET_ID = 501L;
	private static final Duration CACHE_LOCK_TTL = Duration.ofSeconds(5);

	@Mock
	private EffectiveMenuSnapshotRepository repository;

	@Mock
	private EffectiveMenuCache cache;

	private EffectiveMenuSnapshotService service;
	private EffectiveMenuSnapshot snapshot;

	@BeforeEach
	void setUp() throws Exception {
		service = new EffectiveMenuSnapshotService(repository, cache);
		var menu = new ObjectMapper().readTree("{\"items\":[]}");
		var timestamp = Instant.parse("2026-01-01T00:00:00Z");
		snapshot = new EffectiveMenuSnapshot(OUTLET_ID, 7L, menu, timestamp, timestamp);
	}

	@Test
	void getSnapshot_whenFound_returnsSnapshot() {
		when(cache.get(OUTLET_ID)).thenReturn(Optional.empty());
		when(repository.findByOutletId(OUTLET_ID)).thenReturn(Optional.of(snapshot));

		assertSame(snapshot, service.getSnapshot(OUTLET_ID));
		verify(repository).findByOutletId(OUTLET_ID);
		verify(cache).put(OUTLET_ID, snapshot);
	}

	@Test
	void getSnapshot_whenRedisIsUnavailable_fallsBackToPostgres() {
		// EffectiveMenuCache converts a Redis connection failure into a cache miss.
		// The service must then read the source-of-truth snapshot from PostgreSQL.
		when(cache.get(OUTLET_ID)).thenReturn(Optional.empty());
		when(repository.findByOutletId(OUTLET_ID)).thenReturn(Optional.of(snapshot));

		EffectiveMenuSnapshot result = service.getSnapshot(OUTLET_ID);

		assertSame(snapshot, result);
		verify(repository).findByOutletId(OUTLET_ID);
		verify(cache).put(OUTLET_ID, snapshot);
	}

	@Test
	void getSnapshot_whenCacheHasSnapshot_doesNotCallRepository() {
		when(cache.get(OUTLET_ID)).thenReturn(Optional.of(snapshot));

		assertSame(snapshot, service.getSnapshot(OUTLET_ID));

		verify(repository, never()).findByOutletId(OUTLET_ID);
	}

	@Test
	void getSnapshot_whenMissing_throwsUnavailableException() {
		when(cache.get(OUTLET_ID)).thenReturn(Optional.empty());
		when(repository.findByOutletId(OUTLET_ID)).thenReturn(Optional.empty());

		var exception = assertThrows(EffectiveMenuSnapshotUnavailableException.class,
				() -> service.getSnapshot(OUTLET_ID));

		assertEquals(OUTLET_ID, exception.getOutletId());
		assertEquals("Effective menu is not available for outlet 501", exception.getMessage());
		verify(repository).findByOutletId(OUTLET_ID);
		verify(cache, never()).put(OUTLET_ID, snapshot);
	}

	@Test
	void invalidOutletIds_areRejectedWithoutRepositoryCall() {
		assertThrows(IllegalArgumentException.class, () -> service.getSnapshot(null));
		assertThrows(IllegalArgumentException.class, () -> service.getSnapshot(0L));
		assertThrows(IllegalArgumentException.class, () -> service.getSnapshot(-1L));

		verifyNoInteractions(repository, cache);
	}

	@Test
	void getCustomerSnapshot_filtersHiddenUnavailableAndArchivedItems() throws Exception {
		var menu = new ObjectMapper().readTree("""
				{"items":[
				  {"id":1,"visibility":true,"availability":true,"status":"ACTIVE"},
				  {"id":2,"visibility":false,"availability":true,"status":"HIDDEN"},
				  {"id":3,"visibility":true,"availability":false,"status":"ACTIVE"},
				  {"id":4,"visibility":true,"availability":true,"status":"ARCHIVED"}
				]}
				""");
		Instant timestamp = Instant.parse("2026-01-01T00:00:00Z");
		EffectiveMenuSnapshot stored = new EffectiveMenuSnapshot(OUTLET_ID, 8L, menu, timestamp, timestamp);
		when(cache.get(OUTLET_ID)).thenReturn(Optional.empty());
		when(repository.findByOutletId(OUTLET_ID)).thenReturn(Optional.of(stored));

		EffectiveMenuSnapshot customerSnapshot = service.getCustomerSnapshot(OUTLET_ID);

		assertEquals(2, customerSnapshot.getEffectiveMenu().get("items").size());
		assertEquals(1L, customerSnapshot.getEffectiveMenu().get("items").get(0).get("id").asLong());
		assertEquals(3L, customerSnapshot.getEffectiveMenu().get("items").get(1).get("id").asLong());
		assertEquals(4, stored.getEffectiveMenu().get("items").size());
	}

	@Test
	void getCustomerSnapshot_whenCacheHasSnapshot_filtersCachedData() throws Exception {
		var menu = new ObjectMapper().readTree("""
				{"items":[
				  {"id":1,"visibility":true,"availability":true,"status":"ACTIVE"},
				  {"id":2,"visibility":false,"availability":true,"status":"HIDDEN"}
				]}
				""");
		Instant timestamp = Instant.parse("2026-01-01T00:00:00Z");
		EffectiveMenuSnapshot cached = new EffectiveMenuSnapshot(OUTLET_ID, 9L, menu, timestamp, timestamp);
		when(cache.get(OUTLET_ID)).thenReturn(Optional.of(cached));

		EffectiveMenuSnapshot customerSnapshot = service.getCustomerSnapshot(OUTLET_ID);

		assertEquals(1, customerSnapshot.getEffectiveMenu().get("items").size());
		assertEquals(1L, customerSnapshot.getEffectiveMenu().get("items").get(0).get("id").asLong());
		verify(repository, never()).findByOutletId(OUTLET_ID);
	}

	@Test
	void getCustomerSnapshot_recalculatesScheduleAtReadTimeEvenFromCache() throws Exception {
		service = new EffectiveMenuSnapshotService(repository, cache, false, CACHE_LOCK_TTL, Duration.ZERO,
				Duration.ZERO, new com.vishesh.effectivemenu.snapshot.schedule.WeeklyScheduleEvaluator(),
				Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC));
		var menu = new ObjectMapper().readTree("""
				{"items":[{
				  "id":1,"visibility":true,"availability":true,"status":"ACTIVE",
				  "_schedule":{"timezone":"UTC","catalogAvailability":true,"windows":{
				    "MONDAY":[{"startTime":"09:00","endTime":"11:00"}]
				  }}
				}]}""");
		EffectiveMenuSnapshot cached = new EffectiveMenuSnapshot(OUTLET_ID, 9L, menu,
				Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
		when(cache.get(OUTLET_ID)).thenReturn(Optional.of(cached));

		EffectiveMenuSnapshot customerSnapshot = service.getCustomerSnapshot(OUTLET_ID);

		JsonNode item = customerSnapshot.getEffectiveMenu().get("items").get(0);
		assertFalse(item.get("availability").asBoolean());
		assertNull(item.get("_schedule"));
		verify(repository, never()).findByOutletId(OUTLET_ID);
	}

	@Test
	void getCustomerSnapshot_recalculatesSeasonalAvailabilityAtReadTimeEvenFromCache() throws Exception {
		service = new EffectiveMenuSnapshotService(repository, cache, false, CACHE_LOCK_TTL, Duration.ZERO,
				Duration.ZERO, new com.vishesh.effectivemenu.snapshot.schedule.WeeklyScheduleEvaluator(),
				Clock.fixed(Instant.parse("2026-11-05T00:00:00Z"), ZoneOffset.UTC));
		var menu = new ObjectMapper().readTree("""
				{"items":[{
				  "id":1,"visibility":true,"availability":true,"status":"ACTIVE",
				  "_seasonalAvailability":{"timezone":"UTC","startDate":"2026-10-15","endDate":"2026-11-05"}
				}]}""");
		EffectiveMenuSnapshot cached = new EffectiveMenuSnapshot(OUTLET_ID, 10L, menu,
				Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
		when(cache.get(OUTLET_ID)).thenReturn(Optional.of(cached));

		EffectiveMenuSnapshot customerSnapshot = service.getCustomerSnapshot(OUTLET_ID);

		JsonNode item = customerSnapshot.getEffectiveMenu().get("items").get(0);
		assertFalse(item.get("availability").asBoolean());
		assertNull(item.get("_seasonalAvailability"));
	}

	@Test
	void getCustomerSnapshot_keepsBundleVisibleButUnavailableWhenARequiredChildIsSoldOut() throws Exception {
		var menu = new ObjectMapper().readTree("""
				{"items":[{
				  "id":10,"name":"Burger Meal","visibility":true,"availability":true,"status":"ACTIVE",
				  "_catalogVersion":7,"_bundleOwnVisibility":true,"_bundleOwnAvailability":true,
				  "bundleChildren":[{
				    "id":2,"name":"Fries","quantity":1,
				    "_bundleEligibility":{"status":"ACTIVE","visibility":true,"availability":false}
				  }]
				}]}""");
		EffectiveMenuSnapshot cached = new EffectiveMenuSnapshot(OUTLET_ID, 11L, menu,
				Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
		when(cache.get(OUTLET_ID)).thenReturn(Optional.of(cached));

		EffectiveMenuSnapshot customerSnapshot = service.getCustomerSnapshot(OUTLET_ID);

		JsonNode bundle = customerSnapshot.getEffectiveMenu().get("items").get(0);
		assertFalse(bundle.get("availability").asBoolean());
		assertTrue(bundle.get("visibility").asBoolean());
		assertEquals("Fries", bundle.get("bundleChildren").get(0).get("name").asText());
		assertNull(bundle.get("bundleChildren").get(0).get("_bundleEligibility"));
		assertNull(bundle.get("_bundleOwnAvailability"));
		assertNull(bundle.get("_catalogVersion"));
	}

	@Test
	void getCustomerSnapshot_removesBundleWhenARequiredChildIsHidden() throws Exception {
		var menu = new ObjectMapper().readTree("""
				{"items":[{
				  "id":10,"name":"Burger Meal","visibility":true,"availability":true,"status":"ACTIVE",
				  "bundleChildren":[{
				    "id":2,"name":"Fries","quantity":1,
				    "_bundleEligibility":{"status":"HIDDEN","visibility":false,"availability":true}
				  }]
				}]}""");
		EffectiveMenuSnapshot cached = new EffectiveMenuSnapshot(OUTLET_ID, 12L, menu,
				Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
		when(cache.get(OUTLET_ID)).thenReturn(Optional.of(cached));

		EffectiveMenuSnapshot customerSnapshot = service.getCustomerSnapshot(OUTLET_ID);

		assertEquals(0, customerSnapshot.getEffectiveMenu().get("items").size());
	}

	@Test
	void getCustomerSnapshot_usesAChildsCurrentScheduleWhenCalculatingBundleAvailability() throws Exception {
		service = new EffectiveMenuSnapshotService(repository, cache, false, CACHE_LOCK_TTL, Duration.ZERO,
				Duration.ZERO, new com.vishesh.effectivemenu.snapshot.schedule.WeeklyScheduleEvaluator(),
				Clock.fixed(Instant.parse("2026-01-05T12:00:00Z"), ZoneOffset.UTC));
		var menu = new ObjectMapper().readTree("""
				{"items":[
				  {"id":10,"name":"Burger Meal","visibility":true,"availability":true,"status":"ACTIVE",
				   "bundleChildren":[{"id":2,"name":"Fries","quantity":1,
				     "_bundleEligibility":{"status":"ACTIVE","visibility":true,"availability":true}}]},
				  {"id":2,"name":"Fries","visibility":true,"availability":true,"status":"ACTIVE",
				   "_schedule":{"timezone":"UTC","catalogAvailability":true,"windows":{
				     "MONDAY":[{"startTime":"09:00","endTime":"11:00"}]}}}
				]}""");
		EffectiveMenuSnapshot cached = new EffectiveMenuSnapshot(OUTLET_ID, 13L, menu,
				Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:00Z"));
		when(cache.get(OUTLET_ID)).thenReturn(Optional.of(cached));

		EffectiveMenuSnapshot customerSnapshot = service.getCustomerSnapshot(OUTLET_ID);

		assertFalse(customerSnapshot.getEffectiveMenu().get("items").get(0).get("availability").asBoolean());
	}

	@Test
	void getSnapshot_whenLockIsAcquired_rechecksCacheAndReleasesLock() {
		service = new EffectiveMenuSnapshotService(repository, cache, true, CACHE_LOCK_TTL, Duration.ZERO,
				Duration.ZERO);
		when(cache.get(OUTLET_ID)).thenReturn(Optional.empty(), Optional.of(snapshot));
		when(cache.tryAcquireLock(eq(OUTLET_ID), anyString(), eq(CACHE_LOCK_TTL))).thenReturn(true);

		assertSame(snapshot, service.getSnapshot(OUTLET_ID));

		verify(repository, never()).findByOutletId(OUTLET_ID);
		verify(cache).releaseLock(eq(OUTLET_ID), anyString());
	}

	@Test
	void getSnapshot_whenLockIsUnavailableAndCacheAppears_returnsCachedSnapshot() {
		service = new EffectiveMenuSnapshotService(repository, cache, true, CACHE_LOCK_TTL, Duration.ZERO,
				Duration.ZERO);
		when(cache.get(OUTLET_ID)).thenReturn(Optional.empty(), Optional.of(snapshot));
		when(cache.tryAcquireLock(eq(OUTLET_ID), anyString(), eq(CACHE_LOCK_TTL))).thenReturn(false);

		assertSame(snapshot, service.getSnapshot(OUTLET_ID));

		verify(repository, never()).findByOutletId(OUTLET_ID);
		verify(cache, never()).releaseLock(anyLong(), anyString());
	}

	@Test
	void concurrentCacheMisses_onlyLockOwnerReadsRepository() throws Exception {
		service = new EffectiveMenuSnapshotService(repository, cache, true, CACHE_LOCK_TTL, Duration.ofSeconds(2),
				Duration.ofMillis(10));

		AtomicBoolean cached = new AtomicBoolean(false);
		CountDownLatch repositoryStarted = new CountDownLatch(1);
		CountDownLatch allowRepository = new CountDownLatch(1);

		// Both requests initially miss Redis. Once the lock owner writes the
		// snapshot, the waiting request reuses it instead of querying Postgres.
		when(cache.get(OUTLET_ID)).thenAnswer(invocation -> cached.get() ? Optional.of(snapshot) : Optional.empty());
		when(cache.tryAcquireLock(eq(OUTLET_ID), anyString(), eq(CACHE_LOCK_TTL))).thenReturn(true, false);
		when(repository.findByOutletId(OUTLET_ID)).thenAnswer(invocation -> {
			repositoryStarted.countDown();
			assertTrue(allowRepository.await(2, TimeUnit.SECONDS));
			return Optional.of(snapshot);
		});
		doAnswer(invocation -> {
			cached.set(true);
			return null;
		}).when(cache).put(eq(OUTLET_ID), same(snapshot));

		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<EffectiveMenuSnapshot> owner = executor.submit(() -> service.getSnapshot(OUTLET_ID));
			assertTrue(repositoryStarted.await(1, TimeUnit.SECONDS));

			Future<EffectiveMenuSnapshot> waiter = executor.submit(() -> service.getSnapshot(OUTLET_ID));
			allowRepository.countDown();

			assertSame(snapshot, owner.get(2, TimeUnit.SECONDS));
			assertSame(snapshot, waiter.get(2, TimeUnit.SECONDS));
			verify(repository).findByOutletId(OUTLET_ID);
			verify(cache).put(OUTLET_ID, snapshot);
		} finally {
			executor.shutdownNow();
		}
	}
}
