package com.lilinnan.shortcutx.frida;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.*;

public class FridaConcurrencyAndEventBrokerTest {

    @Test
    public void eventBroker_isolatesUsersProcessesAndExclusiveMode() {
        String runToken = "test_run_" + System.nanoTime();
        String subUser999 = FridaEventBroker.createSubscription(
                runToken, "ownerA", "com.demo.app@999", "ping", true);
        String subAnyUser = FridaEventBroker.createSubscription(
                runToken, "ownerA", "com.demo.app", "ping", false);
        assertNotNull(subUser999);
        assertNotNull(subAnyUser);
        try {
            // Event from user 0 should only hit subAnyUser (not exclusive subUser999)
            int m0 = FridaEventBroker.deliverWithMode(
                    "ownerA", "com.demo.app", "com.demo.app", 0, "ping", "[\"from0\"]");
            assertEquals(FridaEventBroker.DELIVERY_CONSUMED, m0);

            // Event from user 999 should hit both and report DELIVERY_EXCLUSIVE
            int m999 = FridaEventBroker.deliverWithMode(
                    "ownerA", "com.demo.app", "com.demo.app", 999, "ping", "[\"from999\"]");
            assertEquals(FridaEventBroker.DELIVERY_CONSUMED | FridaEventBroker.DELIVERY_EXCLUSIVE, m999);

            JSONObject e999 = FridaEventBroker.waitForSubscription(subUser999, 200);
            assertNotNull(e999);
            assertEquals(999, e999.optInt("userId"));
            assertEquals("from999", e999.optString("data"));

            JSONObject eAny1 = FridaEventBroker.waitForSubscription(subAnyUser, 200);
            JSONObject eAny2 = FridaEventBroker.waitForSubscription(subAnyUser, 200);
            assertNotNull(eAny1);
            assertNotNull(eAny2);
            assertEquals(0, eAny1.optInt("userId"));
            assertEquals(999, eAny2.optInt("userId"));
        } finally {
            FridaEventBroker.closeByRunToken(runToken);
        }
    }

    @Test
    public void syncDeadlines_isolatesUsersAndHandlesConcurrentChurn() throws Exception {
        String key0 = FridaProtocol.endpointKey("com.demo.sync", "com.demo.sync", 0);
        String key999 = FridaProtocol.endpointKey("com.demo.sync", "com.demo.sync", 999);
        long future = System.currentTimeMillis() + 60_000L;

        FridaCallbackDispatcher.registerSyncDeadline(key999, future);
        try {
            assertTrue(FridaCallbackDispatcher.isEndpointBlockedInSyncCallback("com.demo.sync", "com.demo.sync", 999));
            assertFalse(FridaCallbackDispatcher.isEndpointBlockedInSyncCallback("com.demo.sync", "com.demo.sync", 0));
            assertTrue(FridaCallbackDispatcher.isEndpointBlockedInSyncCallback("com.demo.sync", "com.demo.sync", -1));
        } finally {
            FridaCallbackDispatcher.unregisterSyncDeadline(key999, future);
        }
        assertFalse(FridaCallbackDispatcher.isEndpointBlockedInSyncCallback("com.demo.sync", "com.demo.sync", 999));

        // Stress concurrent add/remove on the same key to verify no detached-list race (R3-11).
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final long d = System.currentTimeMillis() + 30_000L + t;
                futures.add(pool.submit(() -> {
                    for (int i = 0; i < 500; i++) {
                        FridaCallbackDispatcher.registerSyncDeadline(key0, d + i);
                        FridaCallbackDispatcher.isEndpointBlockedInSyncCallback("com.demo.sync", "com.demo.sync", 0);
                        FridaCallbackDispatcher.unregisterSyncDeadline(key0, d + i);
                    }
                }));
            }
            for (Future<?> f : futures) f.get();
            assertFalse(FridaCallbackDispatcher.isEndpointBlockedInSyncCallback("com.demo.sync", "com.demo.sync", 0));
        } finally {
            pool.shutdownNow();
        }
    }
}
