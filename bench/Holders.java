import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A heap dump tool that groups instances of a class by the shape of the shortest reference chain from a GC root. It prints each
 * chain shape and its count. For each instance, it follows strong references alone if possible, otherwise it also follows soft
 * references.
 *
 *   jcmd <worker pid> GC.heap_dump <file.hprof>
 *   java -Xmx8g bench/Holders.java <file.hprof> <end of a class name> [shapes to print, default 6]
 */
public class Holders {
    private static final ValueLayout.OfShort SHORT = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
    private static final int OBJECT = 2;
    private static final byte CLASS = 0;
    private static final byte INSTANCE = 1;
    private static final byte ARRAY = 2;
    private static final int STRONG = 0;
    private static final int SOFT = 1;
    private static final int WEAK = 2;
    private static final int UNSEEN = -1;
    private static final int ROOT = -2;

    private static final class Klass {
        long superId;
        long loaderId;
        String name = "?";
        int[] ownTypes = {};
        long[] ownNames = {};
        long[] staticValues = {};
        long[] staticNames = {};
        int[] offsets;
        String[] names;
        int reference = STRONG;
        int referentOffset = -1;
    }

    private static MemorySegment dump;
    private static int idSize;
    private static final Map<Long, String> strings = new HashMap<>();
    private static final Map<Long, Klass> classes = new HashMap<>();
    private static final Map<Long, String> rootKinds = new HashMap<>();
    private static long[] keys = new long[1 << 22];
    private static int[] slots = new int[1 << 22];
    private static long[] where = new long[1 << 20];
    private static byte[] kinds = new byte[1 << 20];
    private static int nodes;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: java -Xmx8g bench/Holders.java <file.hprof> <end of a class name> [shapes to print]");
            System.exit(2);
        }
        int shapes = args.length > 2 ? Integer.parseInt(args[2]) : 6;
        try (FileChannel channel = FileChannel.open(Path.of(args[0]))) {
            dump = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), Arena.global());
        }
        scan();
        classes.values().forEach(Holders::layout);
        int[] starts = new int[nodes + 1];
        for (int node = 0; node < nodes; node++) {
            starts[node + 1] = Math.addExact(starts[node], width(node));
        }
        int[] edges = new int[starts[nodes]];
        for (int node = 0; node < nodes; node++) {
            link(node, edges, starts[node]);
        }
        int[] parents = reach(starts, edges);
        report(args[1], shapes, parents, starts, edges);
    }

    private static void scan() {
        long at = 0;
        while (u1(at) != 0) {
            at++;
        }
        idSize = u4(at + 1);
        at += 13;
        while (at < dump.byteSize()) {
            int tag = u1(at);
            long length = u4(at + 5) & 0xFFFFFFFFL;
            long body = at + 9;
            if (tag == 0x01) {
                byte[] text = dump.asSlice(body + idSize, length - idSize).toArray(ValueLayout.JAVA_BYTE);
                strings.put(id(body), new String(text, StandardCharsets.UTF_8));
            } else if (tag == 0x02) {
                klass(id(body + 4)).name = strings.getOrDefault(id(body + 8 + idSize), "?").replace('/', '.');
            } else if (tag == 0x0C || tag == 0x1C) {
                segment(body, body + length);
            }
            at = body + length;
        }
    }

    private static void segment(long from, long to) {
        long at = from;
        while (at < to) {
            int tag = u1(at++);
            switch (tag) {
                case 0xFF -> at = root(at, "unknown", 0);
                case 0x01 -> at = root(at, "JNI global", idSize);
                case 0x02 -> at = root(at, "JNI local", 8);
                case 0x03 -> at = root(at, "thread stack", 8);
                case 0x04 -> at = root(at, "native stack", 4);
                case 0x05 -> at = root(at, "system class", 0);
                case 0x06 -> at = root(at, "thread block", 4);
                case 0x07 -> at = root(at, "monitor", 0);
                case 0x08 -> at = root(at, "thread", 8);
                case 0x20 -> at = classDump(at);
                case 0x21 -> {
                    add(id(at), INSTANCE, at);
                    at += 2L * idSize + 8 + (u4(at + 2L * idSize + 4) & 0xFFFFFFFFL);
                }
                case 0x22 -> {
                    add(id(at), ARRAY, at);
                    at += 2L * idSize + 8 + (long) u4(at + idSize + 4) * idSize;
                }
                case 0x23 -> at += idSize + 9 + (long) u4(at + idSize + 4) * size(u1(at + idSize + 8));
                default -> throw new IllegalStateException("unknown heap record " + tag + " at " + (at - 1));
            }
        }
    }

    private static long root(long at, String kind, int extra) {
        rootKinds.putIfAbsent(id(at), kind);
        return at + idSize + extra;
    }

    private static long classDump(long start) {
        long at = start;
        Klass klass = klass(id(at));
        add(id(at), CLASS, start);
        at += idSize + 4;
        klass.superId = id(at);
        klass.loaderId = id(at + idSize);
        at += 6L * idSize + 4;
        int constants = u2(at);
        at += 2;
        for (int index = 0; index < constants; index++) {
            at += 3 + size(u1(at + 2));
        }
        int statics = u2(at);
        at += 2;
        long[] values = new long[statics];
        long[] names = new long[statics];
        int kept = 0;
        for (int index = 0; index < statics; index++) {
            int type = u1(at + idSize);
            if (type == OBJECT && id(at + idSize + 1) != 0) {
                names[kept] = id(at);
                values[kept++] = id(at + idSize + 1);
            }
            at += idSize + 1 + size(type);
        }
        klass.staticValues = Arrays.copyOf(values, kept);
        klass.staticNames = Arrays.copyOf(names, kept);
        int fields = u2(at);
        at += 2;
        klass.ownTypes = new int[fields];
        klass.ownNames = new long[fields];
        for (int index = 0; index < fields; index++) {
            klass.ownNames[index] = id(at);
            klass.ownTypes[index] = u1(at + idSize);
            at += idSize + 1;
        }
        return at;
    }

    private static void layout(Klass klass) {
        List<Integer> offsets = new ArrayList<>();
        List<String> names = new ArrayList<>();
        int offset = 0;
        for (Klass current = klass; current != null; current = classes.get(current.superId)) {
            for (int index = 0; index < current.ownTypes.length; index++) {
                String field = strings.getOrDefault(current.ownNames[index], "?");
                if (current.ownTypes[index] == OBJECT) {
                    if (current.name.equals("java.lang.ref.Reference") && field.equals("referent")) {
                        klass.referentOffset = offset;
                    }
                    offsets.add(offset);
                    names.add(field);
                }
                offset += size(current.ownTypes[index]);
            }
            if (current.name.equals("java.lang.ref.SoftReference")) {
                klass.reference = SOFT;
            } else if (current.name.equals("java.lang.ref.WeakReference") || current.name.equals("java.lang.ref.PhantomReference")) {
                klass.reference = WEAK;
            }
        }
        klass.offsets = offsets.stream().mapToInt(Integer::intValue).toArray();
        klass.names = names.toArray(String[]::new);
    }

    private static int width(int node) {
        long at = where[node];
        return switch (kinds[node]) {
            case CLASS -> classes.get(id(at)).staticValues.length + 2;
            case INSTANCE -> classes.get(id(at + idSize + 4)).offsets.length;
            default -> u4(at + idSize + 4);
        };
    }

    private static void link(int node, int[] edges, int start) {
        long at = where[node];
        switch (kinds[node]) {
            case CLASS -> {
                Klass klass = classes.get(id(at));
                for (int index = 0; index < klass.staticValues.length; index++) {
                    edges[start + index] = find(klass.staticValues[index]) + 1;
                }
                edges[start + klass.staticValues.length] = find(klass.superId) + 1;
                edges[start + klass.staticValues.length + 1] = find(klass.loaderId) + 1;
            }
            case INSTANCE -> {
                Klass klass = classes.get(id(at + idSize + 4));
                long data = at + 2L * idSize + 8;
                for (int index = 0; index < klass.offsets.length; index++) {
                    int target = find(id(data + klass.offsets[index])) + 1;
                    boolean referent = klass.offsets[index] == klass.referentOffset;
                    edges[start + index] = referent && klass.reference == WEAK ? 0 : referent && klass.reference == SOFT ? -target : target;
                }
            }
            default -> {
                int count = u4(at + idSize + 4);
                long data = at + 2L * idSize + 8;
                for (int index = 0; index < count; index++) {
                    edges[start + index] = find(id(data + (long) index * idSize)) + 1;
                }
            }
        }
    }

    private static int[] reach(int[] starts, int[] edges) {
        int[] parents = new int[nodes];
        Arrays.fill(parents, UNSEEN);
        int[] queue = new int[nodes];
        int tail = 0;
        for (long root : rootKinds.keySet()) {
            int node = find(root);
            if (node >= 0 && parents[node] == UNSEEN) {
                parents[node] = ROOT;
                queue[tail++] = node;
            }
        }
        int head = 0;
        for (boolean soft : new boolean[] {false, true}) {
            if (soft) {
                head = 0;
            }
            while (head < tail) {
                int node = queue[head++];
                for (int edge = starts[node]; edge < starts[node + 1]; edge++) {
                    int target = soft ? Math.abs(edges[edge]) : edges[edge];
                    if (target > 0 && parents[target - 1] == UNSEEN) {
                        parents[target - 1] = node;
                        queue[tail++] = target - 1;
                    }
                }
            }
        }
        return parents;
    }

    private static void report(String suffix, int shapes, int[] parents, int[] starts, int[] edges) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        int found = 0;
        int unreachable = 0;
        for (int node = 0; node < nodes; node++) {
            if (kinds[node] != INSTANCE || !classes.get(id(where[node] + idSize + 4)).name.endsWith(suffix)) {
                continue;
            }
            found++;
            if (parents[node] == UNSEEN) {
                unreachable++;
                continue;
            }
            List<String> chain = new ArrayList<>();
            int current = node;
            while (parents[current] != ROOT) {
                String step = step(parents[current], current, starts, edges);
                if (chain.isEmpty() || !chain.getLast().equals(step)) {
                    chain.add(step);
                }
                current = parents[current];
            }
            chain.add("root: " + rootKinds.get(id(where[current])) + " " + name(current));
            counts.merge(String.join("\n", chain.reversed()), 1, Integer::sum);
        }
        System.out.printf("%d instances of *%s, %d not reachable from a root, %d chain shapes%n", found, suffix, unreachable, counts.size());
        counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(shapes).forEach(entry -> {
            System.out.printf("%n%d instances held by:%n", entry.getValue());
            for (String line : entry.getKey().split("\n")) {
                System.out.println("  " + line);
            }
        });
    }

    private static String step(int from, int to, int[] starts, int[] edges) {
        int index = 0;
        boolean soft = false;
        for (int edge = starts[from]; edge < starts[from + 1]; edge++) {
            if (Math.abs(edges[edge]) == to + 1) {
                index = edge - starts[from];
                soft = edges[edge] < 0;
                if (!soft) {
                    break;
                }
            }
        }
        long at = where[from];
        return switch (kinds[from]) {
            case CLASS -> {
                Klass klass = classes.get(id(at));
                int statics = klass.staticValues.length;
                yield index < statics ? "static " + klass.name + "." + strings.getOrDefault(klass.staticNames[index], "?") : "class " + klass.name;
            }
            case INSTANCE -> {
                Klass klass = classes.get(id(at + idSize + 4));
                yield klass.name + "." + klass.names[index] + (soft ? " (soft)" : "");
            }
            default -> name(from);
        };
    }

    private static String name(int node) {
        long at = where[node];
        return switch (kinds[node]) {
            case CLASS -> "class " + classes.get(id(at)).name;
            case INSTANCE -> classes.get(id(at + idSize + 4)).name;
            default -> classes.containsKey(id(at + idSize + 8)) ? classes.get(id(at + idSize + 8)).name : "[]";
        };
    }

    private static Klass klass(long id) {
        return classes.computeIfAbsent(id, key -> new Klass());
    }

    private static void add(long id, byte kind, long at) {
        if (nodes == where.length) {
            where = Arrays.copyOf(where, nodes * 2);
            kinds = Arrays.copyOf(kinds, nodes * 2);
        }
        if (nodes * 2 >= keys.length) {
            long[] oldKeys = keys;
            int[] oldSlots = slots;
            keys = new long[oldKeys.length * 2];
            slots = new int[oldKeys.length * 2];
            for (int index = 0; index < oldKeys.length; index++) {
                if (oldKeys[index] != 0) {
                    put(oldKeys[index], oldSlots[index]);
                }
            }
        }
        where[nodes] = at;
        kinds[nodes] = kind;
        put(id, nodes++);
    }

    private static void put(long id, int node) {
        int slot = slot(id);
        while (keys[slot] != 0 && keys[slot] != id) {
            slot = (slot + 1) & (keys.length - 1);
        }
        keys[slot] = id;
        slots[slot] = node;
    }

    private static int find(long id) {
        if (id == 0) {
            return -1;
        }
        int slot = slot(id);
        while (keys[slot] != 0) {
            if (keys[slot] == id) {
                return slots[slot];
            }
            slot = (slot + 1) & (keys.length - 1);
        }
        return -1;
    }

    private static int slot(long id) {
        long mixed = id * 0x9E3779B97F4A7C15L;
        return (int) (mixed >>> 32) & (keys.length - 1);
    }

    private static int size(int type) {
        return switch (type) {
            case OBJECT -> idSize;
            case 4, 8 -> 1;
            case 5, 9 -> 2;
            case 6, 10 -> 4;
            case 7, 11 -> 8;
            default -> throw new IllegalStateException("unknown field type " + type);
        };
    }

    private static long id(long at) {
        return idSize == 8 ? dump.get(LONG, at) : dump.get(INT, at) & 0xFFFFFFFFL;
    }

    private static int u4(long at) {
        return dump.get(INT, at);
    }

    private static int u2(long at) {
        return dump.get(SHORT, at) & 0xFFFF;
    }

    private static int u1(long at) {
        return dump.get(ValueLayout.JAVA_BYTE, at) & 0xFF;
    }
}
