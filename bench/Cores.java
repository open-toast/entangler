import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A benchmark for the effect of CPU and memory contention on concurrent sessions. It measures how fast each of N threads runs
 * the same workload compared with one thread running alone.
 *
 *   java -Xmx2g bench/Cores.java [thread counts, default 1,2,4,6,8,10,12,14,16,18,24] [seconds per step, default 2]
 *
 * For each thread count and workload, it reports the median and slowest thread speeds and total throughput relative to the
 * single-thread run. "compute" uses register arithmetic. "allocate" builds and reads small maps of newly allocated strings to
 * simulate compiler work.
 */
public class Cores {
    interface Work {
        long round(long seed);
    }

    static long compute(long seed) {
        long value = seed | 1;
        for (int index = 0; index < 200_000; index++) {
            value ^= value << 13;
            value ^= value >>> 7;
            value ^= value << 17;
        }
        return value;
    }

    static long allocate(long seed) {
        HashMap<String, List<Integer>> names = new HashMap<>();
        long value = seed | 1;
        for (int index = 0; index < 2_000; index++) {
            value = value * 6364136223846793005L + 1442695040888963407L;
            String name = "name" + (value >>> 54);
            names.computeIfAbsent(name, key -> new ArrayList<>()).add(index);
        }
        long sum = 0;
        for (List<Integer> uses : names.values()) {
            sum += uses.size() * 31L + uses.get(0);
        }
        return sum + value;
    }

    static double[] step(int threads, double seconds, Work work) throws InterruptedException {
        AtomicBoolean halt = new AtomicBoolean();
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        long[] rounds = new long[threads];
        long[] sink = new long[threads];
        Thread[] running = new Thread[threads];
        for (int index = 0; index < threads; index++) {
            int slot = index;
            running[index] = Thread.ofPlatform().daemon(true).start(() -> {
                ready.countDown();
                try {
                    go.await();
                } catch (InterruptedException interrupted) {
                    return;
                }
                long done = 0;
                long value = slot + 1;
                while (!halt.get()) {
                    value = work.round(value);
                    done++;
                }
                rounds[slot] = done;
                sink[slot] = value;
            });
        }
        ready.await();
        long begin = System.nanoTime();
        go.countDown();
        Thread.sleep((long) (seconds * 1000));
        halt.set(true);
        for (Thread thread : running) {
            thread.join();
        }
        double elapsed = (System.nanoTime() - begin) / 1e9;
        double[] rates = new double[threads];
        for (int index = 0; index < threads; index++) {
            rates[index] = rounds[index] / elapsed;
        }
        java.util.Arrays.sort(rates);
        return rates;
    }

    public static void main(String[] arguments) throws InterruptedException {
        String[] counts = (arguments.length > 0 ? arguments[0] : "1,2,4,6,8,10,12,14,16,18,24").split(",");
        double seconds = arguments.length > 1 ? Double.parseDouble(arguments[1]) : 2;
        Work[] kinds = {Cores::compute, Cores::allocate};
        String[] names = {"compute", "allocate"};
        double[] alone = new double[kinds.length];
        for (int kind = 0; kind < kinds.length; kind++) {
            step(4, 3, kinds[kind]);
            double[] rates = step(1, seconds, kinds[kind]);
            alone[kind] = rates[0];
        }
        System.out.println("| Threads | compute: median / slowest thread / total | allocate: median / slowest thread / total |");
        System.out.println("|---|---|---|");
        for (String count : counts) {
            int threads = Integer.parseInt(count.trim());
            StringBuilder row = new StringBuilder("| " + threads + " |");
            for (int kind = 0; kind < kinds.length; kind++) {
                double[] rates = step(threads, seconds, kinds[kind]);
                double total = 0;
                for (double rate : rates) {
                    total += rate;
                }
                row.append(String.format(" %.2f / %.2f / %.1f |", rates[threads / 2] / alone[kind], rates[0] / alone[kind], total / alone[kind]));
            }
            System.out.println(row);
        }
    }
}
