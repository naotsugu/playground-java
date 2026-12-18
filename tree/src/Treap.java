import java.util.SplittableRandom;

public class Treap {

    private static final SplittableRandom rand = new SplittableRandom();

    private static class Node {
        long key;       // * Biggest difference from Implicit Treap: holds an explicit "key"
        int priority;   // Random priority for the heap property
        int size;       // Size of the subtree (used to find the k-th smallest value)
        Node left, right;

        Node(long key) {
            this.key = key;
            this.priority = rand.nextInt();
            this.size = 1;
        }
    }

    private Node root;

    // Get the size of a subtree (null-safe)
    private int size(Node t) {
        return t == null ? 0 : t.size;
    }

    // Recalculate own size from children's information
    private void update(Node t) {
        if (t == null) return;
        t.size = 1 + size(t.left) + size(t.right);
    }

    /// Split tree t into "tree with keys < k (res[0])" and "tree with keys >= k (res[1])"
    private Node[] split(Node t, long k) {
        if (t == null) return new Node[]{null, null};

        if (t.key < k) {
            // Since t < k, it belongs to the left group. Recursively split the right subtree.
            Node[] res = split(t.right, k);
            t.right = res[0];
            update(t);
            return new Node[]{t, res[1]};
        } else {
            // Since t >= k, it belongs to the right group. Recursively split the left subtree.
            Node[] res = split(t.left, k);
            t.left = res[1];
            update(t);
            return new Node[]{res[0], t};
        }
    }

    /// Merge two trees l and r (assumes all keys in l <= all keys in r)
    private Node merge(Node l, Node r) {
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

    // --- Public API (Operations as an ordered set) ---

    public int size() {
        return size(root);
    }

    /// Search whether key k is contained (same procedure as a standard binary search tree)
    public boolean contains(long k) {
        Node cur = root;
        while (cur != null) {
            if (cur.key == k) return true;
            cur = (k < cur.key) ? cur.left : cur.right;
        }
        return false;
    }

    /// Insert key k (implemented as a set that does not allow duplicates)
    public void insert(long k) {
        if (contains(k)) return; // Remove this line if allowing duplicates (multiset)
        Node[] p = split(root, k);
        root = merge(merge(p[0], new Node(k)), p[1]);
    }

    /// Delete key k
    public void erase(long k) {
        Node[] p1 = split(root, k);       // Split into < k (p1[0]) and >= k (p1[1])
        Node[] p2 = split(p1[1], k + 1);  // Split into <= k (p2[0]) and > k (p2[1])
        root = merge(p1[0], p2[1]);       // Merge while excluding k itself (p2[0])
    }

    /// Get the k-th smallest element (0-indexed)
    public long kthSmallest(int k) {
        Node cur = root;
        while (cur != null) {
            int leftSize = size(cur.left);
            if (k == leftSize) {
                return cur.key;
            } else if (k < leftSize) {
                cur = cur.left;
            } else {
                k -= leftSize + 1;
                cur = cur.right;
            }
        }
        throw new IndexOutOfBoundsException("Index: " + k);
    }

    /// Return the number of elements strictly less than key k (index of lower_bound)
    public int countLessThan(long k) {
        Node cur = root;
        int count = 0;
        while (cur != null) {
            if (cur.key < k) {
                count += 1 + size(cur.left);
                cur = cur.right;
            } else {
                cur = cur.left;
            }
        }
        return count;
    }

    static void main(String[] args) {
        Treap treap = new Treap();

        // Automatically maintained in sorted order even when inserted in random order
        treap.insert(40);
        treap.insert(10);
        treap.insert(50);
        treap.insert(20);
        treap.insert(30);

        IO.println("Contains 30: " + treap.contains(30));                       // true
        IO.println("2nd smallest value (0-indexed): " + treap.kthSmallest(2));  // 30
        IO.println("Count of elements < 35: " + treap.countLessThan(35));       // 3 (10, 20, 30)

        treap.erase(30);
        IO.println("2nd smallest value after erasing 30: " + treap.kthSmallest(2)); // 40
    }

}
