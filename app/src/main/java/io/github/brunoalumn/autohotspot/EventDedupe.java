// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Runs each event once, however many times and over however many links it arrives. A repeat gets
 * the first answer, waiting for it if needed: when a reply is lost and the sender tries again over
 * Wi-Fi, a text is still sent once and the sender still learns how that went.
 */
final class EventDedupe {
    static final long KEEP_MS = 10 * 60_000L;
    static final long WAIT_TIMEOUT_MS = 20_000L;
    private static final int MAX_EVENTS = 512;

    private final long waitTimeoutMs;

    EventDedupe() {
        this(WAIT_TIMEOUT_MS);
    }

    EventDedupe(long waitTimeoutMs) {
        this.waitTimeoutMs = Math.max(1L, waitTimeoutMs);
    }

    private static final class Entry {
        final FutureTask<String> task;
        final long atMs;

        Entry(FutureTask<String> task, long atMs) {
            this.task = task;
            this.atMs = atMs;
        }
    }

    private final LinkedHashMap<String, Entry> events = new LinkedHashMap<>();

    String run(String key, long nowMs, Supplier<String> work) {
        FutureTask<String> mine = new FutureTask<>(work::get);
        Entry entry;
        synchronized (events) {
            events.values().removeIf(e -> Math.abs(nowMs - e.atMs) > KEEP_MS);
            entry = events.get(key);
            if (entry == null) {
                if (events.size() >= MAX_EVENTS) {
                    Iterator<Map.Entry<String, Entry>> oldest = events.entrySet().iterator();
                    oldest.next();
                    oldest.remove();
                }
                entry = new Entry(mine, nowMs);
                events.put(key, entry);
            }
        }
        if (entry.task == mine) mine.run();
        try {
            return entry.task.get(waitTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignored) {
            // Evict failed or timed-out entries so a retry is not stuck on a stale failure.
            synchronized (events) {
                if (events.get(key) == entry) events.remove(key);
            }
        }
        return HotspotProtocol.RESP_ERR_PREFIX + "FAILED";
    }
}
