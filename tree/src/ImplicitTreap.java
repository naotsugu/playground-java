import java.util.SplittableRandom;

public class ImplicitTreap {

    private static final SplittableRandom rand = new SplittableRandom();

    private static class Node {
        long val;       // Node's own value
        long sum;       // Sum of the subtree
        long min;       // Minimum value of the subtree
        long lazyAdd;   // Addition value for lazy propagation
        boolean rev;    // Reversal flag for lazy propagation
        int priority;   // Random priority for the heap property
        int size;       // Size of the subtree (number of elements)
        Node left, right;

        Node(long val) {
            this.val = val;
            this.sum = val;
            this.min = val;
            this.priority = rand.nextInt();
            this.size = 1;
        }
    }

    private Node root;

    /// Get the size of a subtree (null-safe)
    private int size(Node t) {
        return t == null ? 0 : t.size;
    }

    /// Propagate lazy tags to child nodes
    private void push(Node t) {
        if (t == null) return;

        // Propagate reversal
        if (t.rev) {
            Node tmp = t.left;
            t.left = t.right;
            t.right = tmp;

            if (t.left != null) t.left.rev ^= true;
            if (t.right != null) t.right.rev ^= true;
            t.rev = false;
        }

        // Propagate range addition
        if (t.lazyAdd != 0) {
            if (t.left != null) {
                t.left.val += t.lazyAdd;
                t.left.sum += t.lazyAdd * t.left.size;
                t.left.min += t.lazyAdd;
                t.left.lazyAdd += t.lazyAdd;
            }
            if (t.right != null) {
                t.right.val += t.lazyAdd;
                t.right.sum += t.lazyAdd * t.right.size;
                t.right.min += t.lazyAdd;
                t.right.lazyAdd += t.lazyAdd;
            }
            t.lazyAdd = 0;
        }
    }

    /// Recalculate own size and aggregate values (sum, min) from children's information
    private void update(Node t) {
        if (t == null) return;
        t.size = 1 + size(t.left) + size(t.right);
        t.sum = t.val + (t.left != null ? t.left.sum : 0) + (t.right != null ? t.right.sum : 0);
        t.min = t.val;
        if (t.left != null) t.min = Math.min(t.min, t.left.min);
        if (t.right != null) t.min = Math.min(t.min, t.right.min);
    }

    /// Split tree t into the first k elements (L) and the rest (R)
    private Node[] split(Node t, int k) {
        if (t == null) return new Node[]{null, null};
        push(t);

        int leftSize = size(t.left);
        if (k <= leftSize) {
            Node[] res = split(t.left, k);
            t.left = res[1];
            update(t);
            return new Node[]{res[0], t};
        } else {
            Node[] res = split(t.right, k - leftSize - 1);
            t.right = res[0];
            update(t);
            return new Node[]{t, res[1]};
        }
    }

    /// Merge two trees l and r
    private Node merge(Node l, Node r) {
        push(l);
        push(r);
        if (l == null) return r;
        if (r == null) return l;

        if (l.priority > r.priority) {
            l.right = merge(l.right, r);
            update(l);
            return l;
        } else {
            r.left = merge(l, r.left);
            update(r);
            return r;
        }
    }

    // --- Public API (all 0-indexed) ---

    public int size() {
        return size(root);
    }

    /// Insert value val at index pos
    public void insert(int pos, long val) {
        Node[] p = split(root, pos);
        root = merge(merge(p[0], new Node(val)), p[1]);
    }

    /// Delete the element at index pos
    public void erase(int pos) {
        Node[] p1 = split(root, pos);
        Node[] p2 = split(p1[1], 1);
        root = merge(p1[0], p2[1]);
    }

    /// Get the value of the element at index pos
    public long get(int pos) {
        Node[] p1 = split(root, pos);
        Node[] p2 = split(p1[1], 1);
        long res = p2[0].val;
        root = merge(merge(p1[0], p2[0]), p2[1]);
        return res;
    }

    /// Add x to the half-open interval [l, r)
    public void rangeAdd(int l, int r, long x) {
        Node[] p1 = split(root, l);
        Node[] p2 = split(p1[1], r - l);
        if (p2[0] != null) {
            p2[0].val += x;
            p2[0].sum += x * p2[0].size;
            p2[0].min += x;
            p2[0].lazyAdd += x;
        }
        root = merge(merge(p1[0], p2[0]), p2[1]);
    }

    /// Reverse the half-open interval [l, r)
    public void reverse(int l, int r) {
        Node[] p1 = split(root, l);
        Node[] p2 = split(p1[1], r - l);
        if (p2[0] != null) {
            p2[0].rev ^= true;
        }
        root = merge(merge(p1[0], p2[0]), p2[1]);
    }

    /// Get the sum of the half-open interval [l, r)
    public long querySum(int l, int r) {
        Node[] p1 = split(root, l);
        Node[] p2 = split(p1[1], r - l);
        long res = (p2[0] != null) ? p2[0].sum : 0;
        root = merge(merge(p1[0], p2[0]), p2[1]);
        return res;
    }

    /// Get the minimum value of the half-open interval [l, r)
    public long queryMin(int l, int r) {
        Node[] p1 = split(root, l);
        Node[] p2 = split(p1[1], r - l);
        long res = (p2[0] != null) ? p2[0].min : Long.MAX_VALUE;
        root = merge(merge(p1[0], p2[0]), p2[1]);
        return res;
    }

    static void main(String[] args) {
        ImplicitTreap treap = new ImplicitTreap();

        // Insert 10, 20, 30, 40, 50 at the end -> [10, 20, 30, 40, 50]
        long[] init = {10, 20, 30, 40, 50};
        for (int i = 0; i < init.length; i++) {
            treap.insert(i, init[i]);
        }

        // Insert 99 at index 2 -> [10, 20, 99, 30, 40, 50]
        treap.insert(2, 99);

        // Reverse interval [1, 4) (20, 99, 30 -> 30, 99, 20) -> [10, 30, 99, 20, 40, 50]
        treap.reverse(1, 4);

        // Add +5 to interval [0, 3) -> [15, 35, 104, 20, 40, 50]
        treap.rangeAdd(0, 3, 5);

        IO.println("Total sum: " + treap.querySum(0, treap.size()));     // 264
        IO.println("Min value in [1, 5): " + treap.queryMin(1, 5));      // 20
        IO.println("Value at index 2: " + treap.get(2));                 // 104
    }
}
