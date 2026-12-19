// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

/**
 * Raw CV10 locator UVC transport.
 *
 * <p>This class deliberately contains no visual estimator. It only assembles the locator's
 * timestamped stereo payloads and hands each complete frame to the official Huawei SLAM and
 * HandSDK sessions. Tracking decisions stay inside the extracted vendor modules.</p>
 */
final class Cv10KitStereoSource {
    private static final String TAG = "Cv10KitStereo";
    private static final int CONTROL_INTERFACE = 0;
    private static final int STREAM_INTERFACE = 1;
    private static final int VIDEO_ENDPOINT = 0x81;
    private static final int PROBE = 0x0100;
    private static final int COMMIT = 0x0200;
    private static final int IN_REQUEST = 0xa1;
    private static final int OUT_REQUEST = 0x21;
    private static final int SET_INTERFACE_REQUEST_TYPE = 0x01;
    private static final int SET_INTERFACE_REQUEST = 0x0b;
    private static final int GET_CURRENT = 0x81;
    private static final int GET_DEFAULT = 0x87;
    private static final int SET_CURRENT = 0x01;
    private static final int CONTROL_BYTES = 34;
    private static final int CONTROL_TIMEOUT_MS = 1000;
    // Par-CG012 UVC frame descriptor is 45 Hz (222,222 x 100 ns): 15 fps long-exposure
    // SLAM frames (marker 0) + 30 fps short-exposure controller frames (marker 1).
    // Requesting 666,666 (15 Hz) causes OV580 firmware to echo 666,667 in PROBE
    // while outputting 0 bulk video packets on endpoint 0x81.
    private static final int FRAME_INTERVAL_100_NS = 222_222;
    private static final long STALL_CLEAR_HALT_NS = TimeUnit.MILLISECONDS.toNanos(1200);
    private static final long STALL_RESET_NS = TimeUnit.MILLISECONDS.toNanos(3000);
    private static final java.util.concurrent.atomic.AtomicInteger CONSECUTIVE_USB_RESETS =
            new java.util.concurrent.atomic.AtomicInteger();

    private Cv10KitStereoSource() {}

    static void stream(UsbManager usb, UsbDevice device, Consumer<byte[]> sink, LongPredicate validClock)
            throws IOException {
        if (sink == null) throw new IOException("Missing CV10 stereo frame sink.");

        // Keep USB reads independent from vendor SDK processing. If the official modules briefly
        // fall behind, drop the oldest frame instead of building a stale image/IMU queue.
        ArrayBlockingQueue<byte[]> spare = new ArrayBlockingQueue<>(3);
        ArrayBlockingQueue<byte[]> pending = new ArrayBlockingQueue<>(2);
        for (int i = 0; i < 3; i++) spare.add(new byte[FrameAssembler.FRAME_BYTES]);

        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread processor = new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                byte[] frame;
                try {
                    frame = pending.poll(100, TimeUnit.MILLISECONDS);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (frame == null) continue;
                try {
                    sink.accept(frame);
                } catch (RuntimeException | LinkageError error) {
                    failure.compareAndSet(null, error);
                    return;
                } finally {
                    spare.offer(frame);
                }
            }
        }, "CV10 official frame dispatch");
        processor.start();

        long[] counters = {0, 0, System.nanoTime() + TimeUnit.SECONDS.toNanos(2)};
        try {
            capture(usb, device, 0, frame -> {
                Throwable processingFailure = failure.get();
                if (processingFailure != null) {
                    throw new IllegalStateException("Official SDK frame dispatch failed", processingFailure);
                }
                counters[0]++;
                byte[] copy = spare.poll();
                if (copy == null) {
                    copy = pending.poll();
                    counters[1]++;
                }
                if (copy != null) {
                    System.arraycopy(frame, 0, copy, 0, frame.length);
                    if (!pending.offer(copy)) spare.offer(copy);
                }
                long now = System.nanoTime();
                if (now >= counters[2]) {
                    Log.i(TAG, "received=" + counters[0] + " replaced=" + counters[1]
                            + " queued=" + pending.size());
                    counters[2] = now + TimeUnit.SECONDS.toNanos(2);
                }
            }, validClock);
        } finally {
            running.set(false);
            processor.interrupt();
            try {
                processor.join(1000);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
        Throwable processingFailure = failure.get();
        if (processingFailure != null) {
            throw new IOException("Official SDK frame dispatch failed", processingFailure);
        }
    }

    private static void capture(UsbManager usb, UsbDevice device, int seconds, Consumer<byte[]> sink,
            LongPredicate validClock) throws IOException {
        UsbInterface control = null;
        UsbInterface stream = null;
        UsbEndpoint video = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface candidate = device.getInterface(i);
            if (candidate.getId() == CONTROL_INTERFACE && candidate.getAlternateSetting() == 0
                    && candidate.getInterfaceClass() == UsbConstants.USB_CLASS_VIDEO
                    && candidate.getInterfaceSubclass() == 1) {
                control = candidate;
                continue;
            }
            if (candidate.getId() != STREAM_INTERFACE || candidate.getAlternateSetting() != 0
                    || candidate.getInterfaceClass() != UsbConstants.USB_CLASS_VIDEO
                    || candidate.getInterfaceSubclass() != 2) {
                continue;
            }
            for (int j = 0; j < candidate.getEndpointCount(); j++) {
                UsbEndpoint endpoint = candidate.getEndpoint(j);
                if (endpoint.getAddress() == VIDEO_ENDPOINT
                        && endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    stream = candidate;
                    video = endpoint;
                    break;
                }
            }
        }
        if (stream == null || video == null) {
            throw new IOException("CV10 locator stream interface 1 / Bulk IN 0x81 is unavailable.");
        }

        UsbDeviceConnection connection = usb.openDevice(device);
        if (connection == null) throw new IOException("Cannot open the authorized CV10 locator.");
        boolean resetTriggered = false;
        try {
            logVideoDescriptors(connection.getRawDescriptors());
            boolean controlClaimed = control != null && connection.claimInterface(control, true);
            if (control != null && !controlClaimed) {
                Log.w(TAG, "Could not detach UVC control interface 0; continuing with stream interface 1.");
            }
            try {
                if (!connection.claimInterface(stream, true)) {
                    throw new IOException("Cannot claim the CV10 UVC stream interface.");
                }
                try {
                    clearBulkEndpointHalt(connection);
                    int payloadSize = negotiate(connection);
                    resetTriggered = readFrames(connection, video, payloadSize, seconds, sink, validClock);
                } finally {
                    connection.releaseInterface(stream);
                }
            } finally {
                if (controlClaimed) connection.releaseInterface(control);
            }
        } finally {
            connection.close();
        }
        if (resetTriggered) {
            throw new IOException("CV10 UVC bulk endpoint stalled (0 chunks); reset locator USB port.");
        }
    }

    private static void resetStreamInterface(UsbDeviceConnection connection) {
        connection.controlTransfer(SET_INTERFACE_REQUEST_TYPE, SET_INTERFACE_REQUEST, 0,
                STREAM_INTERFACE, null, 0, CONTROL_TIMEOUT_MS);
    }

    private static void clearBulkEndpointHalt(UsbDeviceConnection connection) {
        Cv10KitHid.clearHalt(connection, VIDEO_ENDPOINT);
        Cv10KitSlam.usbClearHalt(connection.getFileDescriptor(), VIDEO_ENDPOINT);
    }

    private static void resetStreamEndpoint(UsbDeviceConnection connection) {
        resetStreamInterface(connection);
        clearBulkEndpointHalt(connection);
    }

    private static void logVideoDescriptors(byte[] raw) {
        if (raw == null || raw.length < 18) return;
        StringBuilder intervals = new StringBuilder();
        int p = 0;
        while (p + 2 <= raw.length) {
            int len = Byte.toUnsignedInt(raw[p]);
            if (len < 2 || p + len > raw.length) break;
            int type = Byte.toUnsignedInt(raw[p + 1]);
            // CS_INTERFACE (0x24), VS_FRAME_UNCOMPRESSED (0x05) or VS_FRAME_FRAME_BASED (0x11)
            if (type == 0x24 && len >= 30 && (raw[p + 2] == 0x05 || raw[p + 2] == 0x11)) {
                ByteBuffer buf = ByteBuffer.wrap(raw, p, len).order(ByteOrder.LITTLE_ENDIAN);
                int w = Short.toUnsignedInt(buf.getShort(p + 5));
                int h = Short.toUnsignedInt(buf.getShort(p + 7));
                int defInterval = buf.getInt(p + 21);
                int stepCount = Byte.toUnsignedInt(raw[p + 25]);
                intervals.append(w).append('x').append(h).append("@def=").append(defInterval).append('[');
                int count = stepCount == 0 ? Math.min(3, (len - 26) / 4) : Math.min(stepCount, (len - 26) / 4);
                for (int k = 0; k < count; k++) {
                    if (k > 0) intervals.append(',');
                    intervals.append(buf.getInt(p + 26 + k * 4));
                }
                intervals.append("] ");
            }
            p += len;
        }
        if (intervals.length() > 0) {
            Log.i(TAG, "UVC frame descriptors: " + intervals.toString().trim());
        }
    }

    private static int negotiate(UsbDeviceConnection connection) throws IOException {
        byte[] probe = new byte[CONTROL_BYTES];
        int defLen = transfer(connection, IN_REQUEST, GET_DEFAULT, PROBE, probe);
        if (defLen != probe.length && transfer(connection, IN_REQUEST, GET_CURRENT, PROBE, probe) != probe.length) {
            probe = new byte[CONTROL_BYTES];
        }
        ByteBuffer fields = ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN);
        int defaultInterval = fields.getInt(4);
        fields.putShort(0, (short) (fields.getShort(0) | 1));
        probe[2] = 1;
        probe[3] = 1;
        fields.putInt(4, FRAME_INTERVAL_100_NS);
        requireFullTransfer(connection, OUT_REQUEST, SET_CURRENT, PROBE, probe);
        requireFullTransfer(connection, IN_REQUEST, GET_CURRENT, PROBE, probe);

        int payloadSize = fields.getInt(22);
        Log.i(TAG, "negotiated defaultInterval=" + defaultInterval + " interval=" + fields.getInt(4)
                + " payloadSize=" + payloadSize + " frameBytes=" + fields.getInt(18));
        if (probe[2] != 1 || probe[3] != 1 || fields.getInt(18) != FrameAssembler.FRAME_BYTES
                || payloadSize < 3 || payloadSize > 1024 * 1024) {
            throw new IOException("The CV10 locator returned an unsupported UVC frame format.");
        }
        requireFullTransfer(connection, OUT_REQUEST, SET_CURRENT, COMMIT, probe);
        return payloadSize;
    }

    private static int transfer(UsbDeviceConnection connection, int type, int request, int selector,
            byte[] data) {
        return connection.controlTransfer(type, request, selector, STREAM_INTERFACE,
                data, data.length, CONTROL_TIMEOUT_MS);
    }

    private static void requireFullTransfer(UsbDeviceConnection connection, int type, int request,
            int selector, byte[] data) throws IOException {
        int bytes = transfer(connection, type, request, selector, data);
        if (bytes != data.length) {
            throw new IOException(String.format(java.util.Locale.ROOT,
                    "CV10 UVC control %02x/%04x returned %d bytes.", request, selector, bytes));
        }
    }

    private static boolean readFrames(UsbDeviceConnection connection, UsbEndpoint endpoint, int payloadSize,
            int seconds, Consumer<byte[]> sink, LongPredicate validClock) throws IOException {
        byte[] payload = new byte[payloadSize];
        FrameAssembler frames = new FrameAssembler(sink, validClock);
        long startNs = System.nanoTime();
        long deadline = seconds == 0 ? Long.MAX_VALUE
                : startNs + TimeUnit.SECONDS.toNanos(seconds);
        long nextLog = startNs + TimeUnit.SECONDS.toNanos(2);
        long lastChunkNs = startNs;
        boolean clearHaltRetried = false;
        long chunks = 0, bytesRead = 0, bulkErrors = 0;
        // Keep 16 async Bulk IN URBs queued in kernel xHCI (matching libuvc) so the
        // OV580 FIFO never overflows between Java reads (~0% frame drops instead of ~70%).
        long ring = Cv10KitSlam.usbBulkRingOpen(connection.getFileDescriptor(), VIDEO_ENDPOINT, payloadSize, 16);
        try {
            while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
                int bytes = ring != 0
                        ? Cv10KitSlam.usbBulkRingRead(ring, payload, 200)
                        : connection.bulkTransfer(endpoint, payload, payload.length, 200);
                long now = System.nanoTime();
                if (bytes < 0) {
                    bulkErrors++;
                    long quietNs = now - lastChunkNs;
                    if (!clearHaltRetried && quietNs >= STALL_CLEAR_HALT_NS) {
                        clearHaltRetried = true;
                        Log.w(TAG, "UVC bulk IN 0x81 silent for "
                                + TimeUnit.NANOSECONDS.toMillis(quietNs)
                                + " ms; clearing endpoint halt and recommitting stream.");
                        if (ring != 0) {
                            Cv10KitSlam.usbBulkRingClose(ring);
                            ring = 0;
                        }
                        clearBulkEndpointHalt(connection);
                        negotiate(connection);
                        ring = Cv10KitSlam.usbBulkRingOpen(
                                connection.getFileDescriptor(), VIDEO_ENDPOINT, payloadSize, 16);
                    } else if (quietNs >= STALL_RESET_NS) {
                        if (ring != 0) {
                            Cv10KitSlam.usbBulkRingClose(ring);
                            ring = 0;
                        }
                        int resets = CONSECUTIVE_USB_RESETS.incrementAndGet();
                        if (resets <= 2) {
                            int rc = Cv10KitSlam.usbReset(connection.getFileDescriptor());
                            Log.w(TAG, "UVC bulk IN 0x81 stalled for "
                                    + TimeUnit.NANOSECONDS.toMillis(quietNs)
                                    + " ms; USBDEVFS_RESET #" + resets + " rc=" + rc);
                        } else {
                            Log.w(TAG, "UVC bulk IN 0x81 stalled for "
                                    + TimeUnit.NANOSECONDS.toMillis(quietNs)
                                    + " ms; skipping USBDEVFS_RESET after " + (resets - 1) + " resets.");
                        }
                        return true;
                    }
                } else {
                    chunks++;
                    bytesRead += bytes;
                    if (bytes > 0) {
                        lastChunkNs = now;
                        clearHaltRetried = false;
                        CONSECUTIVE_USB_RESETS.set(0);
                    }
                    frames.accept(payload, bytes);
                }
                if (now >= nextLog) {
                    nextLog = now + TimeUnit.SECONDS.toNanos(2);
                    Log.i(TAG, "usb payloadSize=" + payloadSize + " chunks=" + chunks + " bytes=" + bytesRead
                            + " errors=" + bulkErrors
                            + " payloads=" + frames.payloads + " complete=" + frames.completed
                            + " drop(corrupt=" + frames.droppedCorrupt + ",order=" + frames.droppedOrder
                            + ",exp=" + frames.droppedExposure + ",phase=" + frames.droppedPhase
                            + ",clock=" + frames.droppedClock + ",size=" + frames.droppedSize + ")"
                            + " hdr(bad=" + frames.badHeader + ",err=" + frames.errorFlag
                            + ",eof=" + frames.eofPayloads + ",fid=" + frames.fidChanges
                            + ",avgFilled=" + (frames.sizeDrops == 0 ? 0 : frames.sizeDropFilled / frames.sizeDrops) + ")");
                    chunks = 0;
                    bytesRead = 0;
                    bulkErrors = 0;
                }
            }
            return false;
        } finally {
            if (ring != 0) Cv10KitSlam.usbBulkRingClose(ring);
        }
    }

    private static final class FrameAssembler {
        static final int FRAME_BYTES = Cv10KitReport.FRAME_WIDTH * (Cv10KitReport.CAMERA_HEIGHT + 1);
        private static final int TRAILER = Cv10KitReport.FRAME_WIDTH * Cv10KitReport.CAMERA_HEIGHT;
        private static final int FID = 0x01;
        private static final int EOF = 0x02;
        private static final int PTS = 0x04;
        private static final int SCR = 0x08;
        private static final int ERROR = 0x40;

        private final byte[] frame = new byte[FRAME_BYTES];
        private final ByteBuffer metadata = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        private final Consumer<byte[]> sink;
        private final LongPredicate validClock;
        private int frameId = -1;
        private int filled;
        private boolean corrupt;
        private long lastTimestamp;
        int payloads, completed, droppedCorrupt, droppedOrder, droppedExposure, droppedPhase, droppedClock,
                droppedSize;
        int badHeader, errorFlag, eofPayloads, fidChanges;
        long sizeDropFilled, sizeDrops;

        FrameAssembler(Consumer<byte[]> sink, LongPredicate validClock) {
            this.sink = sink;
            this.validClock = validClock;
        }

        void accept(byte[] payload, int bytes) {
            payloads++;
            if (bytes < 2) {
                if (bytes > 0) corrupt = true;
                return;
            }
            int header = Byte.toUnsignedInt(payload[0]);
            int flags = Byte.toUnsignedInt(payload[1]);
            int required = 2 + ((flags & PTS) != 0 ? 4 : 0) + ((flags & SCR) != 0 ? 6 : 0);
            if (header < required || header > bytes) {
                badHeader++;
                corrupt = true;
                return;
            }
            int id = flags & FID;
            if (frameId != id) {
                fidChanges++;
                complete();
                frameId = id;
            }
            if ((flags & ERROR) != 0) errorFlag++;
            if ((flags & ERROR) != 0 || bytes - header > frame.length - filled) {
                corrupt = true;
            } else if (!corrupt) {
                System.arraycopy(payload, header, frame, filled, bytes - header);
                filled += bytes - header;
            }
            if ((flags & EOF) != 0) {
                eofPayloads++;
                complete();
            }
        }

        private void complete() {
            if (corrupt) {
                droppedCorrupt++;
            } else if (filled != frame.length) {
                droppedSize++;
                sizeDropFilled += filled;
                sizeDrops++;
            } else {
                completed++;
                long timestamp = metadata.getLong(TRAILER);
                int exposure = Short.toUnsignedInt(metadata.getShort(TRAILER + 0x16));
                int phase = Byte.toUnsignedInt(frame[TRAILER + 0x1c]);
                if (!(timestamp > lastTimestamp)) {
                    droppedOrder++;
                } else if (exposure == 0) {
                    droppedExposure++;
                } else if (phase > 1) {
                    droppedPhase++;
                } else if (!validClock.test(timestamp)) {
                    droppedClock++;
                } else {
                    lastTimestamp = timestamp;
                    sink.accept(frame);
                }
            }
            frameId = -1;
            filled = 0;
            corrupt = false;
        }
    }
}
