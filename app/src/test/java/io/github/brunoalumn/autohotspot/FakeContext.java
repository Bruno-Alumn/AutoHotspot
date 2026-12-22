// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** A context whose preferences live in memory. */
final class FakeContext extends ContextWrapper {
    private final Map<String, FakePrefs> files = new HashMap<>();

    FakeContext() {
        super(null);
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    /** No permission is ever granted, so code that asks first stops there as it would. */
    @Override
    public int checkSelfPermission(String permission) {
        return PackageManager.PERMISSION_DENIED;
    }

    @Override
    public synchronized SharedPreferences getSharedPreferences(String name, int mode) {
        return files.computeIfAbsent(name, n -> new FakePrefs());
    }

    private static final class FakePrefs implements SharedPreferences, SharedPreferences.Editor {
        private final Map<String, Object> values = new HashMap<>();

        @SuppressWarnings("unchecked")
        private <T> T get(String key, T fallback) {
            return values.containsKey(key) ? (T) values.get(key) : fallback;
        }

        private Editor put(String key, Object value) {
            values.put(key, value);
            return this;
        }

        @Override public Map<String, ?> getAll() { return values; }
        @Override public String getString(String k, String d) { return get(k, d); }
        @Override public Set<String> getStringSet(String k, Set<String> d) { return get(k, d); }
        @Override public int getInt(String k, int d) { return get(k, d); }
        @Override public long getLong(String k, long d) { return get(k, d); }
        @Override public float getFloat(String k, float d) { return get(k, d); }
        @Override public boolean getBoolean(String k, boolean d) { return get(k, d); }
        @Override public boolean contains(String k) { return values.containsKey(k); }
        @Override public Editor edit() { return this; }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {}
        @Override public Editor putString(String k, String v) { return put(k, v); }
        @Override public Editor putStringSet(String k, Set<String> v) { return put(k, v); }
        @Override public Editor putInt(String k, int v) { return put(k, v); }
        @Override public Editor putLong(String k, long v) { return put(k, v); }
        @Override public Editor putFloat(String k, float v) { return put(k, v); }
        @Override public Editor putBoolean(String k, boolean v) { return put(k, v); }
        @Override public Editor remove(String k) { values.remove(k); return this; }
        @Override public Editor clear() { values.clear(); return this; }
        @Override public boolean commit() { return true; }
        @Override public void apply() {}
    }
}
