import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class Xrci implements Closeable {
    private static final int MAGIC = 0x49435258;
    private static final short VERSION = 1;
    private static final int HEADER_BYTES = 12;
    private static final int HELLO = 1, FRAMES = 2, IMU = 3, PING = 4, PONG = 5, READY = 6;

    private final Socket socket = new Socket();
    private final DataInputStream input;
    private final OutputStream output;
    private final LongSupplier clock;
    private final CountDownLatch handshake = new CountDownLatch(1);
    private final Thread reader;
    private final ByteBuffer sample = little(52);
    private volatile IOException failure;
    private volatile long writeStartedNs;
    private volatile boolean closed;

    Xrci(String host, int port, String hello, LongSupplier clock) throws IOException {
        this.clock = clock;
        try {
            socket.connect(new InetSocketAddress(host, port), 4_000);
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(128 * 1024);
            input = new DataInputStream(socket.getInputStream());
            output = socket.getOutputStream();
            byte[] body = hello.getBytes(StandardCharsets.UTF_8);
            output.write(header(little(HEADER_BYTES), HELLO, body.length).array());
            output.write(body);
        } catch (IOException | RuntimeException error) {
            socket.close();
            throw error;
        }
        reader = new Thread(this::readControl, "xrci-control-" + port);
        reader.setDaemon(true);
        reader.start();
    }

    static String primaryHello(String session, int width, int height) {
        String geometry = ",\"width\":" + width + ",\"height\":" + height + ",\"format\":\"gray8\"";
        return "{\"role\":\"primary\",\"session_id\":\"" + session + "\",\"has_imu\":true,\"views\":["
                + "{\"id\":\"left\"" + geometry + "},"
                + "{\"id\":\"right\"" + geometry + "}]}";
    }

    static String imuHello(String session) {
        return "{\"role\":\"imu\",\"session_id\":\"" + session + "\"}";
    }

    private static ByteBuffer little(int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static ByteBuffer header(ByteBuffer buffer, int kind, int bytes) {
        buffer.clear();
        return buffer.putInt(MAGIC).putShort(VERSION).putShort((short) kind).putInt(bytes);
    }

    void ready() throws IOException, InterruptedException {
        if (!handshake.await(5, TimeUnit.SECONDS)) throw new IOException("XRCI READY timed out");
        check();
    }

    void check() throws IOException {
        if (failure != null) throw failure;
        long started = writeStartedNs;
        if (started != 0 && System.nanoTime() - started > 2_000_000_000L) {
            throw new IOException("TCP sender blocked for more than two seconds");
        }
    }

    private void readControl() {
        ByteBuffer reply = little(36);
        try {
            while (!closed) {
                int magic = Integer.reverseBytes(input.readInt());
                int version = Short.toUnsignedInt(Short.reverseBytes(input.readShort()));
                int kind = Short.toUnsignedInt(Short.reverseBytes(input.readShort()));
                int bytes = Integer.reverseBytes(input.readInt());
                if (magic != MAGIC || version != VERSION) throw new IOException("Expected XRCI v1");
                if (kind == READY && bytes == 0) {
                    handshake.countDown();
                } else if (kind == PING && bytes == 8) {
                    long t0 = Long.reverseBytes(input.readLong());
                    pong(reply, t0, clock.getAsLong());
                } else {
                    throw new IOException("Unexpected XRCI control kind=" + kind + " bytes=" + bytes);
                }
            }
        } catch (IOException error) {
            if (!closed) {
                failure = error instanceof EOFException ? new IOException("Receiver disconnected", error) : error;
            }
        } finally {
            handshake.countDown();
        }
    }

    private synchronized void pong(ByteBuffer buffer, long t0, long t1) throws IOException {
        header(buffer, PONG, 24).putLong(t0).putLong(t1).putLong(clock.getAsLong());
        writeStartedNs = System.nanoTime();
        try {
            output.write(buffer.array());
        } finally {
            writeStartedNs = 0;
        }
    }

    synchronized void frames(long seq, long time, byte[] left, byte[] right) throws IOException {
        header(sample, FRAMES, 16 + left.length + right.length).putLong(seq).putLong(time);
        writeStartedNs = System.nanoTime();
        try {
            output.write(sample.array(), 0, HEADER_BYTES + 16);
            output.write(left);
            output.write(right);
        } finally {
            writeStartedNs = 0;
        }
    }

    synchronized void imu(long seq, long time, float[] gyro, float[] accel) throws IOException {
        header(sample, IMU, 40).putLong(seq).putLong(time);
        for (float value : gyro) sample.putFloat(value);
        for (float value : accel) sample.putFloat(value);
        writeStartedNs = System.nanoTime();
        try {
            output.write(sample.array());
        } finally {
            writeStartedNs = 0;
        }
    }

    @Override public void close() throws IOException {
        closed = true;
        socket.close();
    }
}
