import java.util.SplittableRandom;

public class ArrayTreap {
    private static final SplittableRandom rand = new SplittableRandom();

    // Manage each node's information using primitive arrays (index 0 is treated as null)
    private final int[] left;
    private final int[] right;
    private final int[] priority;
    private final int[] size;
    private final long[] key; // * Biggest difference from Implicit Treap: holds an explicit "key"

    private int nodeCount = 0;
    private int root = 0;

    // Reusable fields to store the results of split
    private int splitL, splitR;

    /// @param maxNodes Maximum number of nodes (maximum number of insert calls)
    public ArrayTreap(int maxNodes) {
        int cap = maxNodes + 1;
        left = new int[cap];
        right = new int[cap];
        priority = new int[cap];
        size = new int[cap];
        key = new long[cap];
    }

    private int newNode(long k) {
        int id = ++nodeCount;
        key[id] = k;
        priority[id] = rand.nextInt();
        size[id] = 1;
        return id;
    }

    private void update(int t) {
        if (t == 0) return;
        size[t] = 1 + size[left[t]] + size[right[t]];
    }

    /// Split tree t into "tree with keys < k (splitL)" and "tree with keys >= k (splitR)"
    /// Unlike Implicit Treap, which splits by the first k elements, this splits by comparing key values.
    private void split(int t, long k) {
        if (t == 0) {
            splitL = 0;
            splitR = 0;
            return;
        }

        if (key[t] < k) {
            // Since t < k, it belongs to the left group. Recursively split the right subtree.
            split(right[t], k);
            right[t] = splitL;
            update(t);
            splitL = t;
        } else {
            // Since t >= k, it belongs to the right group. Recursively split the left subtree.
            split(left[t], k);
            left[t] = splitR;
            update(t);
            splitR = t;
        }
    }

    /// Merge two trees l and r (assumes all keys in l <= all keys in r)
    private int merge(int l, int r) {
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

    // --- Public API (Operations as a set / ordered set) ---

    public int size() {
        return size[root];
    }

    /// Search whether key k is contained (can simply traverse as a binary search tree without using split)
    public boolean contains(long k) {
        int cur = root;
        while (cur != 0) {
            if (key[cur] == k) return true;
            cur = (k < key[cur]) ? left[cur] : right[cur];
        }
        return false;
    }

    /// Insert key k (implemented as a set that does not allow duplicates)
    public void insert(long k) {
        if (contains(k)) return; // Remove this line if allowing duplicates (multiset)
        split(root, k);
        int l = splitL, r = splitR;
        root = merge(merge(l, newNode(k)), r);
    }

    /// Delete key k
    public void erase(long k) {
        split(root, k);     // Split into < k (l) and >= k (mr)
        int l = splitL, mr = splitR;
        split(mr, k + 1);   // Split into <= k (i.e., only k) (m) and > k (r)
        int r = splitR;     // Discard splitL (m) and merge
        root = merge(l, r);
    }

    /// Get the k-th smallest element (0-indexed) (order statistic tree feature)
    public long kthSmallest(int k) {
        int cur = root;
        while (cur != 0) {
            int leftSize = size[left[cur]];
            if (k == leftSize) {
                return key[cur];
            } else if (k < leftSize) {
                cur = left[cur];
            } else {
                k -= leftSize + 1;
                cur = right[cur];
            }
        }
        throw new IndexOutOfBoundsException("Index: " + k);
    }

    /// Return the number of elements strictly less than key k (index of lower_bound)
    public int countLessThan(long k) {
        int cur = root;
        int count = 0;
        while (cur != 0) {
            if (key[cur] < k) {
                count += 1 + size[left[cur]];
                cur = right[cur];
            } else {
                cur = left[cur];
            }
        }
        return count;
    }

    static void main(String[] args) {
        ArrayTreap treap = new ArrayTreap(100);

        // Automatically maintained in sorted order even when inserted in random order
        treap.insert(40);
        treap.insert(10);
        treap.insert(50);
        treap.insert(20);
        treap.insert(30);

        IO.println("Contains 30: " + treap.contains(30));                      // true
        IO.println("2nd smallest value (0-indexed): " + treap.kthSmallest(2)); // 30
        IO.println("Count of elements < 35: " + treap.countLessThan(35));      // 3 (10, 20, 30)

        treap.erase(30);
        IO.println("2nd smallest value after erasing 30: " + treap.kthSmallest(2)); // 40
    }
}
