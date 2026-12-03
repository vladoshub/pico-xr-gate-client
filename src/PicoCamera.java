import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.TreeMap;

final class PicoCamera {
    static final int WIDTH = 640;
    static final int HEIGHT = 480;
    static final int PIXELS = WIDTH * HEIGHT;
    private static final int GET_CAMERA_SHARE_MEMORY = 14;
    private static final int RING_HEADER_BYTES = 24;
    private static final int SLOT_COUNT = 5;
    private static final int SLOT_HEADER_BYTES = 122;
    private static final int SLOT_BYTES = SLOT_HEADER_BYTES + 640 * 481;
    private static final int BUFFER_BYTES = RING_HEADER_BYTES + SLOT_COUNT * SLOT_BYTES;
    private static final int LATEST_SLOT_OFFSET = 16;
    private static final int TAG_OFFSET = 17;
    private static final int SOURCE_TIME_OFFSET = 50;
    private static final int FIELD_66_OFFSET = 66;

    static IBinder service() throws Exception {
        IBinder service = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("checkService", String.class).invoke(null, "pvrtracking");
        if (service == null || !"PXR.ITrackingService".equals(service.getInterfaceDescriptor())) {
            throw new IllegalStateException("Expected PXR.ITrackingService");
        }
        return service;
    }

    static DmaMapping open(IBinder service, int type) throws Exception {
        try (ParcelFileDescriptor fd = requestBuffer(service, type, 1)) {
            if (fd == null) throw new IllegalStateException("Unsupported head camera type " + type);
            return new DmaMapping(fd);
        }
    }

    static ParcelFileDescriptor requestBuffer(IBinder service, int type, int kind)
            throws Exception {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            String descriptor = service.getInterfaceDescriptor();
            System.out.println("binder=" + descriptor);
            request.writeInterfaceToken(descriptor);
            request.writeInt(type);
            request.writeInt(kind);
            if (!service.transact(GET_CAMERA_SHARE_MEMORY, request, reply, 0)) {
                throw new IllegalStateException("GetCameraShareMemory transaction was not handled");
            }
            reply.readException();
            int status = reply.readInt();
            if (status != 0 || reply.readInt() != 1) {
                throw new IllegalStateException("GetCameraShareMemory status=" + status
                        + " or no DataBufferParcelable");
            }
            // Native Parcel::writeUniqueFileDescriptor writes a raw Binder FD here.
            ParcelFileDescriptor fd = reply.readFileDescriptor();
            int remaining = reply.dataAvail();
            if (fd == null || remaining != Integer.BYTES) {
                if (fd != null) {
                    fd.close();
                }
                throw new IllegalStateException("Unexpected file descriptor reply, bytes left="
                        + remaining);
            }
            int bytes = reply.readInt();
            System.out.println("parcel_bytes=" + bytes);
            if (bytes != BUFFER_BYTES) {
                fd.close();
                System.out.println("skipping buffer with a different frame layout");
                return null;
            }
            return fd;
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    static final class DmaMapping implements AutoCloseable {
        final ByteBuffer view;
        private final long address;

        // Android 14's JNI-style ByteBuffer constructor has no cleaner for external mappings.
        DmaMapping(ParcelFileDescriptor fd) throws Exception {
            Constructor<?> wrap = Class.forName("java.nio.DirectByteBuffer")
                    .getDeclaredConstructor(long.class, int.class);
            wrap.setAccessible(true);
            System.out.println("mapping the Binder descriptor directly read-only");
            address = Os.mmap(0, BUFFER_BYTES, OsConstants.PROT_READ, OsConstants.MAP_SHARED,
                    fd.getFileDescriptor(), 0);
            try {
                view = ((ByteBuffer) wrap.newInstance(address, BUFFER_BYTES))
                        .asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
            } catch (Throwable failure) {
                Os.munmap(address, BUFFER_BYTES);
                throw failure;
            }
        }

        @Override
        public void close() throws ErrnoException {
            Os.munmap(address, BUFFER_BYTES);
        }
    }

    static void validateRing(ByteBuffer ring) {
        if (ring.limit() != BUFFER_BYTES || ring.getInt(0) != 1 || ring.getInt(4) != SLOT_BYTES
                || ring.getInt(8) != SLOT_BYTES - TAG_OFFSET || ring.getInt(12) != SLOT_COUNT
                || ring.getInt(20) != RING_HEADER_BYTES) {
            throw new IllegalStateException("Unexpected DataBuffer layout");
        }
    }

    static final class Frame {
        final long sequence;
        final long time;
        final byte[] pixels;

        Frame(long sequence, long time, byte[] pixels) {
            this.sequence = sequence;
            this.time = time;
            this.pixels = pixels;
        }
    }

    static final class Reader {
        private final ByteBuffer view;
        private final int tag;
        private long sequence = -1;

        Reader(ByteBuffer view, int tag) {
            validateRing(view);
            this.view = view;
            this.tag = tag;
            scan(null);
        }

        void scan(TreeMap<Long, Frame> frames) {
            int latest = view.getInt(LATEST_SLOT_OFFSET);
            if (latest < 0 || latest >= SLOT_COUNT) return;
            // The producer can already be writing the slot immediately after latest.
            for (int step = 2; step <= SLOT_COUNT; ++step) {
                int at = RING_HEADER_BYTES + ((latest + step) % SLOT_COUNT) * SLOT_BYTES;
                if (view.getInt(LATEST_SLOT_OFFSET) != latest) return;
                long seq = view.getLong(at + FIELD_66_OFFSET);
                long raw = view.getLong(at + SOURCE_TIME_OFFSET);
                if (raw <= 0 || seq <= sequence || Byte.toUnsignedInt(view.get(at + TAG_OFFSET)) != tag) continue;
                if (frames == null) {
                    sequence = seq;
                    continue;
                }
                if (view.getInt(at + 18) != WIDTH || view.getInt(at + 22) != HEIGHT || view.getInt(at + 26) != 291) {
                    if (view.getInt(LATEST_SLOT_OFFSET) != latest) return;
                    throw new IllegalStateException("Unexpected pixel format in camera tag " + tag);
                }
                long exposure = Integer.toUnsignedLong(view.getInt(at + 30))
                        * Integer.toUnsignedLong(view.getInt(at + 58));
                if (exposure <= 0 || exposure > 1_000_000_000L) continue;
                byte[] pixels = new byte[PIXELS];
                ByteBuffer image = view.duplicate();
                image.position(at + SLOT_HEADER_BYTES);
                image.get(pixels);
                if (view.getInt(LATEST_SLOT_OFFSET) != latest
                        || view.getLong(at + FIELD_66_OFFSET) != seq
                        || view.getLong(at + SOURCE_TIME_OFFSET) != raw) return;
                sequence = seq;
                frames.put(seq, new Frame(seq, raw - exposure / 2, pixels));
                while (frames.size() > SLOT_COUNT) frames.pollFirstEntry();
            }
        }
    }
}
