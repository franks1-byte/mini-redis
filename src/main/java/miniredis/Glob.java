package miniredis;

/** Redis style patterns: * ? [abc] [^a-z] and \ to escape. */
final class Glob {
    private Glob() {
    }

    static boolean matches(byte[] pattern, byte[] text) {
        int p = 0;
        int t = 0;
        int starAt = -1;
        int resume = 0;
        while (t < text.length) {
            int after = p < pattern.length && pattern[p] != '*' ? one(pattern, p, text[t] & 0xFF) : -1;
            if (p < pattern.length && pattern[p] == '*') {
                starAt = p++;
                resume = t;
            } else if (after > 0) {
                p = after;
                t++;
            } else if (starAt >= 0) {
                // Let the last star swallow one more byte. Older stars never need revisiting.
                p = starAt + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (p < pattern.length && pattern[p] == '*') {
            p++;
        }
        return p == pattern.length;
    }

    /** Matches one pattern item against one byte. Returns the next pattern position or -1. */
    private static int one(byte[] pattern, int p, int c) {
        if (pattern[p] == '?') {
            return p + 1;
        }
        if (pattern[p] == '\\' && p + 1 < pattern.length) {
            return (pattern[p + 1] & 0xFF) == c ? p + 2 : -1;
        }
        if (pattern[p] != '[') {
            return (pattern[p] & 0xFF) == c ? p + 1 : -1;
        }
        p++;
        boolean negate = p < pattern.length && pattern[p] == '^';
        if (negate) {
            p++;
        }
        boolean hit = false;
        while (p < pattern.length && pattern[p] != ']') {
            if (pattern[p] == '\\' && p + 1 < pattern.length) {
                p++;
                hit |= (pattern[p] & 0xFF) == c;
            } else if (p + 2 < pattern.length && pattern[p + 1] == '-') {
                int low = Math.min(pattern[p] & 0xFF, pattern[p + 2] & 0xFF);
                int high = Math.max(pattern[p] & 0xFF, pattern[p + 2] & 0xFF);
                hit |= c >= low && c <= high;
                p += 2;
            } else {
                hit |= (pattern[p] & 0xFF) == c;
            }
            p++;
        }
        return hit != negate ? Math.min(p + 1, pattern.length) : -1;
    }
}
