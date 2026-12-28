package miniredis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One keyspace. Values are Bytes, ListValue, SetValue, HashValue or SortedSet. Only the server
 * thread touches it, so there are no locks.
 */
public final class Database {
    private final Map<Bytes, Object> values = new HashMap<>();
    private final Map<Bytes, Long> expiries = new HashMap<>();
    private final Map<Bytes, Set<Session>> watchers = new HashMap<>();

    /** Expired keys are removed when something looks at them. */
    private boolean dropIfExpired(Bytes key) {
        Long at = expiries.get(key);
        if (at == null || at > System.currentTimeMillis()) {
            return false;
        }
        delete(key);
        return true;
    }

    public Object get(Bytes key) {
        return dropIfExpired(key) ? null : values.get(key);
    }

    /** Reads a value of a known type, or null when the key is missing. */
    public <T> T get(Bytes key, Class<T> type) {
        Object value = get(key);
        if (value != null && !type.isInstance(value)) {
            throw CommandException.wrongType();
        }
        return type.cast(value);
    }

    public void put(Bytes key, Object value) {
        values.put(key, value);
        changed(key);
    }

    public boolean delete(Bytes key) {
        expiries.remove(key);
        if (values.remove(key) == null) {
            return false;
        }
        changed(key);
        return true;
    }

    public void clear() {
        List.copyOf(watchers.keySet()).stream().filter(values::containsKey).forEach(this::changed);
        values.clear();
        expiries.clear();
    }

    /** -1 when the key has no expiry. */
    public long expiry(Bytes key) {
        return expiries.getOrDefault(key, -1L);
    }

    public void expireAt(Bytes key, long when) {
        expiries.put(key, when);
        changed(key);
    }

    public boolean persist(Bytes key) {
        return expiries.remove(key) != null;
    }

    public int size() {
        return values.size();
    }

    public int expiring() {
        return expiries.size();
    }

    public List<Bytes> keys() {
        List<Bytes> live = new ArrayList<>(values.size());
        long now = System.currentTimeMillis();
        for (Bytes key : values.keySet()) {
            if (expiries.getOrDefault(key, Long.MAX_VALUE) > now) {
                live.add(key);
            }
        }
        return live;
    }

    /** Clears expired keys that nobody reads. The server calls this once a second. */
    void sweep() {
        long now = System.currentTimeMillis();
        List<Bytes> dead = new ArrayList<>();
        expiries.forEach((key, at) -> {
            if (at <= now) {
                dead.add(key);
            }
        });
        dead.forEach(this::delete);
    }

    // WATCH: remember who is watching a key, and spoil their transaction when it changes.

    void watch(Bytes key, Session session) {
        watchers.computeIfAbsent(key, k -> new HashSet<>()).add(session);
    }

    void unwatch(Bytes key, Session session) {
        watchers.computeIfPresent(key, (k, set) -> set.remove(session) && set.isEmpty() ? null : set);
    }

    public void changed(Bytes key) {
        Set<Session> watching = watchers.get(key);
        if (watching != null) {
            watching.forEach(Session::spoil);
        }
    }
}
