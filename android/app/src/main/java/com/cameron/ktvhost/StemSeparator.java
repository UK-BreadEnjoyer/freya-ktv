package com.cameron.ktvhost;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.util.Base64;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * AI vocal separation for local songs only, using UVR MDX-Net
 * (Kim Vocal 2, fp16 ONNX, MIT-tagged release by Kimberley Jensen /
 * Ultimate Vocal Remover). The 33 MB model is downloaded once on
 * Cameron's tap, checksum-verified, then works offline. Separation
 * runs chunked on-device; vocal + instrumental stems are cached as
 * WAV files per song so it only runs once. Streamed songs (YouTube)
 * never reach this code - there is no audio access to them.
 */
final class StemSeparator {
    interface Progress {
        void onProgress(String kind, String songId, int percent, String state);
    }

    static final String MODEL_URL =
            "https://huggingface.co/uddompang/kamvox-voice-separator/resolve/main/kim-vocal-2.fp16.onnx";
    static final long MODEL_BYTES = 33391006L;
    static final String MODEL_SHA256 =
            "e421ee5c61e77b030c27da6f2afffce4549a4cd5b5b80fd992ed4de60635acc4";
    static final int MODEL_MB = 33;

    private static final int SR = 44100;
    private static final int N_FFT = 7680;
    private static final int HOP = 1024;
    private static final int DIM_F = 3072;
    private static final int DIM_T = 256;
    private static final int CHUNK = HOP * (DIM_T - 1);      // 261120
    private static final int TRIM = N_FFT / 2;               // 3840
    private static final int GEN = CHUNK - 2 * TRIM;         // 253440
    private static final float COMPENSATE = 1.009f;

    private final Context ctx;
    private final Progress progress;
    volatile String modelState = "missing";   // missing|downloading|ready|error:..
    volatile int modelPercent = 0;
    volatile String busySongId = null;
    volatile int busyPercent = 0;
    volatile String lastError = null;
    private File uploadFile;
    private OutputStream uploadOut;

    StemSeparator(Context ctx, Progress progress) {
        this.ctx = ctx.getApplicationContext();
        this.progress = progress;
        if (modelFile().exists() && modelFile().length() == MODEL_BYTES) {
            modelState = "ready";
            modelPercent = 100;
        }
    }

    private File modelFile() {
        return new File(new File(ctx.getFilesDir(), "models"),
                "kim-vocal-2.fp16.onnx");
    }

    File stemFile(String songId, String which) {
        return new File(new File(ctx.getFilesDir(), "stems"),
                sanitize(songId) + "-" + which + ".wav");
    }

    static String sanitize(String id) {
        return id == null ? "song" : id.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    String modelStatus() {
        if ("downloading".equals(modelState)) {
            return "downloading:" + modelPercent;
        }
        return modelState;
    }

    /**
     * Cap the stem cache: delete oldest stem pairs (LRU by file
     * mtime) until under capBytes, never touching keepKeys
     * (playing/queued songs) or the song being separated.
     */
    void prune(String keepCsv, long capBytes) {
        new Thread(() -> {
            try {
                File dir = new File(ctx.getFilesDir(), "stems");
                File[] files = dir.listFiles();
                if (files == null) return;
                Set<String> keep = new HashSet<>();
                if (keepCsv != null) {
                    for (String k : keepCsv.split(",")) {
                        if (!k.trim().isEmpty()) keep.add(sanitize(k.trim()));
                    }
                }
                if (busySongId != null) keep.add(sanitize(busySongId));
                Map<String, long[]> pairs = new HashMap<>(); // key -> {bytes,lastUsed}
                for (File f : files) {
                    String name = f.getName();
                    String key = name.replaceAll("-(vocal|inst)\\.wav$", "");
                    if (key.equals(name)) continue;
                    long[] e = pairs.getOrDefault(key, new long[]{0, 0});
                    e[0] += f.length();
                    e[1] = Math.max(e[1], f.lastModified());
                    pairs.put(key, e);
                }
                long total = 0;
                for (long[] e : pairs.values()) total += e[0];
                List<Map.Entry<String, long[]>> sorted =
                        new ArrayList<>(pairs.entrySet());
                sorted.sort((a, b) -> Long.compare(a.getValue()[1], b.getValue()[1]));
                for (Map.Entry<String, long[]> e : sorted) {
                    if (total <= capBytes) break;
                    if (keep.contains(e.getKey())) continue;
                    stemFile(e.getKey(), "vocal").delete();
                    stemFile(e.getKey(), "inst").delete();
                    total -= e.getValue()[0];
                }
            } catch (Exception ignored) { }
        }, "ktv-stem-prune").start();
    }

    /** Mark stems recently used so LRU keeps favourites. */
    void touch(String songId) {
        long now = System.currentTimeMillis();
        stemFile(songId, "vocal").setLastModified(now);
        stemFile(songId, "inst").setLastModified(now);
    }

    String stemStatus(String songId) {
        if (songId != null && songId.equals(busySongId)) {
            return "processing:" + busyPercent;
        }
        if (stemFile(songId, "vocal").exists()
                && stemFile(songId, "inst").exists()) {
            return "ready";
        }
        if (lastError != null && songId != null
                && lastError.startsWith(sanitize(songId) + ":")) {
            return "error:" + lastError.substring(sanitize(songId).length() + 1);
        }
        return "none";
    }

    synchronized void downloadModel() {
        if ("ready".equals(modelState) || "downloading".equals(modelState)) {
            return;
        }
        modelState = "downloading";
        modelPercent = 0;
        new Thread(() -> {
            File tmp = new File(modelFile().getParentFile(), "model.tmp");
            try {
                modelFile().getParentFile().mkdirs();
                HttpURLConnection conn = (HttpURLConnection)
                        new URL(MODEL_URL).openConnection();
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                conn.setInstanceFollowRedirects(true);
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new BufferedOutputStream(
                             new FileOutputStream(tmp))) {
                    byte[] buf = new byte[65536];
                    long done = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        done += n;
                        int pct = (int) Math.min(99, done * 100 / MODEL_BYTES);
                        if (pct != modelPercent) {
                            modelPercent = pct;
                            progress.onProgress("model", "", pct, "downloading");
                        }
                    }
                }
                if (tmp.length() != MODEL_BYTES
                        || !MODEL_SHA256.equals(sha256(tmp))) {
                    tmp.delete();
                    throw new IOException("model checksum mismatch");
                }
                if (!tmp.renameTo(modelFile())) {
                    throw new IOException("could not save model");
                }
                modelState = "ready";
                modelPercent = 100;
                progress.onProgress("model", "", 100, "ready");
            } catch (Exception e) {
                tmp.delete();
                modelState = "error:" + friendly(e);
                progress.onProgress("model", "", 0, modelState);
            }
        }, "ktv-model-download").start();
    }

    // ---- song bytes arrive from JS in base64 chunks (imported songs) ----
    synchronized void uploadBegin(String songId) throws IOException {
        uploadClose();
        File dir = new File(ctx.getCacheDir(), "stem-src");
        dir.mkdirs();
        uploadFile = new File(dir, sanitize(songId) + ".src");
        uploadOut = new BufferedOutputStream(new FileOutputStream(uploadFile));
    }

    synchronized void uploadChunk(String base64) throws IOException {
        if (uploadOut == null) {
            throw new IOException("upload not started");
        }
        uploadOut.write(Base64.decode(base64, Base64.DEFAULT));
    }

    private synchronized void uploadClose() throws IOException {
        if (uploadOut != null) {
            uploadOut.close();
            uploadOut = null;
        }
    }

    /** Separate the just-uploaded song file. */
    void separateUploaded(String songId) {
        try {
            uploadClose();
        } catch (IOException ignored) { }
        File src = uploadFile;
        start(songId, () -> new FileInputStream(src), src);
    }

    /** Separate a watched-folder song straight from its document URI. */
    void separateDoc(String songId, String docUri) {
        Uri uri = Uri.parse(docUri);
        start(songId, () -> ctx.getContentResolver().openInputStream(uri), null);
    }

    private interface SourceOpener {
        InputStream open() throws Exception;
    }

    private synchronized void start(String songId, SourceOpener opener,
                                    File tempSrc) {
        if (busySongId != null) {
            return;
        }
        if (!"ready".equals(modelState)) {
            lastError = sanitize(songId) + ":AI model not downloaded yet";
            progress.onProgress("stem", songId, 0, "error");
            return;
        }
        busySongId = songId;
        busyPercent = 0;
        lastError = null;
        new Thread(() -> {
            File srcFile = tempSrc;
            try {
                if (srcFile == null) {
                    File dir = new File(ctx.getCacheDir(), "stem-src");
                    dir.mkdirs();
                    srcFile = new File(dir, sanitize(songId) + ".src");
                    try (InputStream in = opener.open();
                         OutputStream out = new BufferedOutputStream(
                                 new FileOutputStream(srcFile))) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                        }
                    }
                }
                progress.onProgress("stem", songId, 1, "processing");
                float[][] mix = decodeTo44100Stereo(srcFile);
                separate(songId, mix);
                touch(songId);
                progress.onProgress("stem", songId, 100, "ready");
            } catch (Exception e) {
                lastError = sanitize(songId) + ":" + friendly(e);
                stemFile(songId, "vocal").delete();
                stemFile(songId, "inst").delete();
                progress.onProgress("stem", songId, 0, "error");
            } finally {
                if (srcFile != null) {
                    srcFile.delete();
                }
                busySongId = null;
                busyPercent = 0;
            }
        }, "ktv-stem-separate").start();
    }

    private void separate(String songId, float[][] mix) throws Exception {
        int total = mix[0].length;
        if (total < SR) {
            throw new IOException("song too short");
        }
        int paddedLen = TRIM + total + GEN;
        float[][] padded = new float[2][paddedLen];
        for (int ch = 0; ch < 2; ch++) {
            System.arraycopy(mix[ch], 0, padded[ch], TRIM, total);
        }
        float[] window = new float[N_FFT];
        for (int i = 0; i < N_FFT; i++) {
            window[i] = (float) (0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / N_FFT));
        }
        File vocalFile = stemFile(songId, "vocal");
        File instFile = stemFile(songId, "inst");
        vocalFile.getParentFile().mkdirs();
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        OrtSession session = null;
        try {
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setIntraOpNumThreads(
                    Math.min(4, Runtime.getRuntime().availableProcessors()));
            try {
                opts.addNnapi();
            } catch (Throwable ignored) {
                // CPU provider still runs the model.
            }
            session = env.createSession(modelFile().getAbsolutePath(), opts);
            String inputName = session.getInputNames().iterator().next();
            Fft7680 fft = new Fft7680();
            float[] spec = new float[4 * DIM_F * DIM_T];
            float[] frameRe = new float[N_FFT];
            float[] frameIm = new float[N_FFT];
            try (WavWriter vocalOut = new WavWriter(vocalFile);
                 WavWriter instOut = new WavWriter(instFile)) {
                int chunks = (int) Math.ceil((double) total / GEN);
                int written = 0;
                for (int c = 0; c < chunks; c++) {
                    int start = c * GEN;
                    // STFT of this chunk (reflect-padded at the edges via
                    // the zero pad already in `padded`).
                    for (int ch = 0; ch < 2; ch++) {
                        for (int f = 0; f < DIM_T; f++) {
                            int base = start + f * HOP;
                            for (int i = 0; i < N_FFT; i++) {
                                int idx = base + i;
                                float v = idx < paddedLen
                                        ? padded[ch][idx] : 0f;
                                frameRe[i] = v * window[i];
                                frameIm[i] = 0f;
                            }
                            fft.transform(frameRe, frameIm, false);
                            int plane = ch * 2;
                            for (int b = 0; b < DIM_F; b++) {
                                spec[(plane * DIM_F + b) * DIM_T + f] = frameRe[b];
                                spec[((plane + 1) * DIM_F + b) * DIM_T + f] = frameIm[b];
                            }
                        }
                    }
                    float[] vocalSpec;
                    try (OnnxTensor tensor = OnnxTensor.createTensor(env,
                            FloatBufferWrap.wrap(spec),
                            new long[]{1, 4, DIM_F, DIM_T});
                         OrtSession.Result result = session.run(
                                 java.util.Collections.singletonMap(
                                         inputName, tensor))) {
                        vocalSpec = flatten(result);
                    }
                    // ISTFT vocal chunk, keep the middle GEN samples.
                    float[][] vocalChunk = istft(vocalSpec, fft, window);
                    int take = Math.min(GEN, total - written);
                    for (int ch = 0; ch < 2; ch++) {
                        for (int i = 0; i < take; i++) {
                            vocalChunk[ch][TRIM + i] *= COMPENSATE;
                        }
                    }
                    vocalOut.write(vocalChunk, TRIM, take);
                    float[][] instChunk = new float[2][take];
                    for (int ch = 0; ch < 2; ch++) {
                        for (int i = 0; i < take; i++) {
                            instChunk[ch][i] = mix[ch][written + i]
                                    - vocalChunk[ch][TRIM + i];
                        }
                    }
                    instOut.write(instChunk, 0, take);
                    written += take;
                    int pct = 2 + (int) (96.0 * (c + 1) / chunks);
                    if (pct != busyPercent) {
                        busyPercent = pct;
                        progress.onProgress("stem", songId, pct, "processing");
                    }
                }
            }
        } finally {
            if (session != null) {
                session.close();
            }
        }
    }

    private static float[] flatten(OrtSession.Result result) throws Exception {
        float[][][][] out = (float[][][][]) result.get(0).getValue();
        float[] flat = new float[4 * DIM_F * DIM_T];
        for (int p = 0; p < 4; p++) {
            for (int b = 0; b < DIM_F; b++) {
                System.arraycopy(out[0][p][b], 0, flat,
                        (p * DIM_F + b) * DIM_T, DIM_T);
            }
        }
        return flat;
    }

    private float[][] istft(float[] spec, Fft7680 fft, float[] window) {
        float[][] out = new float[2][CHUNK + 2 * TRIM];
        float[] env = new float[CHUNK + 2 * TRIM];
        float[] frameRe = new float[N_FFT];
        float[] frameIm = new float[N_FFT];
        for (int ch = 0; ch < 2; ch++) {
            java.util.Arrays.fill(env, 0f);
            for (int f = 0; f < DIM_T; f++) {
                java.util.Arrays.fill(frameRe, 0f);
                java.util.Arrays.fill(frameIm, 0f);
                int plane = ch * 2;
                for (int b = 0; b < DIM_F; b++) {
                    frameRe[b] = spec[(plane * DIM_F + b) * DIM_T + f];
                    frameIm[b] = spec[((plane + 1) * DIM_F + b) * DIM_T + f];
                }
                for (int b = 1; b < N_FFT / 2; b++) {
                    frameRe[N_FFT - b] = frameRe[b];
                    frameIm[N_FFT - b] = -frameIm[b];
                }
                fft.transform(frameRe, frameIm, true);
                int base = f * HOP;
                for (int i = 0; i < N_FFT; i++) {
                    out[ch][base + i] += frameRe[i] * window[i];
                    env[base + i] += window[i] * window[i];
                }
            }
            for (int i = 0; i < out[ch].length; i++) {
                if (env[i] > 1e-8f) {
                    out[ch][i] /= env[i];
                }
            }
        }
        float[][] trimmed = new float[2][CHUNK];
        for (int ch = 0; ch < 2; ch++) {
            System.arraycopy(out[ch], TRIM, trimmed[ch], 0, CHUNK);
        }
        return trimmed;
    }

    /** Decode any audio/video file to stereo float PCM at 44.1 kHz. */
    private float[][] decodeTo44100Stereo(File src) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(src.getAbsolutePath());
        int track = -1;
        MediaFormat format = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat f = extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                track = i;
                format = f;
                break;
            }
        }
        if (track < 0) {
            extractor.release();
            throw new IOException("no audio track found");
        }
        extractor.selectTrack(track);
        String mime = format.getString(MediaFormat.KEY_MIME);
        int srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        MediaCodec codec = MediaCodec.createDecoderByType(mime);
        codec.configure(format, null, null, 0);
        codec.start();
        List<float[]> blocks = new ArrayList<>();
        int totalFrames = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        int outChannels = srcChannels;
        int outRate = srcRate;
        int pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT;
        try {
            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIdx);
                        int size = extractor.readSampleData(in, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size,
                                    extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    outChannels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    outRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = of.getInteger(
                                MediaFormat.KEY_PCM_ENCODING);
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer out = codec.getOutputBuffer(outIdx);
                    out.position(info.offset);
                    out.limit(info.offset + info.size);
                    out.order(ByteOrder.LITTLE_ENDIAN);
                    int bytesPerSample = pcmEncoding
                            == android.media.AudioFormat.ENCODING_PCM_FLOAT
                            ? 4 : 2;
                    int frames = info.size / (bytesPerSample * outChannels);
                    float[] block = new float[frames * 2];
                    for (int i = 0; i < frames; i++) {
                        float l;
                        float r;
                        if (bytesPerSample == 4) {
                            l = out.getFloat();
                            r = outChannels > 1 ? out.getFloat() : l;
                            for (int extra = 2; extra < outChannels; extra++) {
                                out.getFloat();
                            }
                        } else {
                            l = out.getShort() / 32768f;
                            r = outChannels > 1
                                    ? out.getShort() / 32768f : l;
                            for (int extra = 2; extra < outChannels; extra++) {
                                out.getShort();
                            }
                        }
                        block[i * 2] = l;
                        block[i * 2 + 1] = r;
                    }
                    blocks.add(block);
                    totalFrames += frames;
                    if (totalFrames > SR * 60 * 20) {
                        throw new IOException("song longer than 20 minutes");
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            != 0) {
                        outputDone = true;
                    }
                }
            }
        } finally {
            codec.stop();
            codec.release();
            extractor.release();
        }
        if (totalFrames == 0) {
            throw new IOException("could not decode audio");
        }
        // Resample (linear) to 44.1 kHz stereo.
        int outFrames = (int) ((long) totalFrames * SR / outRate);
        float[][] mix = new float[2][outFrames];
        // Flatten first for simple random access.
        float[] flat = new float[totalFrames * 2];
        int pos = 0;
        for (float[] b : blocks) {
            System.arraycopy(b, 0, flat, pos, b.length);
            pos += b.length;
        }
        double ratio = (double) outRate / SR;
        for (int i = 0; i < outFrames; i++) {
            double srcPos = i * ratio;
            int i0 = (int) srcPos;
            int i1 = Math.min(totalFrames - 1, i0 + 1);
            float frac = (float) (srcPos - i0);
            for (int ch = 0; ch < 2; ch++) {
                float a = flat[i0 * 2 + ch];
                float b = flat[i1 * 2 + ch];
                mix[ch][i] = a + (b - a) * frac;
            }
        }
        return mix;
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static String friendly(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    /** FloatBuffer wrapper so the spec array can be handed to ORT. */
    private static final class FloatBufferWrap {
        static java.nio.FloatBuffer wrap(float[] a) {
            return java.nio.FloatBuffer.wrap(a);
        }
    }

    /** Streaming 16-bit stereo WAV writer; header patched on close. */
    private static final class WavWriter implements AutoCloseable {
        private final RandomAccessFile raf;
        private long dataBytes = 0;

        WavWriter(File f) throws IOException {
            raf = new RandomAccessFile(f, "rw");
            raf.setLength(0);
            raf.write(new byte[44]);
        }

        void write(float[][] stereo, int offset, int frames)
                throws IOException {
            byte[] buf = new byte[frames * 4];
            int p = 0;
            for (int i = 0; i < frames; i++) {
                for (int ch = 0; ch < 2; ch++) {
                    float v = Math.max(-1f, Math.min(1f,
                            stereo[ch][offset + i]));
                    short s = (short) Math.round(v * 32767f);
                    buf[p++] = (byte) (s & 0xff);
                    buf[p++] = (byte) ((s >> 8) & 0xff);
                }
            }
            raf.write(buf);
            dataBytes += buf.length;
        }

        @Override
        public void close() throws IOException {
            raf.seek(0);
            writeHeader(raf, dataBytes);
            raf.close();
        }

        private static void writeHeader(RandomAccessFile raf, long dataBytes)
                throws IOException {
            ByteBuffer h = ByteBuffer.allocate(44)
                    .order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes("US-ASCII"));
            h.putInt((int) (36 + dataBytes));
            h.put("WAVE".getBytes("US-ASCII"));
            h.put("fmt ".getBytes("US-ASCII"));
            h.putInt(16);
            h.putShort((short) 1);
            h.putShort((short) 2);
            h.putInt(SR);
            h.putInt(SR * 4);
            h.putShort((short) 4);
            h.putShort((short) 16);
            h.put("data".getBytes("US-ASCII"));
            h.putInt((int) dataBytes);
            raf.write(h.array());
        }
    }
}
