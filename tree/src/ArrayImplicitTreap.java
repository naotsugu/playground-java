import java.util.SplittableRandom;

public class ArrayImplicitTreap {

    private static final SplittableRandom rand = new SplittableRandom();

    // Manage each node's information using primitive arrays (index 0 is treated as null)
    private final int[] left;
    private final int[] right;
    private final int[] priority;
    private final int[] size;
    private final long[] val;
    private final long[] sum;
    private final long[] min;
    private final long[] lazyAdd;
    private final boolean[] rev;

    private int nodeCount = 0; // Number of allocated nodes
    private int root = 0;      // Current root node ID (0 means empty)

    // Reusable fields to store the results of split (to avoid new int[2])
    private int splitL, splitR;

    /// @param maxNodes Maximum number of nodes (initial element count + number of insert calls)
    public ArrayImplicitTreap(int maxNodes) {
        int cap = maxNodes + 1; // +1 to use index 0 as a dummy (null)
        left = new int[cap];
        right = new int[cap];
        priority = new int[cap];
        size = new int[cap];
        val = new long[cap];
        sum = new long[cap];
        min = new long[cap];
        lazyAdd = new long[cap];
        rev = new boolean[cap];

        // Initialize index 0 (equivalent to null)
        min[0] = Long.MAX_VALUE;
    }

    /// Allocate a new node from the arrays and return its ID
    private int newNode(long v) {
        int id = ++nodeCount;
        val[id] = v;
        sum[id] = v;
        min[id] = v;
        priority[id] = rand.nextInt();
        size[id] = 1;
        return id;
    }

    /// Propagate lazy tags to child nodes
    private void push(int t) {
        if (t == 0) return;

        int l = left[t];
        int r = right[t];

        // Propagate reversal
        if (rev[t]) {
            left[t] = r;
            right[t] = l;
            // Get the new left and right children after swapping
            l = left[t];
            r = right[t];
            if (l != 0) rev[l] ^= true;
            if (r != 0) rev[r] ^= true;
            rev[t] = false;
        }

        // Propagate range addition
        long add = lazyAdd[t];
        if (add != 0) {
            if (l != 0) {
                val[l] += add;
                sum[l] += add * size[l];
                min[l] += add;
                lazyAdd[l] += add;
            }
            if (r != 0) {
                val[r] += add;
                sum[r] += add * size[r];
                min[r] += add;
                lazyAdd[r] += add;
            }
            lazyAdd[t] = 0;
        }
    }

    /// Recalculate own size and aggregate values from children's information
    private void update(int t) {
        if (t == 0) return;
        int l = left[t];
        int r = right[t];
        size[t] = 1 + size[l] + size[r];
        sum[t] = val[t] + sum[l] + sum[r]; // No branching needed since sum[0] == 0
        min[t] = Math.min(val[t], Math.min(min[l], min[r])); // No branching needed since min[0] == MAX_VALUE
    }

    /// Split tree t into the first k elements and the rest, setting the results in fields (splitL, splitR)
    private void split(int t, int k) {
        if (t == 0) {
            splitL = 0;
            splitR = 0;
            return;
        }
        push(t);

        int leftSize = size[left[t]];
        if (k <= leftSize) {
            split(left[t], k);
            left[t] = splitR;
            update(t);
            splitR = t;
        } else {
            split(right[t], k - leftSize - 1);
            right[t] = splitL;
            update(t);
            splitL = t;
        }
    }

    /// Merge two trees l and r, returning the ID of the new root
    private int merge(int l, int r) {
        push(l);
        push(r);
        if (l == 0) return r;
        if (r == 0) return l;

        if (priority[l] > priority[r]) {
            right[l] = merge(right[l], r);
            update(l);
            return l;
        } else {
            left[r] = merge(l, left[r]);
            update(r);
            return r;
        }
    }

    // --- Public API (all 0-indexed) ---

    public int size() {
        return size[root];
    }

    /// Insert value v at index pos
    public void insert(int pos, long v) {
        split(root, pos);
        int l = splitL, r = splitR;
        root = merge(merge(l, newNode(v)), r);
    }

    /// Delete the element at index pos
    public void erase(int pos) {
        split(root, pos);
        int l = splitL, mr = splitR;
        split(mr, 1);
        int r = splitR; // Discard splitL (the target element) and merge
        root = merge(l, r);
    }

    /// Get the value of the element at index pos
    public long get(int pos) {
        split(root, pos);
        int l = splitL, mr = splitR;
        split(mr, 1);
        int m = splitL, r = splitR;
        long res = val[m];
        root = merge(merge(l, m), r);
        return res;
    }

    /// Add x to the half-open interval [l, r)
    public void rangeAdd(int l, int r, long x) {
        split(root, l);
        int t1 = splitL, t23 = splitR;
        split(t23, r - l);
        int t2 = splitL, t3 = splitR;

        if (t2 != 0) {
            val[t2] += x;
            sum[t2] += x * size[t2];
            min[t2] += x;
            lazyAdd[t2] += x;
        }
        root = merge(merge(t1, t2), t3);
    }

    /// Reverse the half-open interval [l, r)
    public void reverse(int l, int r) {
        split(root, l);
        int t1 = splitL, t23 = splitR;
        split(t23, r - l);
        int t2 = splitL, t3 = splitR;

        if (t2 != 0) {
            rev[t2] ^= true;
        }
        root = merge(merge(t1, t2), t3);
    }

    /// Get the sum of the half-open interval [l, r)
    public long querySum(int l, int r) {
        split(root, l);
        int t1 = splitL, t23 = splitR;
        split(t23, r - l);
        int t2 = splitL, t3 = splitR;

        long res = sum[t2];
        root = merge(merge(t1, t2), t3);
        return res;
    }

    /// Get the minimum value of the half-open interval [l, r)
    public long queryMin(int l, int r) {
        split(root, l);
        int t1 = splitL, t23 = splitR;
        split(t23, r - l);
        int t2 = splitL, t3 = splitR;

        long res = min[t2];
        root = merge(merge(t1, t2), t3);
        return res;
    }

    static void main(String[] args) {
        // Initialize by allocating up to 100 nodes
        ArrayImplicitTreap treap = new ArrayImplicitTreap(100);

        long[] init = {10, 20, 30, 40, 50};
        for (int i = 0; i < init.length; i++) {
            treap.insert(i, init[i]);
        }

        treap.insert(2, 99);
        treap.reverse(1, 4);
        treap.rangeAdd(0, 3, 5);

        IO.println("Total sum: " + treap.querySum(0, treap.size())); // 264
        IO.println("Min value in [1, 5): " + treap.queryMin(1, 5));  // 20
        IO.println("Value at index 2: " + treap.get(2));             // 104
    }
}
