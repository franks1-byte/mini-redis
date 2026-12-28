package miniredis;

import java.util.LinkedHashSet;

/** A Redis set. Its own class so that type checks can tell it from the other collections. */
public final class SetValue extends LinkedHashSet<Bytes> {
}
