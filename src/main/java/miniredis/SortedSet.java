package miniredis;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A hash map for score lookups plus a skip list for order, the same pair Redis uses. Each forward link
 * also stores its span (how many nodes it jumps over), which is what makes ZRANK O(log n).
 */
public final class SortedSet {
    private static final int MAX_LEVEL = 32;

    public static final class Node {
        public final Bytes member;
        public final double score;
        private final Node[] next;
        private final int[] span;
        private Node previous;

        private Node(Bytes member, double score, int level) {
            this.member = member;
            this.score = score;
            this.next = new Node[level];
            this.span = new int[level];
        }

        public Node next() {
            return next[0];
        }

        public Node previous() {
            return previous;
        }
    }

    private final Map<Bytes, Double> scores = new HashMap<>();
    private final Node header = new Node(null, 0, MAX_LEVEL);
    private Node tail;
    private int level = 1;

    public int size() {
        return scores.size();
    }

    public Double score(Bytes member) {
        return scores.get(member);
    }

    public Node first() {
        return header.next[0];
    }

    public Node last() {
        return tail;
    }

    private static boolean before(Node node, double score, Bytes member) {
        int order = Double.compare(node.score, score);
        return order < 0 || (order == 0 && node.member.compareTo(member) < 0);
    }

    /** Adds a member or moves it to a new score. Returns true when it was not there before. */
    public boolean put(Bytes member, double score) {
        score += 0.0; // turns -0.0 into 0.0, which would otherwise sort apart
        Double old = scores.put(member, score);
        if (old != null) {
            if (old == score) {
                return false;
            }
            unlink(member, old);
        }
        link(member, score);
        return old == null;
    }

    public boolean remove(Bytes member) {
        Double old = scores.remove(member);
        if (old == null) {
            return false;
        }
        unlink(member, old);
        return true;
    }

    private void link(Bytes member, double score) {
        Node[] update = new Node[MAX_LEVEL];
        int[] rank = new int[MAX_LEVEL];
        int oldSize = scores.size() - 1;
        Node node = header;
        for (int i = level - 1; i >= 0; i--) {
            rank[i] = i == level - 1 ? 0 : rank[i + 1];
            while (node.next[i] != null && before(node.next[i], score, member)) {
                rank[i] += node.span[i];
                node = node.next[i];
            }
            update[i] = node;
        }
        int height = 1;
        while (height < MAX_LEVEL && ThreadLocalRandom.current().nextInt(4) == 0) {
            height++;
        }
        for (int i = level; i < height; i++) {
            update[i] = header;
            header.span[i] = oldSize;
        }
        level = Math.max(level, height);

        Node fresh = new Node(member, score, height);
        for (int i = 0; i < height; i++) {
            fresh.next[i] = update[i].next[i];
            update[i].next[i] = fresh;
            fresh.span[i] = update[i].span[i] - (rank[0] - rank[i]);
            update[i].span[i] = rank[0] - rank[i] + 1;
        }
        for (int i = height; i < level; i++) {
            update[i].span[i]++;
        }
        fresh.previous = update[0] == header ? null : update[0];
        if (fresh.next[0] == null) {
            tail = fresh;
        } else {
            fresh.next[0].previous = fresh;
        }
    }

    private void unlink(Bytes member, double score) {
        Node[] update = new Node[MAX_LEVEL];
        Node node = header;
        for (int i = level - 1; i >= 0; i--) {
            while (node.next[i] != null && before(node.next[i], score, member)) {
                node = node.next[i];
            }
            update[i] = node;
        }
        Node target = node.next[0];
        for (int i = 0; i < level; i++) {
            if (update[i].next[i] == target) {
                update[i].span[i] += target.span[i] - 1;
                update[i].next[i] = target.next[i];
            } else {
                update[i].span[i]--;
            }
        }
        if (target.next[0] == null) {
            tail = target.previous;
        } else {
            target.next[0].previous = target.previous;
        }
        while (level > 1 && header.next[level - 1] == null) {
            level--;
        }
    }

    /** Position of a member counting from the lowest score, or -1. */
    public int rank(Bytes member) {
        Double score = scores.get(member);
        if (score == null) {
            return -1;
        }
        int rank = 0;
        Node node = header;
        for (int i = level - 1; i >= 0; i--) {
            while (node.next[i] != null && before(node.next[i], score, member)) {
                rank += node.span[i];
                node = node.next[i];
            }
        }
        return rank;
    }

    /** The node at a position, found by adding up spans. */
    public Node at(int index) {
        int left = index + 1;
        Node node = header;
        for (int i = level - 1; i >= 0; i--) {
            while (node.next[i] != null && node.span[i] <= left) {
                left -= node.span[i];
                node = node.next[i];
            }
            if (left == 0) {
                return node;
            }
        }
        return null;
    }

    /** The first node with a score of at least min (or above it, when exclusive). */
    public Node firstFrom(double min, boolean exclusive) {
        Node node = header;
        for (int i = level - 1; i >= 0; i--) {
            while (node.next[i] != null
                    && (node.next[i].score < min || (exclusive && node.next[i].score == min))) {
                node = node.next[i];
            }
        }
        return node.next[0];
    }

    /** The last node with a score of at most max (or below it, when exclusive). */
    public Node lastUpTo(double max, boolean exclusive) {
        Node node = header;
        for (int i = level - 1; i >= 0; i--) {
            while (node.next[i] != null
                    && (node.next[i].score < max || (!exclusive && node.next[i].score == max))) {
                node = node.next[i];
            }
        }
        return node == header ? null : node;
    }
}
