// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** App-private copy of the optional Huawei optical hand tracker and its ABI. */
final class Cv10KitHands implements AutoCloseable {
    private static final String CONFIG = "hand-config.bin";
    private static final String CONFIG_HASH = "75de7b935b0ac46b9cd32542aaaf62df806ef129b3146356cce11617ae8bdec3";
    private static final String MODEL = "SDmmm1_fp16_480_640.om";
    private static final String SNPE_MODEL = "SDmmm1_fp16_480_640_htp.dlc";
    private static final String SNPE_MODEL_HASH = "13fcd86da14567e912908ca2ecc19c797d58e7a8258f2739aaea7861e56ba984";
    private static final long APK_LIMIT = 512L * 1024 * 1024;
    private static final String[][] ASSETS = {
        {"libc++_shared.so", "d5d0588bbc3c1c8f25b890ba6a97694dc8fe3d4dce7fbc5204107c1342034282"},
        {"libhiai_ir.so", "7210c9702755cc31f4c37b565915ba27838b7afbf2ea8c051a144bb45d50ba37"},
        {"libhiai.so", "5596e3b365a92bc0d837b33cb95a18a9487106b5056c784f77209e6917ab6d25"},
        {"libhcl.so", "0a1c66da42f48bbede3a5f63f4db5c89687dec9916199e088ef405fd77d1a5dc"},
        {"libhiai_hcl_model_runtime.so", "3adb6242e85ab575fe3bf91e0284b1f705af099e6963d8e64a2a015667cb8103"},
        {"libVR6Dof.so", "92020423ca33b2bf7aa147db64dfc0449aaac926d8273c6f7d595440fea49aee"},
        {"libctrl3dof.so", "3feb7d8be965952743d461ee249cc040e9fd30f8be6067cc07f3d4ca72f6b41f"},
        {MODEL, "46977ccfdc5ad935e30d42962b79cbd252b76bd3856dfd9c6151ff062f7f7aeb"},
    };

    private long session;
    private long leftImuTime, rightImuTime;
    private long lastRawFrameNumber = -1;
    private int monotonicFrameNumber;

    static File directory(Context context) { return new File(context.getFilesDir(), "cv10-6dof-hand-sdk"); }

    /**
     * Whether the official optical hand tracker can run.
     *
     * <p>The tracker needs the OEM HiAI runtime, the OEM hand module and the SNPE model. The
     * release build ships them inside the APK, so a fresh install is ready without importing
     * anything by hand. This check only reads: the files are verified and unpacked into the
     * app-private directory when the tracker is actually opened.
     */
    static boolean configured(Context context) {
        if (context == null || !new File(context.getApplicationInfo().nativeLibraryDir, "libhiai.so").isFile()) return false;
        return present(context, CONFIG) && present(context, SNPE_MODEL) && allPresent(context);
    }

    /** Whether one required file is already unpacked or is bundled inside the APK. */
    private static boolean present(Context context, String name) {
        File stored = new File(directory(context), name);
        if (stored.isFile()) return true;
        try (InputStream asset = Cv10KitAssets.open(context, name)) {
            return true;
        } catch (IOException missing) {
            return false;
        }
    }

    private static boolean allPresent(Context context) {
        for (String[] asset : ASSETS) {
            if (!present(context, asset[0])) return false;
        }
        return true;
    }

    static void importSdk(Context context, Uri source) throws IOException {
        File folder = directory(context);
        File stagedApk = File.createTempFile("cv10-hand-sdk-", ".apk", context.getCacheDir());
        try {
            try (InputStream input = context.getContentResolver().openInputStream(source);
                    FileOutputStream output = new FileOutputStream(stagedApk)) {
                if (input == null) throw new IOException("Cannot open the original Huawei APK.");
                byte[] buffer = new byte[65536];
                long total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > APK_LIMIT) throw new IOException("Huawei APK exceeds 512 MiB.");
                    output.write(buffer, 0, count);
                }
            }
            try (ZipFile apk = new ZipFile(stagedApk)) {
                for (String[] asset : ASSETS) {
                    String entry = (asset[0].equals(MODEL) ? "assets/" : "assets/arm64-v8a/") + asset[0];
                    ZipEntry file = apk.getEntry(entry);
                    if (file == null || file.isDirectory()) throw new IOException("Original APK is missing " + entry);
                    try (InputStream input = apk.getInputStream(file)) {
                        install(input, folder, asset[0], asset[1]);
                    }
                }
            }
        } finally {
            stagedApk.delete();
        }
    }

    static void importConfig(Context context, Uri source) throws IOException {
        File folder = directory(context);
        try (InputStream input = context.getContentResolver().openInputStream(source)) {
            if (input == null) throw new IOException("Cannot read the hand tracking configuration.");
            install(input, folder, CONFIG, CONFIG_HASH);
        }
    }

    private static synchronized void install(InputStream input, File folder, String name, String expected) throws IOException {
        if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Could not create the SDK directory.");
        File staged = File.createTempFile("cv10-import-", ".tmp", folder);
        try {
            MessageDigest sha = Cv10KitSlam.sha256();
            try (FileOutputStream output = new FileOutputStream(staged)) {
                if (!staged.setReadOnly()) throw new IOException("Could not mark " + name + " read-only.");
                Cv10KitSlam.updateDigest(input, output, sha);
                output.getFD().sync();
            }
            if (!expected.equalsIgnoreCase(Cv10KitSlam.hex(sha.digest()))) {
                throw new IOException("Unsupported Huawei data for " + name + ".");
            }
            if (!staged.renameTo(new File(folder, name))) throw new IOException("Could not store " + name + ".");
        } finally {
            staged.delete();
        }
    }

    private static void verify(File file, String expected) throws IOException {
        MessageDigest sha = Cv10KitSlam.sha256();
        try (FileInputStream input = new FileInputStream(file)) {
            Cv10KitSlam.updateDigest(input, null, sha);
        }
        if (!expected.equalsIgnoreCase(Cv10KitSlam.hex(sha.digest()))) {
            throw new IOException("Stored Huawei data failed verification for " + file.getName() + ".");
        }
    }

    private static synchronized File require(Context context, String name, String expected) throws IOException {
        File folder = directory(context);
        File stored = new File(folder, name);
        if (name.equals(SNPE_MODEL) && stored.isFile()) {
            try {
                verify(stored, expected);
                return stored;
            } catch (IOException previousModel) {
                // Upgrade the app-private DLC when the bundled model changes.
                // install() verifies its hash before atomically replacing it.
                try (InputStream input = Cv10KitAssets.open(context, name)) {
                    install(input, folder, name, expected);
                }
            }
        }
        if (!stored.isFile()) {
            try (InputStream input = Cv10KitAssets.open(context, name)) {
                install(input, folder, name, expected);
            }
        }
        verify(stored, expected);
        return stored;
    }

    static byte[] template(Context context) throws IOException {
        return Files.readAllBytes(require(context, CONFIG, CONFIG_HASH).toPath());
    }

    Cv10KitHands(Context context, byte[] parameters) throws IOException {
        if (!Process.is64Bit() || !Arrays.asList(Build.SUPPORTED_64_BIT_ABIS).contains("arm64-v8a")) {
            throw new IOException("An arm64-v8a process is required for Huawei hand tracking.");
        }
        File folder = directory(context);
        for (String[] asset : ASSETS) require(context, asset[0], asset[1]);
        File snpeModel = require(context, SNPE_MODEL, SNPE_MODEL_HASH);
        if (parameters.length != Cv10KitHandParameters.SIZE) throw new IOException("Hand configuration must be 7224 bytes.");
        try {
            System.loadLibrary("cv10-kit-slam");
            File compat = new File(context.getApplicationInfo().nativeLibraryDir, "libhiai.so");
            if (!compat.isFile()) throw new IOException("The SNPE HiAI compatibility library is missing from this build.");
            session = nativeOpen(folder.getAbsolutePath(), new File(folder, MODEL).getAbsolutePath(),
                    snpeModel.getAbsolutePath(), compat.getAbsolutePath(), parameters);
        } catch (UnsatisfiedLinkError failure) {
            throw new IOException(failure.getMessage(), failure);
        }
    }

    void push(Cv10KitReport.Hand hand, boolean right) throws IOException {
        // Locator head reports repeat the most recent ~100 Hz controller sample.
        // The OEM filter requires each side's timestamp to advance; duplicates
        // are rejected with ReceiveImu dt=0 and needlessly flood its input path.
        if (hand.deviceNs == (right ? rightImuTime : leftImuTime)) return;
        check("Hand IMU", nativeImu(session, right, hand.deviceNs, hand.ax, hand.ay, hand.az,
                hand.gx, hand.gy, hand.gz));
        if (right) rightImuTime = hand.deviceNs;
        else leftImuTime = hand.deviceNs;
    }

    boolean push(Cv10KitReport.StereoFrame image) throws IOException {
        Cv10KitReport.Frame frame = image.frame;
        int packNumber = nextFrameNumber(frame.frameNumber);
        int result = nativeStereo(session, frame.deviceNs, packNumber, frame.exposureUs,
                frame.frameMarker == 0, image.camera0, image.camera1, null);
        // The OEM module returns -1 for some alternating short-exposure frames.
        // Treat that as a dropped frame so one rejection does not tear down the tracker.
        if (result == 1 || result == -1 || result == -22) return false;
        check("Hand stereo", result);
        return true;
    }

    private int nextFrameNumber(long rawFrameNumber) {
        if (lastRawFrameNumber >= 0) {
            long delta = rawFrameNumber - lastRawFrameNumber;
            monotonicFrameNumber += (delta > 0 && delta <= 300) ? (int) delta : 1;
        } else {
            monotonicFrameNumber = 1;
        }
        lastRawFrameNumber = rawFrameNumber;
        return monotonicFrameNumber;
    }

    int poses(long deviceNs, byte[] out) { return nativePoses(session, deviceNs, out); }

    static String replay(Context context) throws IOException, InterruptedException {
        try (Cv10KitHands hands = new Cv10KitHands(context, template(context))) {
            for (long ns = 1_000_000_000L; ns < 1_176_000_000L; ns += 4_000_000L) {
                check("Left hand IMU", nativeImu(hands.session, false, ns, 0, 0, 9.8f, 0, 0, 0));
                check("Right hand IMU", nativeImu(hands.session, true, ns, 0, 0, 9.8f, 0, 0, 0));
            }
            byte[] blank = new byte[Cv10KitReport.CAMERA_WIDTH * Cv10KitReport.CAMERA_HEIGHT];
            long ns = 1_086_666_666L;
            for (int index = 1; index <= 2; index++, ns += 66_666_666L) {
                ByteBuffer head = ByteBuffer.allocate(Cv10KitReport.HeadPose.BYTES).order(ByteOrder.LITTLE_ENDIAN);
                head.putDouble(ns / 1e9).putInt(1).putInt(1).putFloat(0.125f).putFloat(1.25f).putFloat(-0.25f)
                        .putFloat(1).put(0x30, (byte) 1);
                check("Hand stereo", nativeStereo(hands.session, ns, index, 4000, true, blank, blank, head.array()));
            }
            byte[] out = new byte[2 * Cv10KitReport.HAND_POSE_BYTES];
            long deadline = System.nanoTime() + 1_000_000_000L;
            int status;
            do {
                Thread.sleep(25);
                status = hands.poses(ns - 66_666_666L, out);
            } while (status == -1 && System.nanoTime() < deadline);
            ByteBuffer states = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
            return "Sent 88 hand IMU records and two blank stereo frames.\nHand pose query " + status
                    + (status == 0 ? " · left state " + states.getInt(4) + " · right state "
                    + states.getInt(Cv10KitReport.HAND_POSE_BYTES + 4) : "");
        }
    }

    private static void check(String operation, int result) throws IOException {
        if (result != 0) throw new IOException(operation + " returned " + result);
    }

    @Override
    public void close() throws IOException {
        long handle = session;
        session = 0;
        if (handle != 0) check("Hand tracking stop/deinit", nativeClose(handle));
    }

    private static native long nativeOpen(String directory, String model, String snpeModel, String compatLibrary,
            byte[] parameters) throws IOException;
    private static native int nativeImu(long session, boolean right, long ns, float ax, float ay, float az,
            float gx, float gy, float gz);
    private static native int nativeStereo(long session, long ns, int frame, int exposureUs, boolean aFrame,
            byte[] left, byte[] right, byte[] suppliedPose);
    private static native int nativePoses(long session, long deviceNs, byte[] out);
    private static native int nativeClose(long session);
}
