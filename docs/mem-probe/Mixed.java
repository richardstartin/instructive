/** Alternating Java and JNI traversals for an opt-in live PMU check. */
public class Mixed {
    static native long walk(int steps);
    static volatile long sink;

    public static void main(String[] args) {
        System.load(args[0]);
        Chase.Node[] nodes = new Chase.Node[1 << 20];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new Chase.Node();
            nodes[i].value = i;
        }
        for (int i = 0; i < nodes.length; i++)
            nodes[i].next = nodes[(i * 1664525 + 1013904223) & (nodes.length - 1)];
        while (true) {
            sink = Chase.chase(nodes[0], 500_000);
            sink = walk(500_000);
        }
    }
}
