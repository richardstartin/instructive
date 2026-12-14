public class Chase {
    static final class Node {
        long value;
        Node next;
    }

    static long chase(Node p, int steps) {
        while (steps-- > 0) p = p.next;
        return p.value;
    }

    public static void main(String[] args) {
        int n = 1 << 22;
        Node[] nodes = new Node[n];
        for (int i = 0; i < n; i++) {
            nodes[i] = new Node();
            nodes[i].value = i;
        }
        for (int i = 0; i < n; i++) {
            nodes[i].next = nodes[(i * 1664525 + 1013904223) & (n - 1)];
        }
        System.out.println(chase(nodes[0], 12_000_000));
    }
}
