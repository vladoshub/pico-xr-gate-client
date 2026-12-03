import android.os.IBinder;
import android.os.SystemClock;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PicoLive {
    private static final long SECOND = 1_000_000_000L;
    private static final Pattern IMU_LINE = Pattern.compile(
            "updateIMU:([12]),(\\d+),([^,]+),([^,]+),([^,]+),temp [^,]+,[^,]+,\\d+, reserved1 -?\\d+");

    public static void main(String[] args) throws Exception {
        if (args.length != 6 && args.length != 7) {
            throw new IllegalArgumentException(
                    "Expected host camera-port imu-port maps tracking-pid qtimer-minus-boottime [rectified|kb4]");
        }
        String host = args[0];
        int cameraPort = Integer.parseInt(args[1]);
        int imuPort = Integer.parseInt(args[2]);
        String mode = args.length == 7 ? args[6] : "kb4";
        boolean kb4 = mode.equals("kb4");
        if (!kb4 && !mode.equals("rectified")) {
            throw new IllegalArgumentException("Unknown camera mode: " + mode);
        }
        FrameTransform transform = kb4 ? PicoLive::rotateKb4 : new Rectifier(new File(args[3]))::remap;
        int width = kb4 ? PicoCamera.HEIGHT : PicoCamera.WIDTH;
        int height = kb4 ? PicoCamera.WIDTH : PicoCamera.HEIGHT;
        long qtimerOffsetNs = Long.parseLong(args[5]);
        LongSupplier clock = () -> SystemClock.elapsedRealtimeNanos() + qtimerOffsetNs;
        System.out.println("QTimer minus BOOTTIME (ns): " + qtimerOffsetNs);
        String session = UUID.randomUUID().toString();
        IBinder service = PicoCamera.service();
        try (PicoCamera.DmaMapping left = PicoCamera.open(service, 4);
             PicoCamera.DmaMapping right = PicoCamera.open(service, 5);
             Xrci video = new Xrci(host, cameraPort, Xrci.primaryHello(session, width, height), clock)) {
            video.ready();
            try (Xrci imu = new Xrci(host, imuPort, Xrci.imuHello(session), clock)) {
                imu.ready();
                System.out.printf("READY host=%s camera=%d imu=%d session=%s mode=%s size=%dx%d%n",
                        host, cameraPort, imuPort, session, mode, width, height);
                stream(left.view, right.view, video, imu, transform, kb4, args[4], clock);
            }
        }
    }

    private static void stream(ByteBuffer leftView, ByteBuffer rightView, Xrci video, Xrci imu,
                               FrameTransform transform, boolean leftFirst, String trackingPid,
                               LongSupplier clock) throws Exception {
        CameraRing left = new CameraRing(leftView, 2);
        CameraRing right = new CameraRing(rightView, 3);
        ArrayBlockingQueue<StereoPair> pending = new ArrayBlockingQueue<>(1);
        AtomicReference<Exception> workerFailure = new AtomicReference<>();
        AtomicLong framesSent = new AtomicLong();
        AtomicLong imuSent = new AtomicLong();
        AtomicLong lastImuNs = new AtomicLong(System.nanoTime());
        Process logcat = new ProcessBuilder("/system/bin/logcat", "--pid=" + trackingPid,
                "-T", "1", "-v", "raw", "-s", "PvrTrackingService:I")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        Thread logcatCleanup = new Thread(logcat::destroy, "stop-imu-logcat");
        Runtime.getRuntime().addShutdownHook(logcatCleanup);
        Thread cameraWriter = worker("camera-tcp", workerFailure, () -> {
            byte[] leftOut = new byte[PicoCamera.PIXELS];
            byte[] rightOut = new byte[PicoCamera.PIXELS];
            while (true) {
                StereoPair pair = pending.take();
                transform.apply(0, pair.left.pixels, leftOut);
                transform.apply(1, pair.right.pixels, rightOut);
                // The DMA rings are in tag2/tag3 order. KB4 publishes physical left/right.
                video.frames(pair.left.sequence, pair.time,
                        leftFirst ? rightOut : leftOut, leftFirst ? leftOut : rightOut);
                framesSent.incrementAndGet();
            }
        });
        Thread imuWriter = worker("imu-tcp", workerFailure,
                () -> forwardImu(logcat, imu, clock, imuSent, lastImuNs));

        long lastCameraNs = System.nanoTime();
        long lastReportNs = lastCameraNs;
        long lastTimestamp = 0;
        long dropped = 0;
        try {
            while (true) {
                Exception failure = workerFailure.get();
                if (failure != null) throw failure;
                video.check();
                imu.check();
                if (!serviceIsAlive(trackingPid)) throw new IOException("pvrtrackingservice stopped");
                left.scan();
                right.scan();
                while (!left.frames.isEmpty() && !right.frames.isEmpty()) {
                    long leftSeq = left.frames.firstKey();
                    long rightSeq = right.frames.firstKey();
                    if (leftSeq < rightSeq) {
                        left.frames.pollFirstEntry();
                        continue;
                    }
                    if (rightSeq < leftSeq) {
                        right.frames.pollFirstEntry();
                        continue;
                    }
                    StereoPair pair = new StereoPair(left.frames.pollFirstEntry().getValue(),
                            right.frames.pollFirstEntry().getValue());
                    if (pair.time <= lastTimestamp) throw new IOException("Camera QTimer stopped advancing");
                    if (!freshTimestamp(pair.time, clock)) throw new IOException("Camera QTimer disagrees with dumpsys clock");
                    lastTimestamp = pair.time;
                    lastCameraNs = System.nanoTime();
                    if (!pending.offer(pair)) {
                        if (pending.poll() != null) ++dropped;
                        pending.add(pair);
                    }
                }
                long now = System.nanoTime();
                if (now - lastCameraNs > 3 * SECOND) throw new IOException("No synchronized head camera pairs");
                if (now - lastImuNs.get() > 3 * SECOND) throw new IOException("No fresh paired IMU samples in logcat");
                if (now - lastReportNs >= 2 * SECOND) {
                    System.out.printf("sent stereo=%d imu=%d dropped_unsent_stereo=%d%n",
                            framesSent.get(), imuSent.get(), dropped);
                    lastReportNs = now;
                }
                Thread.sleep(2);
            }
        } finally {
            logcat.destroy();
            Runtime.getRuntime().removeShutdownHook(logcatCleanup);
            cameraWriter.interrupt();
            imuWriter.interrupt();
        }
    }

    private static boolean serviceIsAlive(String pid) {
        return new File("/proc/" + pid).isDirectory();
    }

    private static boolean freshTimestamp(long timestamp, LongSupplier clock) {
        long age = clock.getAsLong() - timestamp;
        return age >= -100_000_000L && age <= SECOND;
    }

    private interface Worker {
        void run() throws Exception;
    }

    private static Thread worker(String name, AtomicReference<Exception> error, Worker task) {
        Thread thread = new Thread(() -> {
            try {
                task.run();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                error.compareAndSet(null, failure);
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void forwardImu(Process logcat, Xrci imu, LongSupplier clock,
                                   AtomicLong count, AtomicLong lastSent) throws IOException {
        TreeMap<Long, float[][]> partial = new TreeMap<>();
        long last = 0;
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                logcat.getInputStream(), StandardCharsets.US_ASCII), 16_384)) {
            String line;
            while ((line = lines.readLine()) != null) {
                Matcher match = IMU_LINE.matcher(line.trim());
                if (!match.matches()) continue;
                long stamp = Long.parseLong(match.group(2));
                if (stamp <= last || !freshTimestamp(stamp, clock)) continue;
                float[] vector = {Float.parseFloat(match.group(3)), Float.parseFloat(match.group(4)),
                        Float.parseFloat(match.group(5))};
                if (!Float.isFinite(vector[0]) || !Float.isFinite(vector[1]) || !Float.isFinite(vector[2])) continue;
                float[][] sample = partial.computeIfAbsent(stamp, key -> new float[2][]);
                sample[match.group(1).equals("1") ? 0 : 1] = vector;
                if (sample[0] != null && sample[1] != null) {
                    imu.imu(count.get(), stamp, sample[0], sample[1]);
                    count.incrementAndGet();
                    lastSent.set(System.nanoTime());
                    last = stamp;
                    partial.headMap(stamp, true).clear();
                }
                while (partial.size() > 64) partial.pollFirstEntry();
            }
        }
        throw new IOException("IMU logcat ended");
    }

    private static final class StereoPair {
        final PicoCamera.Frame left;
        final PicoCamera.Frame right;
        final long time;

        StereoPair(PicoCamera.Frame left, PicoCamera.Frame right) {
            this.left = left;
            this.right = right;
            time = left.time + (right.time - left.time) / 2;
        }
    }

    private static final class CameraRing {
        final TreeMap<Long, PicoCamera.Frame> frames = new TreeMap<>();
        final PicoCamera.Reader reader;

        CameraRing(ByteBuffer view, int tag) {
            reader = new PicoCamera.Reader(view, tag);
        }

        void scan() {
            reader.scan(frames);
        }
    }

    private interface FrameTransform {
        void apply(int eye, byte[] input, byte[] output);
    }

    static void rotateKb4(int eye, byte[] input, byte[] output) {
        final int width = PicoCamera.WIDTH;
        final int height = PicoCamera.HEIGHT;
        // Upright KB4: tag2 CW90, tag3 CCW90. Output stride is the source height.
        final int column = eye == 0 ? 0 : width - 1;
        final int columnStep = eye == 0 ? 1 : -1;
        final int firstRow = eye == 0 ? (height - 1) * width : 0;
        final int rowStep = eye == 0 ? -width : width;
        int dest = 0;
        for (int y = 0; y < width; ++y) {
            int source = firstRow + column + y * columnStep;
            for (int x = 0; x < height; ++x) {
                output[dest++] = input[source];
                source += rowStep;
            }
        }
    }

    private static final class Rectifier {
        private final int[][] base = new int[2][PicoCamera.PIXELS];
        private final float[][] dx = new float[2][PicoCamera.PIXELS];
        private final float[][] dy = new float[2][PicoCamera.PIXELS];

        Rectifier(File maps) throws IOException {
            byte[] bytes = new byte[PicoCamera.PIXELS * 2 * Float.BYTES];
            try (DataInputStream input = new DataInputStream(new BufferedInputStream(new FileInputStream(maps)))) {
                if (input.readInt() != 0x58524d31) throw new IOException("Expected XRM1 rectification maps");
                for (int eye = 0; eye < 2; ++eye) {
                    input.readFully(bytes);
                    ByteBuffer coordinates = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < PicoCamera.PIXELS; ++i) {
                        float y = coordinates.getFloat();
                        float x = coordinates.getFloat();
                        if (!(x >= 0 && x < PicoCamera.WIDTH - 1 && y >= 0 && y < PicoCamera.HEIGHT - 1)) {
                            throw new IOException("Invalid rectification coordinate");
                        }
                        int xi = (int) x;
                        int yi = (int) y;
                        base[eye][i] = yi * PicoCamera.WIDTH + xi;
                        dx[eye][i] = x - xi;
                        dy[eye][i] = y - yi;
                    }
                }
                if (input.read() != -1) throw new IOException("Unexpected trailing rectification data");
            }
        }

        void remap(int eye, byte[] input, byte[] output) {
            int[] at = base[eye];
            float[] x = dx[eye];
            float[] y = dy[eye];
            for (int i = 0; i < output.length; ++i) {
                int p = at[i];
                int q = p + PicoCamera.WIDTH;
                int a = input[p] & 255;
                int b = input[q] & 255;
                float top = a + ((input[p + 1] & 255) - a) * x[i];
                float bottom = b + ((input[q + 1] & 255) - b) * x[i];
                output[i] = (byte) Math.round(top + (bottom - top) * y[i]);
            }
        }
    }
}
