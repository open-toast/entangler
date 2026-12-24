import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * A benchmark for how long the CPU takes to reach full speed after a thread has been idle. The thread sleeps, then times equal
 * batches of arithmetic that access no memory.
 *
 * usage: java --enable-native-access=ALL-UNNAMED bench/Ramp.java [idle milliseconds] [rounds] [default|interactive|realtime]
 * [helpers]
 *
 * On macOS, the third argument requests the user-interactive class (interactive) or the time-constraint policy (realtime) for the
 * measuring thread. Helper threads wake up with that thread and stay busy throughout the measurement.
 */
public class Ramp {
    private static final int CHUNKS = 60;
    private static final long CHUNK_ITERATIONS = 400_000;
    private static volatile long wakeAt;
    private static volatile boolean measuring;

    public static void main(String[] args) throws Throwable {
        long idle = args.length > 0 ? Long.parseLong(args[0]) : 1200;
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 15;
        String scheduling = args.length > 2 ? args[2] : "default";
        if (!scheduling.equals("default")) {
            System.out.println(scheduling + " accepted: " + (schedule(scheduling) == 0));
        }
        int helpers = args.length > 3 ? Integer.parseInt(args[3]) : 0;
        for (int helper = 0; helper < helpers; helper++) {
            Thread.ofPlatform().daemon(true).start(Ramp::help);
        }
        long sink = 0;
        for (int warm = 0; warm < 2000; warm++) {
            sink += chunk(warm);
        }
        double[] total = new double[CHUNKS];
        for (int round = 0; round < rounds; round++) {
            wakeAt = System.nanoTime() + idle * 1_000_000;
            Thread.sleep(idle);
            measuring = true;
            for (int index = 0; index < CHUNKS; index++) {
                long begin = System.nanoTime();
                sink += chunk(index);
                total[index] += (System.nanoTime() - begin) / 1000.0;
            }
            measuring = false;
        }
        double steady = 0;
        for (int index = CHUNKS - 10; index < CHUNKS; index++) {
            steady += total[index] / rounds / 10;
        }
        System.out.printf("after %d ms idle, steady chunk %.0f us%n", idle, steady);
        double elapsed = 0;
        for (int index = 0; index < CHUNKS; index++) {
            double mean = total[index] / rounds;
            if (index < 12 || index % 6 == 0) {
                System.out.printf("  at %5.1f ms: %.2fx%n", elapsed / 1000, mean / steady);
            }
            elapsed += mean;
        }
        if (sink == 42) {
            System.out.println();
        }
    }

    private static void help() {
        long seen = 0;
        long sink = 0;
        while (true) {
            long target = wakeAt;
            if (target == seen) {
                sleep(1);
                continue;
            }
            seen = target;
            sleep(Math.max(0, (target - System.nanoTime()) / 1_000_000));
            while (!measuring) {
                Thread.onSpinWait();
            }
            while (measuring) {
                sink += chunk(sink);
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            throw new IllegalStateException(interrupted);
        }
    }

    private static int schedule(String scheduling) throws Throwable {
        Linker linker = Linker.nativeLinker();
        if (scheduling.equals("interactive")) {
            return (int) linker.downcallHandle(
                linker.defaultLookup().find("pthread_set_qos_class_self_np").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
            ).invoke(0x21, 0);
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment self = (MemorySegment) linker.downcallHandle(
                linker.defaultLookup().find("pthread_self").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS)
            ).invoke();
            int port = (int) linker.downcallHandle(
                linker.defaultLookup().find("pthread_mach_thread_np").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
            ).invoke(self);
            MemorySegment policy = arena.allocate(16);
            policy.set(ValueLayout.JAVA_INT, 0, 0);
            policy.set(ValueLayout.JAVA_INT, 4, 960_000);
            policy.set(ValueLayout.JAVA_INT, 8, 1_200_000);
            policy.set(ValueLayout.JAVA_INT, 12, 1);
            return (int) linker.downcallHandle(
                linker.defaultLookup().find("thread_policy_set").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
            ).invoke(port, 2, policy, 4);
        }
    }

    private static long chunk(long seed) {
        long state = seed * 2685821657736338717L + 1;
        for (long index = 0; index < CHUNK_ITERATIONS; index++) {
            state ^= state << 13;
            state ^= state >>> 7;
            state ^= state << 17;
        }
        return state;
    }
}
